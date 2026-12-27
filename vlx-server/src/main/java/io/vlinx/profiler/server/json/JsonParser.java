package io.vlinx.profiler.server.json;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Minimal recursive-descent JSON parser.
 *
 * <p>The server only parses small flat JSON payloads in two places: snapshot-open request bodies
 * and WebSocket control commands. Parsing the full string eagerly into {@code Map} / {@code List} /
 * {@code String} / {@code Long} / {@code Double} / {@code Boolean} / {@code null} avoids streaming
 * or data-binding complexity while keeping error messages clear.
 *
 * <p>Syntax errors throw {@link JsonException}, which callers map to HTTP 400 rather than 500.
 */
public final class JsonParser {

    private final String text;
    private int pos;

    private JsonParser(String text) {
        this.text = text;
    }

    /** Parses an arbitrary JSON value. */
    public static Object parse(String text) {
        JsonParser p = new JsonParser(text == null ? "" : text);
        p.skipWhitespace();
        Object value = p.readValue();
        p.skipWhitespace();
        if (p.pos != p.text.length()) {
            throw new JsonException("Trailing content after JSON value at offset " + p.pos);
        }
        return value;
    }

    /** Parses a JSON object, throwing {@link JsonException} if the root value is not an object. */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> parseObject(String text) {
        Object value = parse(text);
        if (!(value instanceof Map)) {
            throw new JsonException("Expected a JSON object");
        }
        return (Map<String, Object>) value;
    }

    /** Returns a string property from {@code obj}, or {@code null} if absent or not a string. */
    public static String string(Map<String, Object> obj, String key) {
        Object v = obj.get(key);
        return v instanceof String s ? s : null;
    }

    private Object readValue() {
        if (pos >= text.length()) {
            throw new JsonException("Empty JSON input");
        }
        char c = text.charAt(pos);
        switch (c) {
            case '{':
                return readObject();
            case '[':
                return readArray();
            case '"':
                return readString();
            case 't':
                expect("true");
                return Boolean.TRUE;
            case 'f':
                expect("false");
                return Boolean.FALSE;
            case 'n':
                expect("null");
                return null;
            default:
                return readNumber();
        }
    }

    private Map<String, Object> readObject() {
        Map<String, Object> map = new LinkedHashMap<>();
        pos++;                       // consume '{'
        skipWhitespace();
        if (peek() == '}') {
            pos++;
            return map;
        }
        while (true) {
            skipWhitespace();
            if (peek() != '"') {
                throw new JsonException("Object key must be a string at offset " + pos);
            }
            String key = readString();
            skipWhitespace();
            if (peek() != ':') {
                throw new JsonException("Expected ':' after object key at offset " + pos);
            }
            pos++;
            skipWhitespace();
            map.put(key, readValue());
            skipWhitespace();
            char c = peek();
            pos++;
            if (c == '}') {
                return map;
            }
            if (c != ',') {
                throw new JsonException("Expected ',' or '}' in object at offset " + (pos - 1));
            }
        }
    }

    private List<Object> readArray() {
        List<Object> list = new ArrayList<>();
        pos++;                       // consume '['
        skipWhitespace();
        if (peek() == ']') {
            pos++;
            return list;
        }
        while (true) {
            skipWhitespace();
            list.add(readValue());
            skipWhitespace();
            char c = peek();
            pos++;
            if (c == ']') {
                return list;
            }
            if (c != ',') {
                throw new JsonException("Expected ',' or ']' in array at offset " + (pos - 1));
            }
        }
    }

    private String readString() {
        pos++;                       // consume opening quote
        StringBuilder sb = new StringBuilder();
        while (true) {
            if (pos >= text.length()) {
                throw new JsonException("Unterminated string literal");
            }
            char c = text.charAt(pos++);
            if (c == '"') {
                return sb.toString();
            }
            if (c != '\\') {
                sb.append(c);
                continue;
            }
            if (pos >= text.length()) {
                throw new JsonException("Unexpected end of input after escape backslash");
            }
            char e = text.charAt(pos++);
            switch (e) {
                case '"' -> sb.append('"');
                case '\\' -> sb.append('\\');
                case '/' -> sb.append('/');
                case 'b' -> sb.append('\b');
                case 'f' -> sb.append('\f');
                case 'n' -> sb.append('\n');
                case 'r' -> sb.append('\r');
                case 't' -> sb.append('\t');
                case 'u' -> {
                    if (pos + 4 > text.length()) {
                        throw new JsonException("Incomplete \\u escape sequence");
                    }
                    sb.append((char) Integer.parseInt(text.substring(pos, pos + 4), 16));
                    pos += 4;
                }
                default -> throw new JsonException("Unrecognized escape sequence \\" + e);
            }
        }
    }

    private Object readNumber() {
        int start = pos;
        boolean floating = false;
        while (pos < text.length()) {
            char c = text.charAt(pos);
            if (c == '-' || c == '+' || (c >= '0' && c <= '9')) {
                pos++;
            } else if (c == '.' || c == 'e' || c == 'E') {
                floating = true;
                pos++;
            } else {
                break;
            }
        }
        if (start == pos) {
            throw new JsonException("Invalid JSON value at offset " + pos);
        }
        String s = text.substring(start, pos);
        try {
            return floating ? (Object) Double.parseDouble(s) : (Object) Long.parseLong(s);
        } catch (NumberFormatException e) {
            throw new JsonException("Malformed number: " + s);
        }
    }

    private char peek() {
        if (pos >= text.length()) {
            throw new JsonException("Unexpected end of JSON input");
        }
        return text.charAt(pos);
    }

    private void expect(String literal) {
        if (!text.startsWith(literal, pos)) {
            throw new JsonException("Expected " + literal + " at offset " + pos);
        }
        pos += literal.length();
    }

    private void skipWhitespace() {
        while (pos < text.length()) {
            char c = text.charAt(pos);
            if (c == ' ' || c == '\t' || c == '\n' || c == '\r') {
                pos++;
            } else {
                break;
            }
        }
    }

    /** Thrown when JSON input is malformed. */
    public static final class JsonException extends RuntimeException {
        public JsonException(String message) {
            super(message);
        }
    }
}
