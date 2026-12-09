package com.applauncher.client;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 최소 JSON — 런처 응답 읽기와 정지 확인 응답 쓰기. 앱에 의존성을 들이지 않으려고 런처의 것과 같은 구현을 둔다(DESIGN §9.5).
 *
 * <p>읽기 결과 타입: 객체 → {@link LinkedHashMap}, 배열 → {@link ArrayList}, 문자열 → {@link String}, 정수 → {@link Long}(넘치면
 * {@link BigDecimal}), 실수 → {@link BigDecimal}, {@code true/false} → {@link Boolean}, {@code null} → {@code null}.
 * 신뢰 경계 밖의 입력이라 <b>크기 상한</b>({@link #MAX_INPUT_CHARS})과 <b>깊이 상한</b>({@link #MAX_DEPTH})을 둔다.
 */
final class Json {

    public static final int MAX_INPUT_CHARS = 1_048_576;
    public static final int MAX_DEPTH = 64;

    private Json() {
    }

    // ── 쓰기 ─────────────────────────────────────────────────────────────────

    public static String write(Object value) {
        StringBuilder sb = new StringBuilder();
        write(sb, value);
        return sb.toString();
    }

    private static void write(StringBuilder sb, Object v) {
        if (v == null) {
            sb.append("null");
        } else if (v instanceof String s) {
            quote(sb, s);
        } else if (v instanceof Boolean || v instanceof Integer || v instanceof Long || v instanceof BigDecimal
                || v instanceof Short || v instanceof Byte) {
            sb.append(v);
        } else if (v instanceof Double d) {
            if (d.isNaN() || d.isInfinite()) sb.append("null");
            else sb.append(BigDecimal.valueOf(d).stripTrailingZeros().toPlainString());
        } else if (v instanceof Map<?, ?> m) {
            sb.append('{');
            boolean first = true;
            for (Map.Entry<?, ?> e : m.entrySet()) {
                if (!first) sb.append(',');
                first = false;
                quote(sb, String.valueOf(e.getKey()));
                sb.append(':');
                write(sb, e.getValue());
            }
            sb.append('}');
        } else if (v instanceof Collection<?> c) {
            sb.append('[');
            boolean first = true;
            for (Object o : c) {
                if (!first) sb.append(',');
                first = false;
                write(sb, o);
            }
            sb.append(']');
        } else if (v instanceof Enum<?> en) {
            quote(sb, en.name());
        } else {
            quote(sb, v.toString());
        }
    }

    private static void quote(StringBuilder sb, String s) {
        sb.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                case '\b' -> sb.append("\\b");
                case '\f' -> sb.append("\\f");
                default -> {
                    // < > & 도 이스케이프 — 응답이 HTML 에 그대로 끼워져도 태그가 되지 않게
                    if (c < 0x20 || c == '<' || c == '>' || c == '&' || c == ' ' || c == ' ') {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        sb.append('"');
    }

    // ── 읽기 ─────────────────────────────────────────────────────────────────

    public static Object parse(String text) {
        if (text == null) throw new JsonException("no input", 0);
        if (text.length() > MAX_INPUT_CHARS) throw new JsonException("input too large", 0);
        Parser p = new Parser(text);
        p.skipWs();
        Object v = p.value(0);
        p.skipWs();
        if (p.pos != text.length()) throw new JsonException("trailing characters", p.pos);
        return v;
    }

    /** 최상위가 객체여야 하는 경우. */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> parseObject(String text) {
        Object v = parse(text);
        if (!(v instanceof Map)) throw new JsonException("expected an object", 0);
        return (Map<String, Object>) v;
    }

    public static final class JsonException extends RuntimeException {
        public JsonException(String message, int pos) {
            super(message + " at " + pos);
        }
    }

    private static final class Parser {
        private final String s;
        private int pos;

        Parser(String s) {
            this.s = s;
        }

        void skipWs() {
            while (pos < s.length()) {
                char c = s.charAt(pos);
                if (c == ' ' || c == '\t' || c == '\n' || c == '\r') pos++;
                else break;
            }
        }

        Object value(int depth) {
            if (depth > MAX_DEPTH) throw new JsonException("nesting too deep", pos);
            if (pos >= s.length()) throw new JsonException("unexpected end", pos);
            char c = s.charAt(pos);
            return switch (c) {
                case '{' -> object(depth);
                case '[' -> array(depth);
                case '"' -> string();
                case 't' -> literal("true", Boolean.TRUE);
                case 'f' -> literal("false", Boolean.FALSE);
                case 'n' -> literal("null", null);
                default -> {
                    if (c == '-' || (c >= '0' && c <= '9')) yield number();
                    throw new JsonException("unexpected character '" + c + "'", pos);
                }
            };
        }

        private Object literal(String word, Object v) {
            if (!s.startsWith(word, pos)) throw new JsonException("invalid literal", pos);
            pos += word.length();
            return v;
        }

        private Map<String, Object> object(int depth) {
            Map<String, Object> m = new LinkedHashMap<>();
            pos++;
            skipWs();
            if (peek() == '}') {
                pos++;
                return m;
            }
            while (true) {
                skipWs();
                if (peek() != '"') throw new JsonException("expected a key", pos);
                String key = string();
                skipWs();
                if (peek() != ':') throw new JsonException("expected ':'", pos);
                pos++;
                skipWs();
                m.put(key, value(depth + 1));
                skipWs();
                char c = peek();
                pos++;
                if (c == '}') return m;
                if (c != ',') throw new JsonException("expected ',' or '}'", pos - 1);
            }
        }

        private List<Object> array(int depth) {
            List<Object> list = new ArrayList<>();
            pos++;
            skipWs();
            if (peek() == ']') {
                pos++;
                return list;
            }
            while (true) {
                skipWs();
                list.add(value(depth + 1));
                skipWs();
                char c = peek();
                pos++;
                if (c == ']') return list;
                if (c != ',') throw new JsonException("expected ',' or ']'", pos - 1);
            }
        }

        private String string() {
            pos++; // "
            StringBuilder sb = new StringBuilder();
            while (true) {
                if (pos >= s.length()) throw new JsonException("unterminated string", pos);
                char c = s.charAt(pos++);
                if (c == '"') return sb.toString();
                if (c < 0x20) throw new JsonException("control character in string", pos - 1);
                if (c != '\\') {
                    sb.append(c);
                    continue;
                }
                if (pos >= s.length()) throw new JsonException("unterminated escape", pos);
                char e = s.charAt(pos++);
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
                        if (pos + 4 > s.length()) throw new JsonException("bad unicode escape", pos);
                        try {
                            sb.append((char) Integer.parseInt(s.substring(pos, pos + 4), 16));
                        } catch (NumberFormatException ex) {
                            throw new JsonException("bad unicode escape", pos);
                        }
                        pos += 4;
                    }
                    default -> throw new JsonException("bad escape '\\" + e + "'", pos - 1);
                }
            }
        }

        private Object number() {
            int start = pos;
            if (peek() == '-') pos++;
            if (peek() == '0') {
                pos++;
            } else if (Character.isDigit(peek())) {
                while (Character.isDigit(peek())) pos++;
            } else {
                throw new JsonException("bad number", pos);
            }
            boolean fraction = false;
            if (peek() == '.') {
                fraction = true;
                pos++;
                if (!Character.isDigit(peek())) throw new JsonException("bad number", pos);
                while (Character.isDigit(peek())) pos++;
            }
            if (peek() == 'e' || peek() == 'E') {
                fraction = true;
                pos++;
                if (peek() == '+' || peek() == '-') pos++;
                if (!Character.isDigit(peek())) throw new JsonException("bad number", pos);
                while (Character.isDigit(peek())) pos++;
            }
            String t = s.substring(start, pos);
            if (!fraction) {
                try {
                    return Long.parseLong(t);
                } catch (NumberFormatException ignored) {
                    // 넘치면 BigDecimal
                }
            }
            return new BigDecimal(t);
        }

        private char peek() {
            return pos < s.length() ? s.charAt(pos) : '\0';
        }
    }

    // ── 읽은 값 다루기 ───────────────────────────────────────────────────────

    public static String str(Map<String, Object> m, String key) {
        Object v = m.get(key);
        return v instanceof String s ? s : null;
    }

    public static long num(Map<String, Object> m, String key, long fallback) {
        Object v = m.get(key);
        if (v instanceof Long l) return l;
        if (v instanceof BigDecimal b) return b.longValue();
        return fallback;
    }

    public static boolean bool(Map<String, Object> m, String key) {
        return Boolean.TRUE.equals(m.get(key));
    }

    @SuppressWarnings("unchecked")
    public static List<Object> list(Map<String, Object> m, String key) {
        Object v = m.get(key);
        return v instanceof List ? (List<Object>) v : List.of();
    }
}
