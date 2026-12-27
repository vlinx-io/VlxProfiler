package io.vlinx.profiler.agent.mbean;

/**
 * Minimal zero-dependency JSON writer for MBean responses.
 *
 * <p>{@code vlx-agent-java} runs inside the target process, so bundling a third-party JSON library
 * risks classpath version collisions ({@code NoSuchMethodError}) with application dependencies.
 * Only the JSON constructs needed by {@link MBeanBridge} (objects, arrays, strings, longs, and
 * booleans) are implemented here.
 */
final class Json {

    private final StringBuilder out = new StringBuilder(1024);
    private boolean needComma;

    Json beginObject() {
        comma();
        out.append('{');
        needComma = false;
        return this;
    }

    Json endObject() {
        out.append('}');
        needComma = true;
        return this;
    }

    Json beginArray() {
        comma();
        out.append('[');
        needComma = false;
        return this;
    }

    Json endArray() {
        out.append(']');
        needComma = true;
        return this;
    }

    Json name(String key) {
        comma();
        quote(key);
        out.append(':');
        needComma = false;
        return this;
    }

    Json value(String text) {
        comma();
        if (text == null) {
            out.append("null");
        } else {
            quote(text);
        }
        needComma = true;
        return this;
    }

    Json value(long number) {
        comma();
        out.append(number);
        needComma = true;
        return this;
    }

    Json value(boolean flag) {
        comma();
        out.append(flag);
        needComma = true;
        return this;
    }

    Json field(String key, String text) {
        return name(key).value(text);
    }

    Json field(String key, long number) {
        return name(key).value(number);
    }

    Json field(String key, boolean flag) {
        return name(key).value(flag);
    }

    private void comma() {
        if (needComma) {
            out.append(',');
        }
    }

    private void quote(String text) {
        out.append('"');
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            switch (c) {
                case '"': out.append("\\\""); break;
                case '\\': out.append("\\\\"); break;
                case '\n': out.append("\\n"); break;
                case '\r': out.append("\\r"); break;
                case '\t': out.append("\\t"); break;
                default:
                    // Escape ASCII control characters (< 0x20) as \\uXXXX so arbitrary MBean
                    // attribute strings never produce invalid JSON.
                    if (c < 0x20) {
                        out.append(String.format("\\u%04x", (int) c));
                    } else {
                        out.append(c);
                    }
            }
        }
        out.append('"');
    }

    @Override
    public String toString() {
        return out.toString();
    }
}
