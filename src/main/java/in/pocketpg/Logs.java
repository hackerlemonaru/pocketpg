package in.pocketpg;

import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * A bounded, redacting log. Anything that looks like a token, password or
 * connection string credential is masked before it is stored or shown, so the
 * diagnostics screen and support bundles cannot leak secrets.
 */
final class Logs {
    private static final int MAX = 400;
    private static final ArrayDeque<String> LINES = new ArrayDeque<>();
    private static final SimpleDateFormat TS =
            new SimpleDateFormat("HH:mm:ss", Locale.US);
    private static final Pattern[] SECRETS = {
            Pattern.compile("(?i)(password=)[^&\\s]+"),
            Pattern.compile("(?i)(token[=: ]+)[A-Za-z0-9._\\-]{8,}"),
            Pattern.compile("(?i)(bearer\\s+)[A-Za-z0-9._\\-]{8,}"),
            Pattern.compile("postgres(?:ql)?://([^:]+):([^@]+)@"),
            Pattern.compile("eyJ[A-Za-z0-9_\\-]{10,}\\.[A-Za-z0-9_\\-]{10,}\\.[A-Za-z0-9_\\-]{5,}"),
    };

    static synchronized String redact(String s) {
        if (s == null) return "";
        String out = s;
        out = SECRETS[0].matcher(out).replaceAll("$1***");
        out = SECRETS[1].matcher(out).replaceAll("$1***");
        out = SECRETS[2].matcher(out).replaceAll("$1***");
        out = SECRETS[3].matcher(out).replaceAll("postgres://$1:***@");
        out = SECRETS[4].matcher(out).replaceAll("***jwt***");
        return out;
    }

    static synchronized void add(String tag, String msg) {
        String line = TS.format(new Date()) + " " + tag + ": " + redact(msg);
        LINES.addLast(line);
        while (LINES.size() > MAX) LINES.removeFirst();
        android.util.Log.i("PocketPG", line);
    }

    static void warn(String tag, String msg) { add(tag, "WARN " + msg); }

    static synchronized List<String> all() { return new ArrayList<>(LINES); }

    static synchronized String text() { return String.join("\n", LINES); }

    static synchronized void clear() { LINES.clear(); }
}
