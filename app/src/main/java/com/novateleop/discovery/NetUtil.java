package com.novateleop.discovery;

/** IPv4 / port helpers shared by the setup screen and discovery. Pure Java (host-testable). */
public final class NetUtil {
    /** The robot's own live teleop ports. The app never sends to them. Same list as wire.h. */
    private static final int[] FORBIDDEN_PORTS = {25618, 25619, 15000, 51000};

    private NetUtil() {}

    public static boolean portForbidden(int port) {
        for (int p : FORBIDDEN_PORTS) {
            if (p == port) return true;
        }
        return false;
    }

    /** A port the app may send to: 1..65535 and not one of the robot's own teleop ports. */
    public static boolean portAllowed(int port) {
        return port >= 1 && port <= 65535 && !portForbidden(port);
    }

    /** Parses a decimal port; -1 if it is not a number in 1..65535. */
    public static int parsePort(String s) {
        if (s == null) return -1;
        s = s.trim();
        if (s.isEmpty() || s.length() > 5) return -1;
        for (int i = 0; i < s.length(); i++) {
            if (s.charAt(i) < '0' || s.charAt(i) > '9') return -1;
        }
        int v = Integer.parseInt(s);
        return v >= 1 && v <= 65535 ? v : -1;
    }

    /** Dotted quad to 4 bytes; null unless it is exactly four decimal fields 0..255 (same rule
     *  as is_ipv4_literal() in config.cpp: no blanks, at most three digits per field). */
    public static byte[] parseIpv4(String s) {
        if (s == null) return null;
        byte[] out = new byte[4];
        int part = 0, i = 0, n = s.length();
        while (true) {
            int start = i, v = 0;
            while (i < n && s.charAt(i) >= '0' && s.charAt(i) <= '9') {
                v = v * 10 + (s.charAt(i) - '0');
                if (v > 255) return null;
                i++;
            }
            if (i == start || i - start > 3) return null;
            out[part++] = (byte) v;
            if (i == n) break;
            if (s.charAt(i) != '.' || part == 4) return null;
            i++;
        }
        return part == 4 ? out : null;
    }

    public static boolean isIpv4Literal(String s) {
        return parseIpv4(s) != null;
    }

    public static String formatIpv4(byte[] b, int off) {
        return (b[off] & 0xff) + "." + (b[off + 1] & 0xff) + "." + (b[off + 2] & 0xff) + "." + (b[off + 3] & 0xff);
    }

    public static long toLong(byte[] ip) {
        return ((ip[0] & 0xffL) << 24) | ((ip[1] & 0xffL) << 16) | ((ip[2] & 0xffL) << 8) | (ip[3] & 0xffL);
    }

    /** Directed broadcast address of the subnet (address | ~netmask); null for bad input or a
     *  prefix that has no broadcast address (/31, /32). */
    public static String broadcastAddress(String ip, int prefixLength) {
        byte[] a = parseIpv4(ip);
        if (a == null || prefixLength < 1 || prefixLength > 30) return null;
        long host = (1L << (32 - prefixLength)) - 1;
        long b = toLong(a) | host;
        byte[] out = {(byte) (b >>> 24), (byte) (b >>> 16), (byte) (b >>> 8), (byte) b};
        return formatIpv4(out, 0);
    }
}
