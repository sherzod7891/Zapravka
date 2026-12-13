package uz.zapravka.server.core;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Kichik JSON o'quvchi va yozuvchi: obyekt -> LinkedHashMap, massiv -> ArrayList, butun son -> Long, kasr -> Double. */
public final class Json {
    private final String s;
    private int i;

    private Json(String s) { this.s = s; }

    public static Object parse(String text) {
        Json p = new Json(text);
        p.ws();
        Object v = p.value(0);
        p.ws();
        if (p.i != p.s.length()) throw new IllegalArgumentException("JSON oxirida ortiqcha belgi");
        return v;
    }

    private void ws() {
        while (i < s.length()) {
            char c = s.charAt(i);
            if (c == ' ' || c == '\n' || c == '\r' || c == '\t') i++;
            else break;
        }
    }

    private IllegalArgumentException err() { return new IllegalArgumentException("JSON noto'g'ri (" + i + ")"); }

    private Object value(int depth) {
        if (depth > 200) throw err();
        if (i >= s.length()) throw err();
        char c = s.charAt(i);
        if (c == '{') {
            i++;
            Map<String, Object> m = new LinkedHashMap<>();
            ws();
            if (i < s.length() && s.charAt(i) == '}') { i++; return m; }
            while (true) {
                ws();
                if (i >= s.length() || s.charAt(i) != '"') throw err();
                String k = str();
                ws();
                if (i >= s.length() || s.charAt(i) != ':') throw err();
                i++;
                ws();
                m.put(k, value(depth + 1));
                ws();
                if (i >= s.length()) throw err();
                char d = s.charAt(i++);
                if (d == ',') continue;
                if (d == '}') return m;
                throw err();
            }
        }
        if (c == '[') {
            i++;
            List<Object> a = new ArrayList<>();
            ws();
            if (i < s.length() && s.charAt(i) == ']') { i++; return a; }
            while (true) {
                ws();
                a.add(value(depth + 1));
                ws();
                if (i >= s.length()) throw err();
                char d = s.charAt(i++);
                if (d == ',') continue;
                if (d == ']') return a;
                throw err();
            }
        }
        if (c == '"') return str();
        if (s.startsWith("true", i)) { i += 4; return Boolean.TRUE; }
        if (s.startsWith("false", i)) { i += 5; return Boolean.FALSE; }
        if (s.startsWith("null", i)) { i += 4; return null; }
        return number();
    }

    private Object number() {
        int st = i;
        if (i < s.length() && s.charAt(i) == '-') i++;
        boolean frac = false;
        while (i < s.length()) {
            char c = s.charAt(i);
            if (c >= '0' && c <= '9') i++;
            else if (c == '.' || c == 'e' || c == 'E' || c == '+' || c == '-') { frac = true; i++; }
            else break;
        }
        String t = s.substring(st, i);
        if (t.isEmpty() || t.equals("-")) throw err();
        try {
            if (!frac && t.length() < 18) return Long.parseLong(t);
            double d = Double.parseDouble(t);
            if (d == Math.rint(d) && Math.abs(d) < 9e15) return (long) d;
            return d;
        } catch (NumberFormatException e) { throw err(); }
    }

    private String str() {
        i++;
        StringBuilder b = null;
        int st = i;
        while (true) {
            if (i >= s.length()) throw err();
            char c = s.charAt(i);
            if (c == '"') {
                String r = b == null ? s.substring(st, i) : b.append(s, st, i).toString();
                i++;
                return r;
            }
            if (c == '\\') {
                if (b == null) b = new StringBuilder();
                b.append(s, st, i);
                i++;
                if (i >= s.length()) throw err();
                char e = s.charAt(i++);
                switch (e) {
                    case '"': b.append('"'); break;
                    case '\\': b.append('\\'); break;
                    case '/': b.append('/'); break;
                    case 'b': b.append('\b'); break;
                    case 'f': b.append('\f'); break;
                    case 'n': b.append('\n'); break;
                    case 'r': b.append('\r'); break;
                    case 't': b.append('\t'); break;
                    case 'u':
                        if (i + 4 > s.length()) throw err();
                        try { b.append((char) Integer.parseInt(s.substring(i, i + 4), 16)); } catch (NumberFormatException x) { throw err(); }
                        i += 4;
                        break;
                    default: throw err();
                }
                st = i;
                continue;
            }
            if (c < 0x20) throw err();
            i++;
        }
    }

    public static String str(Object o) {
        StringBuilder b = new StringBuilder();
        write(b, o, 0);
        return b.toString();
    }

    @SuppressWarnings("unchecked")
    private static void write(StringBuilder b, Object o, int depth) {
        if (depth > 200) throw new IllegalArgumentException("JSON juda chuqur");
        if (o == null) { b.append("null"); return; }
        if (o instanceof String) { quote(b, (String) o); return; }
        if (o instanceof Boolean) { b.append(((Boolean) o) ? "true" : "false"); return; }
        if (o instanceof Double || o instanceof Float) {
            double d = ((Number) o).doubleValue();
            if (Double.isNaN(d) || Double.isInfinite(d)) b.append("null");
            else if (d == Math.rint(d) && Math.abs(d) < 9e15) b.append((long) d);
            else b.append(Double.toString(d));
            return;
        }
        if (o instanceof Number) { b.append(((Number) o).longValue()); return; }
        if (o instanceof Map) {
            b.append('{');
            boolean first = true;
            for (Map.Entry<String, Object> e : ((Map<String, Object>) o).entrySet()) {
                if (!first) b.append(',');
                first = false;
                quote(b, String.valueOf(e.getKey()));
                b.append(':');
                write(b, e.getValue(), depth + 1);
            }
            b.append('}');
            return;
        }
        if (o instanceof Collection) {
            b.append('[');
            boolean first = true;
            for (Object x : (Collection<Object>) o) {
                if (!first) b.append(',');
                first = false;
                write(b, x, depth + 1);
            }
            b.append(']');
            return;
        }
        if (o instanceof Object[]) {
            List<Object> l = new ArrayList<>();
            for (Object x : (Object[]) o) l.add(x);
            write(b, l, depth);
            return;
        }
        quote(b, o.toString());
    }

    private static final char[] HEX = "0123456789abcdef".toCharArray();

    private static void quote(StringBuilder b, String s) {
        b.append('"');
        for (int k = 0; k < s.length(); k++) {
            char c = s.charAt(k);
            switch (c) {
                case '"': b.append("\\\""); break;
                case '\\': b.append("\\\\"); break;
                case '\n': b.append("\\n"); break;
                case '\r': b.append("\\r"); break;
                case '\t': b.append("\\t"); break;
                default:
                    if (c < 0x20 || c == ' ' || c == ' ') {
                        b.append("\\u00").append(HEX[(c >> 4) & 15]).append(HEX[c & 15]);
                        if (c >= 0x100) { b.setLength(b.length() - 6); b.append("\\u").append(HEX[(c >> 12) & 15]).append(HEX[(c >> 8) & 15]).append(HEX[(c >> 4) & 15]).append(HEX[c & 15]); }
                    } else b.append(c);
            }
        }
        b.append('"');
    }

    /* ---- yordamchilar: JavaScript'dagi kabi yumshoq o'qish ---- */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> obj(Object o) { return o instanceof Map ? (Map<String, Object>) o : null; }

    @SuppressWarnings("unchecked")
    public static List<Object> arr(Object o) { return o instanceof List ? (List<Object>) o : null; }

    /** Number(x) || 0 */
    public static double num(Object o) {
        if (o instanceof Number) { double d = ((Number) o).doubleValue(); return Double.isNaN(d) ? 0 : d; }
        if (o instanceof Boolean) return ((Boolean) o) ? 1 : 0;
        if (o instanceof String) {
            String t = ((String) o).trim();
            if (t.isEmpty()) return 0;
            try { double d = Double.parseDouble(t); return Double.isNaN(d) ? 0 : d; } catch (NumberFormatException e) { return 0; }
        }
        return 0;
    }

    public static long lng(Object o) { double d = num(o); return Double.isInfinite(d) ? 0 : (long) d; }

    /** String(x || '') */
    public static String s(Object o) {
        if (o == null || Boolean.FALSE.equals(o)) return "";
        if (o instanceof String) return (String) o;
        if (o instanceof Number) { String t = str(o); return t; }
        return String.valueOf(o);
    }

    public static Map<String, Object> map(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int k = 0; k + 1 < kv.length; k += 2) m.put((String) kv[k], kv[k + 1]);
        return m;
    }
}
