package com.novateleop.discovery;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * LLMNR (RFC 4795) name query for an IPv4 address: DNS message format, QTYPE A, QCLASS IN,
 * sent to UDP 224.0.0.252:5355. Pure Java (host-testable).
 */
public final class LlmnrCodec {
    public static final String MULTICAST_ADDRESS = "224.0.0.252";
    public static final int PORT = 5355;
    private static final int TYPE_A = 1;
    private static final int CLASS_IN = 1;
    private static final int HEADER_SIZE = 12;
    private static final int MAX_POINTER_JUMPS = 16;

    private LlmnrCodec() {}

    /** True for a single-label host name LLMNR can carry (letters, digits, '-', '_'; 1..63). */
    public static boolean validName(String name) {
        if (name == null || name.isEmpty() || name.length() > 63) return false;
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '-' || c == '_';
            if (!ok) return false;
        }
        return true;
    }

    /** One question: name, A, IN. Flags are all zero (standard query). */
    public static byte[] buildQuery(int id, String name) {
        if (!validName(name)) throw new IllegalArgumentException("not a single-label host name: " + name);
        byte[] label = name.getBytes(StandardCharsets.US_ASCII);
        ByteArrayOutputStream o = new ByteArrayOutputStream(HEADER_SIZE + label.length + 6);
        o.write(id >>> 8);
        o.write(id);
        o.write(0);                 // QR=0 OPCODE=0 C=0 TC=0 T=0
        o.write(0);                 // RCODE=0
        o.write(0);
        o.write(1);                 // QDCOUNT
        for (int i = 0; i < 6; i++) o.write(0);   // ANCOUNT, NSCOUNT, ARCOUNT
        o.write(label.length);
        o.write(label, 0, label.length);
        o.write(0);                 // root
        o.write(0);
        o.write(TYPE_A);
        o.write(0);
        o.write(CLASS_IN);
        return o.toByteArray();
    }

    /**
     * IPv4 addresses (dotted) from the A records of a response to our query. Empty if the
     * datagram is not a positive response with this id for this name. Every length and
     * compression pointer is bounds-checked; records of other types or names are skipped.
     */
    public static List<String> parseResponse(byte[] d, int len, int expectedId, String expectedName) {
        List<String> out = new ArrayList<String>();
        if (d == null || len < HEADER_SIZE || len > d.length) return out;
        if (u16(d, 0) != (expectedId & 0xffff)) return out;
        int flags = u16(d, 2);
        if ((flags & 0x8000) == 0) return out;          // QR: must be a response
        if ((flags & 0x7800) != 0) return out;          // OPCODE must be 0
        if ((flags & 0x000f) != 0) return out;          // RCODE must be 0
        int qd = u16(d, 4), an = u16(d, 6);
        if (qd > 1) return out;                         // RFC 4795: exactly one question
        String want = expectedName.toLowerCase(Locale.ROOT);
        int[] pos = {HEADER_SIZE};
        for (int i = 0; i < qd; i++) {
            String qname = readName(d, len, pos);
            if (qname == null || pos[0] + 4 > len) return out;
            if (!qname.equals(want)) return out;
            pos[0] += 4;
        }
        for (int i = 0; i < an; i++) {
            String owner = readName(d, len, pos);
            if (owner == null || pos[0] + 10 > len) break;
            int type = u16(d, pos[0]), cls = u16(d, pos[0] + 2) & 0x7fff, rdlen = u16(d, pos[0] + 8);
            int rdata = pos[0] + 10;
            if (rdata + rdlen > len) break;
            if (type == TYPE_A && cls == CLASS_IN && rdlen == 4 && owner.equals(want)) {
                String ip = NetUtil.formatIpv4(d, rdata);
                if (!out.contains(ip)) out.add(ip);
            }
            pos[0] = rdata + rdlen;
        }
        return out;
    }

    /** Reads a possibly compressed domain name at pos[0], advances pos[0] past it in the
     *  original stream. Returns it lower-cased without the trailing dot, or null if malformed. */
    static String readName(byte[] d, int len, int[] pos) {
        StringBuilder sb = new StringBuilder();
        int p = pos[0], jumps = 0, after = -1;
        while (true) {
            if (p >= len) return null;
            int c = d[p] & 0xff;
            if (c == 0) {
                p++;
                break;
            }
            if ((c & 0xc0) == 0xc0) {
                if (p + 1 >= len || ++jumps > MAX_POINTER_JUMPS) return null;
                if (after < 0) after = p + 2;
                p = ((c & 0x3f) << 8) | (d[p + 1] & 0xff);
                continue;
            }
            if ((c & 0xc0) != 0 || p + 1 + c > len) return null;
            if (sb.length() > 0) sb.append('.');
            for (int i = 0; i < c; i++) sb.append((char) (d[p + 1 + i] & 0xff));
            if (sb.length() > 255) return null;
            p += 1 + c;
        }
        pos[0] = after >= 0 ? after : p;
        return sb.toString().toLowerCase(Locale.ROOT);
    }

    private static int u16(byte[] d, int off) {
        return ((d[off] & 0xff) << 8) | (d[off + 1] & 0xff);
    }
}
