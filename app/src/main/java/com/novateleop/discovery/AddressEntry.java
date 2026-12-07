package com.novateleop.discovery;

/**
 * The "Add robot" address entry: four number boxes (the dots are implied) or a URL.
 * PICO's number pad has no "." key, so the dots are never typed. Pure Java (host-testable).
 */
public final class AddressEntry {
    private AddressEntry() {}

    /** Digits only, at most three. */
    public static String cleanPart(String s) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < s.length() && sb.length() < 3; i++) {
            char c = s.charAt(i);
            if (c >= '0' && c <= '9') sb.append(c);
        }
        return sb.toString();
    }

    /** True when a box holds a complete part: three digits, or a value that no digit can extend (26..99 has room, 256+ is invalid). */
    public static boolean partComplete(String part) {
        if (part.length() >= 3) return true;
        if (part.length() == 2) return Integer.parseInt(part) > 25;
        return false;
    }

    /** "a.b.c.d" if all four parts are numbers 0..255, else null. */
    public static String joinIp(String[] parts) {
        if (parts == null || parts.length != 4) return null;
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 4; i++) {
            String p = parts[i] == null ? "" : parts[i].trim();
            if (p.isEmpty() || p.length() > 3) return null;
            int v;
            try {
                v = Integer.parseInt(p);
            } catch (NumberFormatException e) {
                return null;
            }
            if (v < 0 || v > 255) return null;
            if (i > 0) sb.append('.');
            sb.append(v);
        }
        return sb.toString();
    }

    /** The four parts of an address, or four empty strings. */
    public static String[] splitIp(String ip) {
        String[] out = {"", "", "", ""};
        if (ip == null || !NetUtil.isIpv4Literal(ip)) return out;
        String[] p = ip.split("\\.");
        if (p.length == 4) {
            for (int i = 0; i < 4; i++) out[i] = p[i];
        }
        return out;
    }

    /** Host name or URL for a robot: letters, digits, '-', '.', '_' only; an optional scheme and path are dropped. */
    public static String cleanUrl(String s) {
        if (s == null) return null;
        String t = s.trim();
        int scheme = t.indexOf("://");
        if (scheme >= 0) t = t.substring(scheme + 3);
        int slash = t.indexOf('/');
        if (slash >= 0) t = t.substring(0, slash);
        int colon = t.indexOf(':');
        if (colon >= 0) t = t.substring(0, colon);
        if (t.isEmpty() || t.length() > 253 || t.startsWith(".") || t.endsWith(".") || t.contains("..")) return null;
        for (int i = 0; i < t.length(); i++) {
            char c = t.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '-'
                    || c == '.' || c == '_';
            if (!ok) return null;
        }
        return t;
    }
}
