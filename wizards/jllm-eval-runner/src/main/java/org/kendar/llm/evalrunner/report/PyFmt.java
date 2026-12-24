package org.kendar.llm.evalrunner.report;

import com.fasterxml.jackson.databind.JsonNode;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

/**
 * Text and number formatting with the exact output of the Python report code it replaces (format specs, {@code str()} /
 * {@code repr()} of JSON values, {@code json.dumps}, {@code str.splitlines}, code point string order).
 */
public final class PyFmt {
    /** Python string order (code points), for sorts that must match {@code sorted()}. */
    public static final Comparator<String> CODE_POINT_ORDER = PyFmt::compareCodePoints;

    private PyFmt() {
    }

    /** {@code f"{v:.Nf}"}: the exact binary value rounded half-even, as Python does. */
    /**
     * A cost in USD, or {@code -} when unknown: null, or 0 with tokens used (the run had no price, {@code PRICE_*} unset;
     * not a free run).
     */
    public static String cost(Double usd, Long tokens, int decimals) {
        return usd == null || usd == 0 && tokens != null && tokens > 0 ? "-" : fixed(usd, decimals);
    }

    public static String fixed(double v, int decimals) {
        if (Double.isNaN(v)) {
            return "nan";
        }
        if (Double.isInfinite(v)) {
            return v > 0 ? "inf" : "-inf";
        }
        boolean negative = v < 0 || (v == 0 && 1 / v < 0); // Python keeps the sign of a value rounded to zero
        String s = new BigDecimal(Math.abs(v)).setScale(decimals, RoundingMode.HALF_EVEN).toPlainString();
        return negative ? "-" + s : s;
    }

    /** {@code f"{v:.N%}"}: the value times 100 (a double product, as CPython does), fixed, then {@code %}. */
    public static String percent(double v, int decimals) {
        return fixed(v * 100, decimals) + "%";
    }

    /** {@code round(v, n)} of a float. */
    public static double round(double v, int decimals) {
        if (Double.isNaN(v) || Double.isInfinite(v)) {
            return v;
        }
        return new BigDecimal(v).setScale(decimals, RoundingMode.HALF_EVEN).doubleValue();
    }

    /** Token counts as 1.2k / 3.4M. */
    public static String human(long n) {
        if (n >= 1_000_000) {
            return fixed(n / 1e6, 1) + "M";
        }
        return n >= 1000 ? fixed(n / 1e3, 1) + "k" : Long.toString(n);
    }

    /** {@code 13h 20m}, {@code 15m 02s}, {@code 42s}; {@code -} when unknown. */
    public static String duration(Long seconds) {
        if (seconds == null) {
            return "-";
        }
        long s = seconds;
        long h = Math.floorDiv(s, 3600);
        long rest = Math.floorMod(s, 3600);
        long m = rest / 60;
        long sec = rest % 60;
        if (h != 0) {
            return h + "h " + String.format("%02d", m) + "m";
        }
        return m != 0 ? m + "m " + String.format("%02d", sec) + "s" : sec + "s";
    }

    /** A markdown table cell: {@code |} escaped, newlines as spaces. */
    public static String cell(String v) {
        return v.replace("|", "\\|").replace("\n", " ");
    }

    /** {@code repr(float)}: the shortest round-trip digits, exponent form below 1e-4 and from 1e16. */
    public static String floatRepr(double d) {
        if (Double.isNaN(d)) {
            return "nan";
        }
        if (Double.isInfinite(d)) {
            return d > 0 ? "inf" : "-inf";
        }
        if (d == 0) {
            return (1 / d) < 0 ? "-0.0" : "0.0";
        }
        BigDecimal bd = new BigDecimal(Double.toString(d)).stripTrailingZeros();
        String sign = bd.signum() < 0 ? "-" : "";
        String digits = bd.unscaledValue().abs().toString();
        int exp = digits.length() - 1 - bd.scale(); // decimal exponent of the leading digit
        if (exp < -4 || exp >= 16) {
            String mant = digits.length() > 1 ? digits.charAt(0) + "." + digits.substring(1) : digits;
            String e = Integer.toString(Math.abs(exp));
            return sign + mant + "e" + (exp < 0 ? "-" : "+") + (e.length() < 2 ? "0" + e : e);
        }
        String plain = bd.abs().toPlainString();
        return sign + (plain.contains(".") ? plain : plain + ".0");
    }

    /** {@code str(v)} of a value parsed from JSON by Python ({@code True}, {@code None}, {@code ['a', 1]}, ...). */
    public static String str(JsonNode v) {
        return v != null && v.isTextual() ? v.textValue() : repr(v);
    }

    /** {@code repr(v)} of a value parsed from JSON by Python. */
    public static String repr(JsonNode v) {
        if (v == null || v.isNull() || v.isMissingNode()) {
            return "None";
        }
        if (v.isBoolean()) {
            return v.booleanValue() ? "True" : "False";
        }
        if (v.isIntegralNumber()) {
            return v.bigIntegerValue().toString();
        }
        if (v.isNumber()) {
            return floatRepr(v.doubleValue());
        }
        if (v.isTextual()) {
            return stringRepr(v.textValue());
        }
        if (v.isArray()) {
            List<String> items = new ArrayList<>();
            v.forEach(x -> items.add(repr(x)));
            return "[" + String.join(", ", items) + "]";
        }
        List<String> items = new ArrayList<>();
        for (Iterator<Map.Entry<String, JsonNode>> it = v.fields(); it.hasNext(); ) {
            Map.Entry<String, JsonNode> e = it.next();
            items.add(stringRepr(e.getKey()) + ": " + repr(e.getValue()));
        }
        return "{" + String.join(", ", items) + "}";
    }

    /** {@code repr(str)}: single quotes unless the text holds a single quote and no double quote. */
    public static String stringRepr(String s) {
        char q = s.indexOf('\'') >= 0 && s.indexOf('"') < 0 ? '"' : '\'';
        StringBuilder b = new StringBuilder().append(q);
        s.codePoints().forEach(c -> {
            if (c == q || c == '\\') {
                b.append('\\').appendCodePoint(c);
            } else if (c == '\n') {
                b.append("\\n");
            } else if (c == '\r') {
                b.append("\\r");
            } else if (c == '\t') {
                b.append("\\t");
            } else if (c < 0x20 || c == 0x7f) {
                b.append(String.format("\\x%02x", c));
            } else if (c >= 0x80 && !printable(c)) {
                b.append(c <= 0xff ? String.format("\\x%02x", c) : c <= 0xffff ? String.format("\\u%04x", c)
                        : String.format("\\U%08x", c));
            } else {
                b.appendCodePoint(c);
            }
        });
        return b.append(q).toString();
    }

    private static boolean printable(int c) {
        int t = Character.getType(c);
        return !(t == Character.CONTROL || t == Character.FORMAT || t == Character.SURROGATE || t == Character.PRIVATE_USE
                || t == Character.UNASSIGNED || t == Character.LINE_SEPARATOR || t == Character.PARAGRAPH_SEPARATOR
                || (t == Character.SPACE_SEPARATOR && c != ' '));
    }

    /** A JSON string as {@code json.dumps} writes it (ensure_ascii). */
    public static String jsonString(String s) {
        StringBuilder b = new StringBuilder("\"");
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> b.append("\\\"");
                case '\\' -> b.append("\\\\");
                case '\n' -> b.append("\\n");
                case '\r' -> b.append("\\r");
                case '\t' -> b.append("\\t");
                case '\b' -> b.append("\\b");
                case '\f' -> b.append("\\f");
                default -> {
                    if (c < 0x20 || c > 0x7e && c != 0x7f) {
                        b.append(String.format("\\u%04x", (int) c));
                    } else {
                        b.append(c);
                    }
                }
            }
        }
        return b.append('"').toString();
    }

    /** {@code json.dumps(v)} of a scalar or a list/map of scalars; {@code compact} uses the separators {@code (",", ":")}. */
    public static String json(Object v, boolean compact) {
        if (v == null) {
            return "null";
        }
        if (v instanceof String s) {
            return jsonString(s);
        }
        if (v instanceof Boolean bo) {
            return bo ? "true" : "false";
        }
        if (v instanceof Double d) {
            return Double.isNaN(d) ? "NaN" : Double.isInfinite(d) ? (d > 0 ? "Infinity" : "-Infinity") : floatRepr(d);
        }
        if (v instanceof Number n) {
            return n.toString();
        }
        String item = compact ? "," : ", ";
        String kv = compact ? ":" : ": ";
        if (v instanceof Map<?, ?> m) {
            List<String> parts = new ArrayList<>();
            m.forEach((k, x) -> parts.add(jsonString(String.valueOf(k)) + kv + json(x, compact)));
            return "{" + String.join(item, parts) + "}";
        }
        if (v instanceof Iterable<?> it) {
            List<String> parts = new ArrayList<>();
            it.forEach(x -> parts.add(json(x, compact)));
            return "[" + String.join(item, parts) + "]";
        }
        throw new IllegalArgumentException("not a JSON value: " + v.getClass());
    }

    /** {@code str.splitlines()}. */
    public static List<String> splitLines(String text) {
        List<String> out = new ArrayList<>();
        int start = 0;
        int i = 0;
        int n = text.length();
        while (i < n) {
            char c = text.charAt(i);
            boolean sep = c == '\n' || c == '\r' || c == 0x0b || c == 0x0c || c == 0x1c || c == 0x1d || c == 0x1e
                    || c == 0x85 || c == 0x2028 || c == 0x2029;
            if (!sep) {
                i++;
                continue;
            }
            out.add(text.substring(start, i));
            i += c == '\r' && i + 1 < n && text.charAt(i + 1) == '\n' ? 2 : 1;
            start = i;
        }
        if (start < n) {
            out.add(text.substring(start));
        }
        return out;
    }

    /** Python {@code str.strip()} of whitespace. */
    public static String strip(String s) {
        return s.strip();
    }

    /** {@code Path.read_text(encoding="utf-8")}: universal newlines ({@code \r\n} and {@code \r} become {@code \n}). */
    public static String readText(Path p) {
        try {
            return Files.readString(p, StandardCharsets.UTF_8).replace("\r\n", "\n").replace('\r', '\n');
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** As {@link #readText} with undecodable bytes replaced. */
    public static String readTextLenient(Path p) {
        try {
            return new String(Files.readAllBytes(p), StandardCharsets.UTF_8).replace("\r\n", "\n").replace('\r', '\n');
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** Writes UTF-8 text with {@code \n} line ends, creating the parent folders. */
    public static void writeText(Path p, String text) {
        try {
            if (p.getParent() != null) {
                Files.createDirectories(p.getParent());
            }
            Files.writeString(p, text, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    static int compareCodePoints(String a, String b) {
        int i = 0;
        int j = 0;
        while (i < a.length() && j < b.length()) {
            int ca = a.codePointAt(i);
            int cb = b.codePointAt(j);
            if (ca != cb) {
                return Integer.compare(ca, cb);
            }
            i += Character.charCount(ca);
            j += Character.charCount(cb);
        }
        return Integer.compare(a.length() - i, b.length() - j);
    }
}
