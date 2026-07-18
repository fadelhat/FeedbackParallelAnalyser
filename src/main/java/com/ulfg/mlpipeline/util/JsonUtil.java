package com.ulfg.mlpipeline.util;

/**
 * Minimal JSON helper for the flat objects this project exchanges.
 * Zero external dependencies => the project builds from a clean checkout
 * with nothing but the JDK (a submission requirement).
 */
public final class JsonUtil {

    private JsonUtil() { }

    /** Extracts a top-level string value for {@code key}, or null if absent. */
    public static String extractString(String json, String key) {
        int i = valueStart(json, key);
        if (i < 0 || i >= json.length() || json.charAt(i) != '"') return null;
        i++;
        StringBuilder sb = new StringBuilder();
        while (i < json.length()) {
            char c = json.charAt(i);
            if (c == '\\' && i + 1 < json.length()) {
                char n = json.charAt(i + 1);
                switch (n) {
                    case '"' -> sb.append('"');
                    case '\\' -> sb.append('\\');
                    case 'n' -> sb.append('\n');
                    case 't' -> sb.append('\t');
                    case 'r' -> sb.append('\r');
                    case '/' -> sb.append('/');
                    default  -> sb.append(n);
                }
                i += 2;
            } else if (c == '"') {
                break;
            } else {
                sb.append(c);
                i++;
            }
        }
        return sb.toString();
    }

    /** Extracts a top-level numeric value for {@code key}, or {@code def} if absent. */
    public static double extractNumber(String json, String key, double def) {
        int i = valueStart(json, key);
        if (i < 0) return def;
        int j = i;
        while (j < json.length() && (Character.isDigit(json.charAt(j))
                || json.charAt(j) == '.' || json.charAt(j) == '-'
                || json.charAt(j) == 'e' || json.charAt(j) == 'E'
                || json.charAt(j) == '+')) {
            j++;
        }
        if (j == i) return def;
        try {
            return Double.parseDouble(json.substring(i, j));
        } catch (NumberFormatException e) {
            return def;
        }
    }

    /** Index of the first character of the value for {@code key}, or -1. */
    private static int valueStart(String json, String key) {
        String needle = "\"" + key + "\"";
        int k = json.indexOf(needle);
        if (k < 0) return -1;
        int colon = json.indexOf(':', k + needle.length());
        if (colon < 0) return -1;
        int i = colon + 1;
        while (i < json.length() && Character.isWhitespace(json.charAt(i))) i++;
        return i;
    }

    /** Quotes and escapes a string as a JSON string literal. */
    public static String quote(String s) {
        StringBuilder sb = new StringBuilder("\"");
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"'  -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\n' -> sb.append("\\n");
                case '\t' -> sb.append("\\t");
                case '\r' -> sb.append("\\r");
                default   -> {
                    if (c < 0x20) sb.append(String.format("\\u%04x", (int) c));
                    else sb.append(c);
                }
            }
        }
        return sb.append('"').toString();
    }
}
