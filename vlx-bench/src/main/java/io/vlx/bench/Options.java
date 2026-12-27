package io.vlx.bench;

import java.util.LinkedHashMap;
import java.util.Map;

/** Command-line options parser. Every option uses {@code --key=value} (or {@code --flag}) syntax with no short aliases. */
public final class Options {

    private final Map<String, String> values = new LinkedHashMap<>();

    public static Options parse(String[] args) {
        Options o = new Options();
        for (String arg : args) {
            if (!arg.startsWith("--")) {
                throw new IllegalArgumentException("Unrecognized argument: " + arg);
            }
            int eq = arg.indexOf('=');
            if (eq < 0) {
                o.values.put(arg.substring(2), "true");
            } else {
                o.values.put(arg.substring(2, eq), arg.substring(eq + 1));
            }
        }
        return o;
    }

    public String str(String key, String fallback) {
        String v = values.get(key);
        return v == null ? fallback : v;
    }

    public String require(String key) {
        String v = values.get(key);
        if (v == null) throw new IllegalArgumentException("Missing required option --" + key);
        return v;
    }

    public long num(String key, long fallback) {
        String v = values.get(key);
        return v == null ? fallback : Long.parseLong(v);
    }

    public int intVal(String key, int fallback) {
        return (int) num(key, fallback);
    }

    public boolean flag(String key) {
        String v = values.get(key);
        return v != null && !v.equals("false");
    }

    public Map<String, String> all() {
        return values;
    }
}
