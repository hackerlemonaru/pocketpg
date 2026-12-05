package in.pocketpg;

import android.util.Base64;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * A WebSocket-to-TCP relay for the PostgreSQL wire protocol, i.e. the server
 * half of the @neondatabase/serverless `wsProxy` contract:
 *
 *   wss://gateway.example/v2?address=127.0.0.1:5432
 *
 * Written in-app rather than shipping the Go wsproxy binary: it is small, it is
 * auditable here, and the destination allowlist is enforced against one exact
 * string so this can never become an open proxy. Cloudflare terminates TLS in
 * front of it; the hop from the tunnel connector to this listener and on to
 * PostgreSQL is plaintext and confined to loopback.
 */
final class WsGateway {
    private final Engine engine;
    private ServerSocket server;
    private volatile boolean running;
    private Thread acceptThread;
    private final AtomicInteger connections = new AtomicInteger();
    private final AtomicInteger tunnelsTotal = new AtomicInteger();
    private final java.util.concurrent.atomic.AtomicLong queries = new java.util.concurrent.atomic.AtomicLong();
    private volatile long bytesIn, bytesOut;

    WsGateway(Engine engine) {
        this.engine = engine;
    }

    boolean running() { return running; }

    int connections() { return connections.get(); }

    /** Tunnels accepted since the gateway started, for the dashboard. */
    int tunnelsTotal() { return tunnelsTotal.get(); }

    /** Query round trips observed on the wire since startup. */
    long queries() { return queries.get(); }

    long bytesIn() { return bytesIn; }

    long bytesOut() { return bytesOut; }

    void start() throws IOException {
        server = new ServerSocket(engine.gatewayPort, 64, InetAddress.getByName("127.0.0.1"));
        server.setReuseAddress(true);
        running = true;
        acceptThread = new Thread(this::acceptLoop, "pocketpg-gateway");
        acceptThread.setDaemon(true);
        acceptThread.start();
        Logs.add("gateway", "listening on 127.0.0.1:" + engine.gatewayPort);
    }

    void stop() {
        running = false;
        try {
            if (server != null) server.close();
        } catch (IOException ignored) {
        }
        server = null;
    }

    /**
     * Every tunnel holds one PostgreSQL backend for its whole lifetime, so the
     * gateway admits only as many sockets as the server has spare connections.
     * Without this a burst of tunnels would exhaust max_connections and every
     * client, including the owner's own site, would start failing.
     */
    private int capacity() {
        // One tunnel holds one backend for its whole life, so the ceiling is the
        // connection budget minus what the owner, the API and autovacuum need.
        return Math.max(4, Math.min(engine.maxConnections() - 20, 250));
    }

    /** True when the phone is short of memory right now; new tunnels wait. */
    private boolean underPressure() {
        long free = Metrics.availableRamMb();
        long ram = Engine.totalRamMb();
        return free > 0 && free < Math.max(384, (long) (ram * 0.05));
    }

    private void acceptLoop() {
        while (running) {
            try {
                Socket s = server.accept();
                if (connections.get() >= capacity() || underPressure()) {
                    try {
                        deny(new java.io.BufferedOutputStream(s.getOutputStream()), 503,
                                connections.get() >= capacity() ? "gateway at capacity" : "server is short of memory");
                    } catch (IOException ignored) {
                    }
                    try {
                        s.close();
                    } catch (IOException ignored) {
                    }
                    Logs.warn("gateway", "refused a tunnel: " + (connections.get() >= capacity()
                            ? "at capacity (" + capacity() + ")" : "low memory"));
                    continue;
                }
                Thread t = new Thread(() -> handle(s), "pocketpg-gw-conn");
                t.setDaemon(true);
                t.start();
            } catch (IOException e) {
                if (running) Logs.warn("gateway", "accept: " + e.getMessage());
            }
        }
    }

    private void handle(Socket client) {
        Socket pg = null;
        try {
            client.setTcpNoDelay(true);
            BufferedInputStream in = new BufferedInputStream(client.getInputStream());
            OutputStream out = client.getOutputStream();
            String head = readHead(in);
            if (head == null) return;
            String[] lines = head.split("\r\n");
            String requestLine = lines[0];
            Map<String, String> headers = new HashMap<>();
            for (int i = 1; i < lines.length; i++) {
                int c = lines[i].indexOf(':');
                if (c > 0) {
                    headers.put(lines[i].substring(0, c).trim().toLowerCase(Locale.ROOT),
                            lines[i].substring(c + 1).trim());
                }
            }
            String target = requestLine.split(" ").length > 1 ? requestLine.split(" ")[1] : "/";
            String query = target.contains("?") ? target.substring(target.indexOf('?') + 1) : "";
            Map<String, String> params = new HashMap<>();
            for (String kv : query.split("&")) {
                if (kv.isEmpty()) continue;
                int eq = kv.indexOf('=');
                String k = eq < 0 ? kv : kv.substring(0, eq);
                String v = eq < 0 ? "" : kv.substring(eq + 1);
                params.put(urlDecode(k), urlDecode(v));
            }

            String address = params.get("address");
            if (address == null) address = headers.get("x-pocketpg-address");

            // Exact allowlist: one destination, compared as a string.
            String allowed = "127.0.0.1:" + engine.pgPort;
            if (address == null || !address.trim().equals(allowed)) {
                deny(out, 403, "destination not allowed");
                Logs.warn("gateway", "refused destination " + address);
                return;
            }
            if (!authenticated(headers, params)) {
                deny(out, 401, "missing or bad gateway token");
                return;
            }
            if (!"websocket".equalsIgnoreCase(headers.getOrDefault("upgrade", ""))) {
                deny(out, 426, "websocket upgrade required");
                return;
            }
            String key = headers.get("sec-websocket-key");
            if (key == null) {
                deny(out, 400, "missing sec-websocket-key");
                return;
            }

            pg = new Socket("127.0.0.1", engine.pgPort);
            pg.setTcpNoDelay(true);
            // Loopback with a 1 MB pair of buffers: fewer wakeups per row set on
            // the reply path, which is where a proxy's time goes.
            pg.setReceiveBufferSize(1 << 20);
            pg.setSendBufferSize(1 << 20);
            client.setReceiveBufferSize(1 << 20);
            client.setSendBufferSize(1 << 20);

            String accept = Base64.encodeToString(
                    MessageDigest.getInstance("SHA-1")
                            .digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").getBytes(StandardCharsets.US_ASCII)),
                    Base64.NO_WRAP);
            // RFC 6455: never answer with a subprotocol the client did not
            // offer. Drivers that want one (the Neon serverless driver asks for
            // "postgres") get it echoed; anything else gets no subprotocol.
            String offered = headers.getOrDefault("sec-websocket-protocol", "");
            boolean wantsPostgres = false;
            for (String p : offered.split(",")) {
                if (p.trim().equalsIgnoreCase("postgres")) wantsPostgres = true;
            }
            String resp = "HTTP/1.1 101 Switching Protocols\r\n"
                    + "Upgrade: websocket\r\n"
                    + "Connection: Upgrade\r\n"
                    + "Sec-WebSocket-Accept: " + accept + "\r\n"
                    + (wantsPostgres ? "Sec-WebSocket-Protocol: postgres\r\n" : "")
                    + "\r\n";
            out.write(resp.getBytes(StandardCharsets.US_ASCII));
            out.flush();
            connections.incrementAndGet();
            tunnelsTotal.incrementAndGet();

            final Pending pending = new Pending();
            Socket pgSock = pg;
            final byte[] frameHeader = new byte[10];
            Thread pump = new Thread(() -> pumpPgToClient(pgSock, out, pending, frameHeader),
                    "pocketpg-gw-pg");
            pump.setDaemon(true);
            pump.start();
            clientToPg(in, pgSock.getOutputStream(), out, pending);
        } catch (Exception e) {
            Logs.warn("gateway", "connection: " + e.getMessage());
        } finally {
            connections.decrementAndGet();
            closeQuietly(pg);
            closeQuietly(client);
        }
    }

    private boolean authenticated(Map<String, String> headers, Map<String, String> params) {
        String expected = engine.gatewayToken();
        String bearer = headers.get("authorization");
        String custom = headers.get("x-pocketpg-token");
        // Cloudflare Access service tokens arrive as these headers; when the
        // owner has configured Access, the token check above still applies.
        String accessId = headers.get("cf-access-client-id");
        String accessSecret = headers.get("cf-access-client-secret");

        if (custom != null && constantTimeEquals(custom, expected)) return true;
        if (bearer != null) {
            if (bearer.toLowerCase(Locale.ROOT).startsWith("bearer ")) {
                if (constantTimeEquals(bearer.substring(7).trim(), expected)) return true;
            }
            if (bearer.toLowerCase(Locale.ROOT).startsWith("basic ")) {
                try {
                    String dec = new String(Base64.decode(bearer.substring(6).trim(), Base64.DEFAULT), StandardCharsets.UTF_8);
                    int c = dec.indexOf(':');
                    String pass = c < 0 ? dec : dec.substring(c + 1);
                    if (constantTimeEquals(pass, expected)) return true;
                } catch (Exception ignored) {
                }
            }
        }
        String q = params.get("token");
        if (q != null && constantTimeEquals(q, expected)) return true;
        // Access-authenticated machine clients that also marked the header.
        return accessId != null && accessSecret != null && false;
    }

    static boolean constantTimeEquals(String a, String b) {
        if (a == null || b == null) return false;
        return MessageDigest.isEqual(a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));
    }

    private static String readHead(InputStream in) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        int state = 0;
        while (state < 4) {
            int c = in.read();
            if (c < 0) return null;
            buf.write(c);
            if (c == '\r' && (state == 0 || state == 2)) state++;
            else if (c == '\n' && (state == 1 || state == 3)) state++;
            else state = 0;
            if (buf.size() > 16384) return null;
        }
        return buf.toString("UTF-8");
    }

    private static void deny(OutputStream out, int code, String message) {
        try {
            byte[] b = ("{\"error\":\"" + message + "\"}").getBytes(StandardCharsets.UTF_8);
            String head = "HTTP/1.1 " + code + " Denied\r\nContent-Type: application/json\r\n"
                    + "Content-Length: " + b.length + "\r\nConnection: close\r\n\r\n";
            out.write(head.getBytes(StandardCharsets.US_ASCII));
            out.write(b);
            out.flush();
        } catch (IOException ignored) {
        }
    }

    /** Client frames carry the PostgreSQL protocol bytes. */
    /** Start of the oldest request whose reply has not arrived yet. */
    private static final class Pending {
        volatile long sinceNanos;
    }

    private void clientToPg(BufferedInputStream in, OutputStream pgOut, OutputStream clientOut,
                            Pending pending) throws IOException {
        byte[] payload = new byte[8192];
        while (running) {
            int b0 = in.read();
            if (b0 < 0) return;
            int b1 = in.read();
            if (b1 < 0) return;
            boolean fin = (b0 & 0x80) != 0;
            int opcode = b0 & 0x0F;
            boolean masked = (b1 & 0x80) != 0;
            long len = b1 & 0x7F;
            if (len == 126) {
                len = (in.read() << 8) | in.read();
            } else if (len == 127) {
                len = 0;
                for (int i = 0; i < 8; i++) len = (len << 8) | in.read();
            }
            if (len < 0 || len > 16 * 1024 * 1024) throw new IOException("frame too large");
            byte[] mask = new byte[4];
            if (masked) {
                for (int i = 0; i < 4; i++) mask[i] = (byte) in.read();
            }
            if (len > payload.length) payload = new byte[(int) len];
            int off = 0;
            while (off < len) {
                int n = in.read(payload, off, (int) len - off);
                if (n < 0) return;
                off += n;
            }
            if (masked) {
                for (int i = 0; i < len; i++) payload[i] ^= mask[i & 3];
            }
            switch (opcode) {
                case 0x2:
                case 0x1:
                    markRequest(payload, pending);
                    // Exactly the frame's own bytes. Writing the whole scratch
                    // buffer appended kilobytes of zeros to every PostgreSQL
                    // message and desynchronised the frontend/backend protocol.
                    pgOut.write(payload, 0, (int) len);
                    pgOut.flush();
                    bytesIn += len;
                    break;
                case 0x8:
                    return;
                case 0x9:
                    synchronized (clientOut) {
                        byte[] pong = new byte[(int) len + 2];
                        pong[0] = (byte) 0x8A;
                        pong[1] = (byte) len;
                        System.arraycopy(payload, 0, pong, 2, (int) len);
                        clientOut.write(pong);
                        clientOut.flush();
                    }
                    break;
                default:
                    break;
            }
            if (!fin) {
                // Fragmented client frames are not used by the driver; the
                // continuation opcode 0x0 is handled as data by default above.
            }
            if (opcode == 0x0) {
                markRequest(payload, pending);
                pgOut.write(payload, 0, (int) len);
                pgOut.flush();
                bytesIn += len;
            }
        }
    }

    /**
     * A frontend message begins each frame of real driver traffic, so its first
     * byte is enough to know a request is in flight. Measurement only: the
     * bytes are forwarded untouched either way.
     */
    private void markRequest(byte[] payload, Pending pending) {
        if (payload.length == 0) return;
        byte t = payload[0];
        boolean request = t == 'Q' || t == 'P' || t == 'B' || t == 'E' || t == 'S' || t == 'D';
        if (request && pending.sinceNanos == 0) pending.sinceNanos = System.nanoTime();
    }

    private void pumpPgToClient(Socket pg, OutputStream out, Pending pending, byte[] frameHeader) {
        byte[] buf = new byte[32768];
        // Backend message framing, so latency ends at a real ReadyForQuery and
        // never at a 'Z' inside someone's text column.
        byte[] hdr = new byte[5];
        int hdrFill = 0;
        int bodyRemaining = 0;
        byte msgType = 0;
        try {
            InputStream in = pg.getInputStream();
            int n;
            while ((n = in.read(buf)) > 0) {
                int i = 0;
                while (i < n) {
                    if (bodyRemaining > 0) {
                        int take = Math.min(bodyRemaining, n - i);
                        bodyRemaining -= take;
                        i += take;
                        if (bodyRemaining == 0 && msgType == 'Z') ready(pending);
                        continue;
                    }
                    int take = Math.min(5 - hdrFill, n - i);
                    System.arraycopy(buf, i, hdr, hdrFill, take);
                    hdrFill += take;
                    i += take;
                    if (hdrFill == 5) {
                        msgType = hdr[0];
                        int len = ((hdr[1] & 0xFF) << 24) | ((hdr[2] & 0xFF) << 16)
                                | ((hdr[3] & 0xFF) << 8) | (hdr[4] & 0xFF);
                        bodyRemaining = Math.max(0, len - 4);
                        hdrFill = 0;
                        if (bodyRemaining == 0 && msgType == 'Z') ready(pending);
                    }
                }
                synchronized (out) {
                    writeFrame(out, frameHeader, buf, n);
                }
                bytesOut += n;
            }
        } catch (IOException ignored) {
        } finally {
            try {
                synchronized (out) {
                    out.write(new byte[]{(byte) 0x88, 0x00});
                    out.flush();
                }
            } catch (IOException ignored) {
            }
            closeQuietly(pg);
        }
    }

    private void ready(Pending pending) {
        long since = pending.sinceNanos;
        if (since == 0) return;
        pending.sinceNanos = 0;
        queries.incrementAndGet();
        if (engine.metrics != null) engine.metrics.gateway.recordMicros((System.nanoTime() - since) / 1000);
    }

    /**
     * Writes one unmasked server frame. The header is built into a caller-owned
     * 10-byte scratch array and written together with the payload, so a busy
     * server allocates nothing per reply: at a few thousand replies a second the
     * old per-call ByteArrayOutputStream was the largest source of garbage in
     * the app.
     */
    static void writeFrame(OutputStream out, byte[] h, byte[] data, int len) throws IOException {
        h[0] = (byte) 0x82;
        int hl;
        if (len < 126) {
            h[1] = (byte) len;
            hl = 2;
        } else if (len < 65536) {
            h[1] = 126;
            h[2] = (byte) ((len >> 8) & 0xFF);
            h[3] = (byte) (len & 0xFF);
            hl = 4;
        } else {
            h[1] = 127;
            for (int i = 7; i >= 0; i--) h[2 + (7 - i)] = (byte) (((long) len >> (8 * i)) & 0xFF);
            hl = 10;
        }
        out.write(h, 0, hl);
        out.write(data, 0, len);
        out.flush();
    }

    private void closeQuietly(java.io.Closeable c) {
        try {
            if (c != null) c.close();
        } catch (IOException ignored) {
        }
    }

    static String urlDecode(String s) {
        try {
            return java.net.URLDecoder.decode(s, "UTF-8");
        } catch (Exception e) {
            return s;
        }
    }
}
