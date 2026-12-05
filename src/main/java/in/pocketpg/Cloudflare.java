package in.pocketpg;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;

/**
 * One-shot Cloudflare setup, driven by an account API token instead of asking
 * the owner to click through the dashboard. It creates (or reuses) a named
 * tunnel with remote configuration, points two ingress rules at the gateway and
 * the management API, publishes the matching proxied CNAMEs, and returns the
 * connector token the runtime needs.
 *
 * The API token is only ever used as a request header. It is never written to
 * the event log and never included in a returned message.
 */
final class Cloudflare {
    private static final String API = "https://api.cloudflare.com/client/v4";
    static final String TUNNEL_NAME = "pocketpg";

    private final Engine engine;

    Cloudflare(Engine engine) { this.engine = engine; }

    /**
     * @return {ok, steps:[{step, ok, detail}], tunnelId, accountId, zoneId,
     *         gatewayHost, apiHost, error}
     */
    JSONObject setup(String apiToken, String domain) throws Exception {
        JSONObject out = new JSONObject();
        JSONArray steps = new JSONArray();
        try {
            String token = apiToken == null ? "" : apiToken.trim();
            String zoneName = domain == null ? "" : domain.trim().toLowerCase(java.util.Locale.ROOT)
                    .replaceAll("^https?://", "").replaceAll("/.*$", "");
            if (token.isEmpty()) throw new IOException("paste a Cloudflare API token first");
            if (zoneName.isEmpty()) throw new IOException("enter the domain the routes live under");

            JSONArray accounts = call(token, "GET", "/accounts", null).getJSONArray("result");
            if (accounts.length() == 0) throw new IOException(
                    "this token cannot list any account (needs Account: Cloudflare Tunnel: Edit)");
            String accountId = accounts.getJSONObject(0).getString("id");
            step(steps, "account", true, accounts.getJSONObject(0).optString("name"));

            JSONArray zones = call(token, "GET", "/zones?name=" + enc(zoneName), null)
                    .getJSONArray("result");
            if (zones.length() == 0) throw new IOException(
                    "token cannot read zone " + zoneName + " (needs Zone:Read on that zone)");
            String zoneId = zones.getJSONObject(0).getString("id");
            step(steps, "zone", true, zoneName + " " + zones.getJSONObject(0).optString("status"));

            String tunnelId;
            JSONArray found = call(token, "GET",
                    "/accounts/" + accountId + "/cfd_tunnel?name=" + enc(TUNNEL_NAME) + "&is_deleted=false",
                    null).getJSONArray("result");
            if (found.length() > 0) {
                tunnelId = found.getJSONObject(0).getString("id");
                step(steps, "tunnel", true, "reusing " + TUNNEL_NAME + " " + shortId(tunnelId));
            } else {
                JSONObject body = new JSONObject();
                body.put("name", TUNNEL_NAME);
                // Remote configuration: the connector pulls ingress from the edge,
                // so nothing has to be written to a config file on the phone.
                body.put("config_src", "cloudflare");
                JSONObject made = call(token, "POST", "/accounts/" + accountId + "/cfd_tunnel", body)
                        .getJSONObject("result");
                tunnelId = made.getString("id");
                step(steps, "tunnel", true, "created " + TUNNEL_NAME + " " + shortId(tunnelId));
            }

            String gatewayHost = "pg-gw." + zoneName;
            String apiHost = "pg-api." + zoneName;

            JSONObject config = new JSONObject();
            JSONArray ingress = new JSONArray();
            JSONObject gw = new JSONObject();
            gw.put("hostname", gatewayHost);
            gw.put("service", "http://127.0.0.1:" + engine.gatewayPort);
            ingress.put(gw);
            JSONObject api = new JSONObject();
            api.put("hostname", apiHost);
            api.put("service", "http://127.0.0.1:" + engine.apiPort);
            ingress.put(api);
            // A catch-all is required by the API and keeps every other hostname out.
            JSONObject fallback = new JSONObject();
            fallback.put("service", "http_status:404");
            ingress.put(fallback);
            config.put("ingress", ingress);
            JSONObject wrap = new JSONObject();
            wrap.put("config", config);
            call(token, "PUT", "/accounts/" + accountId + "/cfd_tunnel/" + tunnelId + "/configurations", wrap);
            step(steps, "ingress", true, gatewayHost + " → gateway, " + apiHost + " → API");

            String content = tunnelId + ".cfargotunnel.com";
            dns(token, zoneId, gatewayHost, content, steps);
            dns(token, zoneId, apiHost, content, steps);

            Object tokenResult = call(token, "GET",
                    "/accounts/" + accountId + "/cfd_tunnel/" + tunnelId + "/token", null).get("result");
            String connector = tokenResult instanceof String ? (String) tokenResult : "";
            if (connector.isEmpty()) throw new IOException(
                    "Cloudflare did not return a connector token (needs Account: Cloudflare Tunnel: Edit)");
            step(steps, "connector", true, "token received, stored in the app keystore");

            engine.setTunnelToken(connector);
            engine.store.put("cf.domain", zoneName);
            engine.store.put("cf.gatewayHost", gatewayHost);
            engine.store.put("cf.mgmtHost", apiHost);
            engine.store.put("cf.tunnelId", tunnelId);
            engine.store.put("cf.accountId", accountId);
            engine.store.put("cf.zoneId", zoneId);

            out.put("ok", true);
            out.put("tunnelId", tunnelId);
            out.put("accountId", accountId);
            out.put("zoneId", zoneId);
            out.put("gatewayHost", gatewayHost);
            out.put("apiHost", apiHost);
        } catch (Exception e) {
            try {
                out.put("ok", false);
                out.put("error", String.valueOf(e.getMessage()));
            } catch (Exception ignored) {
            }
        }
        try {
            out.put("steps", steps);
        } catch (Exception ignored) {
        }
        return out;
    }

    private void dns(String token, String zoneId, String host, String content, JSONArray steps)
            throws Exception {
        String path = "/zones/" + zoneId + "/dns_records";
        JSONArray existing = call(token, "GET", path + "?name=" + enc(host), null).getJSONArray("result");
        JSONObject body = new JSONObject();
        body.put("type", "CNAME");
        body.put("name", host);
        body.put("content", content);
        body.put("proxied", true);
        body.put("ttl", 1);
        if (existing.length() > 0) {
            String id = existing.getJSONObject(0).getString("id");
            String type = existing.getJSONObject(0).optString("type");
            if ("CNAME".equals(type)) {
                call(token, "PUT", path + "/" + id, body);
                step(steps, "dns " + host, true, "updated proxied CNAME");
                return;
            }
            throw new IOException(host + " already has a " + type + " record; remove it first");
        }
        call(token, "POST", path, body);
        step(steps, "dns " + host, true, "created proxied CNAME");
    }

    /**
     * Edge addresses as {@code ip:port}.
     *
     * cloudflared is a Go program and finds the edge by looking up an SRV record
     * through /etc/resolv.conf. Android has no such file, so the lookup lands on
     * [::1]:53 and the connector exits within seconds. Resolving the same records
     * ourselves over DNS-over-HTTPS and passing the addresses with the (hidden but
     * supported) --edge flag removes that dependency entirely.
     */
    static java.util.List<String> edgeAddresses() {
        java.util.List<String> out = new java.util.ArrayList<>();
        String[] fallback = {"198.41.192.7:7844", "198.41.192.27:7844",
                "198.41.200.13:7844", "198.41.200.23:7844"};
        try {
            JSONArray answers = doh("_v2-origintunneld._tcp.argotunnel.com", "SRV");
            java.util.List<String> targets = new java.util.ArrayList<>();
            for (int i = 0; i < answers.length() && targets.size() < 2; i++) {
                JSONObject a = answers.optJSONObject(i);
                if (a == null) continue;
                String[] parts = a.optString("data").trim().split("\\s+");
                if (parts.length >= 4) targets.add(parts[3].replaceAll("\\.$", "") + " " + parts[2]);
            }
            for (String t : targets) {
                String[] hp = t.split(" ");
                if (hp.length != 2) continue;
                JSONArray addrs = doh(hp[0], "A");
                for (int i = 0; i < addrs.length() && out.size() < 4; i++) {
                    JSONObject a = addrs.optJSONObject(i);
                    if (a == null) continue;
                    String ip = a.optString("data");
                    if (!ip.isEmpty() && !out.contains(ip + ":" + hp[1])) out.add(ip + ":" + hp[1]);
                }
            }
        } catch (Exception ignored) {
        }
        if (out.isEmpty()) {
            for (String f : fallback) out.add(f);
        }
        return out;
    }

    private static JSONArray doh(String name, String type) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL("https://cloudflare-dns.com/dns-query?name="
                + enc(name) + "&type=" + type).openConnection();
        c.setRequestProperty("Accept", "application/dns-json");
        c.setConnectTimeout(8000);
        c.setReadTimeout(8000);
        c.setRequestProperty("User-Agent", "PocketPG/0.1 (Android)");
        String text = read(c.getInputStream());
        c.disconnect();
        JSONArray arr = new JSONObject(text).optJSONArray("Answer");
        return arr == null ? new JSONArray() : arr;
    }

    private static void step(JSONArray steps, String name, boolean ok, String detail) {
        JSONObject o = new JSONObject();
        try {
            o.put("step", name);
            o.put("ok", ok);
            o.put("detail", detail);
            steps.put(o);
        } catch (Exception ignored) {
        }
    }

    private static String shortId(String id) {
        return id.length() > 8 ? id.substring(0, 8) + "…" : id;
    }

    private static String enc(String s) {
        try {
            return URLEncoder.encode(s, "UTF-8");
        } catch (Exception e) {
            return s;
        }
    }

    /** One call. Errors carry Cloudflare's own message, never the token. */
    static JSONObject call(String token, String method, String path, JSONObject body) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(API + path).openConnection();
        c.setRequestMethod(method);
        c.setConnectTimeout(20000);
        c.setReadTimeout(45000);
        c.setRequestProperty("Authorization", "Bearer " + token);
        c.setRequestProperty("Content-Type", "application/json");
        c.setRequestProperty("User-Agent", "PocketPG/0.1 (Android)");
        if (body != null) {
            byte[] b = body.toString().getBytes(StandardCharsets.UTF_8);
            c.setDoOutput(true);
            c.setFixedLengthStreamingMode(b.length);
            try (OutputStream o = c.getOutputStream()) {
                o.write(b);
            }
        }
        int code = c.getResponseCode();
        InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
        String text = in == null ? "" : read(in);
        c.disconnect();
        if (text.isEmpty()) throw new IOException("Cloudflare returned HTTP " + code + " with no body");
        JSONObject o;
        try {
            o = new JSONObject(text);
        } catch (Exception e) {
            throw new IOException("unexpected Cloudflare response (HTTP " + code + ")");
        }
        if (!o.optBoolean("success")) throw new IOException(describe(o, code));
        return o;
    }

    private static String describe(JSONObject o, int code) {
        JSONArray errors = o.optJSONArray("errors");
        StringBuilder sb = new StringBuilder();
        if (errors != null) {
            for (int i = 0; i < errors.length(); i++) {
                JSONObject e = errors.optJSONObject(i);
                if (e == null) continue;
                if (sb.length() > 0) sb.append("; ");
                sb.append(e.optInt("code")).append(" ").append(e.optString("message"));
            }
        }
        if (sb.length() == 0) sb.append("Cloudflare HTTP ").append(code);
        return sb.toString();
    }

    private static String read(InputStream in) throws IOException {
        try (InputStream i = in) {
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            byte[] b = new byte[8192];
            int n;
            while ((n = i.read(b)) > 0) buf.write(b, 0, n);
            return new String(buf.toByteArray(), StandardCharsets.UTF_8);
        }
    }
}
