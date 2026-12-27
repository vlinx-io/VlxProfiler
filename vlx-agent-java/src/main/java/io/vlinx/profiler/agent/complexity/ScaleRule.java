package io.vlinx.profiler.agent.complexity;

import org.objectweb.asm.Type;

import java.lang.reflect.Array;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.Collection;
import java.util.Map;

/** Bounded parameter scale expression for Complexity Analysis; parses syntax and descriptors without loading target classes. */
public final class ScaleRule {
    public static final int MAX_LENGTH = 512;
    private final Node root;
    private final String expression;
    private final int parameterCount;

    private ScaleRule(String expression, Node root, int parameterCount) {
        this.expression = expression;
        this.root = root;
        this.parameterCount = parameterCount;
    }

    public static ScaleRule compile(String expression, String descriptor) {
        if (expression == null || expression.isBlank() || expression.length() > MAX_LENGTH) {
            throw new IllegalArgumentException("Scale expression must be 1 to 512 characters");
        }
        validateDescriptor(descriptor);
        Type method;
        try {
            method = Type.getMethodType(descriptor);
            // ASM does not require consuming the full input string; verify round-trip equality.
            if (!Type.getMethodDescriptor(method.getReturnType(), method.getArgumentTypes()).equals(descriptor)) {
                throw new IllegalArgumentException();
            }
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("Invalid method descriptor", e);
        }
        Parser parser = new Parser(expression, method.getArgumentTypes());
        Node root = parser.expression(0);
        parser.space();
        if (parser.pos != expression.length()) throw parser.error("Unsupported syntax");
        return new ScaleRule(expression, root, method.getArgumentTypes().length);
    }

    private static void validateDescriptor(String descriptor) {
        if (descriptor == null || descriptor.length() > 4096 || !descriptor.startsWith("(")) {
            throw new IllegalArgumentException("Invalid method descriptor");
        }
        int pos = 1;
        int slots = 0;
        while (pos < descriptor.length() && descriptor.charAt(pos) != ')') {
            char first = descriptor.charAt(pos);
            int end = typeEnd(descriptor, pos, false);
            slots += first == 'J' || first == 'D' ? 2 : 1;
            if (slots > 255) throw new IllegalArgumentException("Descriptor parameter slots exceed JVM limit");
            pos = end;
        }
        if (pos >= descriptor.length() || descriptor.charAt(pos) != ')'
                || typeEnd(descriptor, pos + 1, true) != descriptor.length()) {
            throw new IllegalArgumentException("Invalid method descriptor");
        }
    }

    private static int typeEnd(String text, int pos, boolean allowVoid) {
        if (pos >= text.length()) throw new IllegalArgumentException("Incomplete method descriptor");
        char c = text.charAt(pos++);
        if ("BCDFIJSZ".indexOf(c) >= 0 || (allowVoid && c == 'V')) return pos;
        if (c == '[') {
            int dimensions = 1;
            while (pos < text.length() && text.charAt(pos) == '[') { pos++; dimensions++; }
            if (dimensions > 255) throw new IllegalArgumentException("Array dimensions exceed JVM limit");
            return typeEnd(text, pos, false);
        }
        if (c == 'L') {
            int end = text.indexOf(';', pos);
            if (end <= pos) throw new IllegalArgumentException("Invalid class name in descriptor");
            String name = text.substring(pos, end);
            if (name.startsWith("/") || name.endsWith("/") || name.contains("//")
                    || name.indexOf('.') >= 0 || name.indexOf('[') >= 0 || name.indexOf('(') >= 0
                    || name.indexOf(')') >= 0 || name.chars().anyMatch(Character::isWhitespace)) {
                throw new IllegalArgumentException("Invalid class name in descriptor");
            }
            return end + 1;
        }
        throw new IllegalArgumentException("Invalid type in descriptor");
    }

    public String expression() { return expression; }

    /** Rejects null, non-integer, negative, and overflowing values without rounding or clamping. */
    public long extract(Object[] parameters) {
        if (parameters == null || parameters.length != parameterCount) {
            throw new IllegalArgumentException("Parameter count does not match method descriptor");
        }
        long value = root.eval(parameters);
        if (value < 0) throw new IllegalArgumentException("Input scale must not be negative");
        return value;
    }

    private interface Node { long eval(Object[] parameters); }

    private static long number(Object value) {
        if (value instanceof Byte || value instanceof Short || value instanceof Integer || value instanceof Long) {
            return ((Number) value).longValue();
        }
        if (value instanceof BigInteger) return ((BigInteger) value).longValueExact();
        if (value instanceof BigDecimal) return ((BigDecimal) value).longValueExact();
        if (value instanceof Float || value instanceof Double) {
            double d = ((Number) value).doubleValue();
            if (!Double.isFinite(d)) throw new IllegalArgumentException("Numeric argument must be a finite integer");
            return BigDecimal.valueOf(d).longValueExact();
        }
        throw new IllegalArgumentException("Argument is not a supported numeric type");
    }

    private static long length(Object value) {
        if (value instanceof String) return ((String) value).length();
        if (value != null && value.getClass().isArray()) return Array.getLength(value);
        throw new IllegalArgumentException("length() requires a non-null String or array");
    }

    private static long size(Object value) {
        int size;
        if (value instanceof Collection<?>) size = ((Collection<?>) value).size();
        else if (value instanceof Map<?, ?>) size = ((Map<?, ?>) value).size();
        else throw new IllegalArgumentException("size() requires a non-null Collection or Map");
        if (size < 0) throw new IllegalArgumentException("Collection returned a negative size");
        return size;
    }

    private static long binary(char op, long a, long b) {
        switch (op) {
            case '+': return Math.addExact(a, b);
            case '-': return Math.subtractExact(a, b);
            case '*': return Math.multiplyExact(a, b);
            case '/':
                if (b == 0 || (a == Long.MIN_VALUE && b == -1)) throw new ArithmeticException("Division overflow or division by zero");
                if (a % b != 0) throw new ArithmeticException("Division result is not an exact integer");
                return a / b;
            case '%': return a % b;
            default: throw new IllegalArgumentException("Unsupported operator");
        }
    }

    private static final class Parser {
        final String text;
        final Type[] types;
        int pos;
        int nodes;
        Parser(String text, Type[] types) { this.text = text; this.types = types; }
        void space() { while (pos < text.length() && Character.isWhitespace(text.charAt(pos))) pos++; }
        boolean take(char c) { space(); if (pos < text.length() && text.charAt(pos) == c) { pos++; return true; } return false; }
        IllegalArgumentException error(String reason) { return new IllegalArgumentException(reason + " (at position " + pos + ")"); }
        Node node(Node n) { if (++nodes > 128) throw error("Expression exceeds 128 AST nodes"); return n; }
        void depth(int d) { if (d > 32) throw error("Expression nesting exceeds 32 levels"); }
        Node expression(int d) {
            depth(d);
            Node result = product(d);
            while (true) {
                char op = take('+') ? '+' : take('-') ? '-' : 0;
                if (op == 0) return result;
                Node left = result, right = product(d);
                result = node(p -> binary(op, left.eval(p), right.eval(p)));
            }
        }
        Node product(int d) {
            Node result = atom(d);
            while (true) {
                char op = take('*') ? '*' : take('/') ? '/' : take('%') ? '%' : 0;
                if (op == 0) return result;
                Node left = result, right = atom(d);
                result = node(p -> binary(op, left.eval(p), right.eval(p)));
            }
        }
        Node atom(int d) {
            depth(d);
            if (take('-')) { Node value = atom(d + 1); return node(p -> Math.negateExact(value.eval(p))); }
            if (take('+')) return atom(d + 1);
            if (take('(')) { Node n = expression(d + 1); if (!take(')')) throw error("Missing closing parenthesis"); return n; }
            space();
            if (pos >= text.length()) throw error("Unexpected end of expression");
            if (Character.isDigit(text.charAt(pos))) {
                int start = pos;
                while (pos < text.length() && Character.isDigit(text.charAt(pos))) pos++;
                long constant;
                try { constant = Long.parseLong(text.substring(start, pos)); }
                catch (NumberFormatException e) { throw error("Integer literal exceeds int64 range"); }
                return node(p -> constant);
            }
            int start = pos;
            while (pos < text.length() && Character.isLetterOrDigit(text.charAt(pos))) pos++;
            String name = text.substring(start, pos);
            if (name.matches("p[0-9]+")) {
                int index = index(name);
                check(index, "number");
                return node(p -> number(p[index]));
            }
            if (name.equals("length") || name.equals("size")) {
                if (!take('(')) throw error("Function requires parentheses");
                space(); int parameterStart = pos;
                while (pos < text.length() && Character.isLetterOrDigit(text.charAt(pos))) pos++;
                int index = index(text.substring(parameterStart, pos));
                check(index, name);
                if (!take(')')) throw error("Function accepts only a single parameter reference");
                return node(p -> name.equals("length") ? length(p[index]) : size(p[index]));
            }
            if (name.equals("min") || name.equals("max")) {
                if (!take('(')) throw error("Function requires parentheses");
                Node a = expression(d + 1);
                if (!take(',')) throw error("min/max requires two expressions");
                Node b = expression(d + 1);
                if (!take(')')) throw error("Missing closing parenthesis");
                return node(p -> name.equals("min") ? Math.min(a.eval(p), b.eval(p)) : Math.max(a.eval(p), b.eval(p)));
            }
            throw error("Only pN, length, size, min, max, and integer arithmetic are supported");
        }
        int index(String name) {
            if (!name.matches("p[0-9]+")) throw error("Parameter reference must be p0, p1, etc.");
            int index;
            try { index = Integer.parseInt(name.substring(1)); }
            catch (NumberFormatException e) { throw error("Parameter index out of range"); }
            if (index >= types.length) throw error("Parameter index exceeds method descriptor arity");
            return index;
        }
        void check(int index, String operation) {
            Type type = types[index];
            int sort = type.getSort();
            boolean object = sort == Type.OBJECT;
            boolean numeric = sort >= Type.BYTE && sort <= Type.DOUBLE;
            if (operation.equals("number") && !(numeric || object)) throw error("Parameter type cannot be used for numeric extraction");
            if (operation.equals("length") && !(sort == Type.ARRAY || object)) throw error("Parameter type cannot be used for length extraction");
            if (operation.equals("size") && !object) throw error("Parameter type cannot be used for collection size extraction");
        }
    }
}
