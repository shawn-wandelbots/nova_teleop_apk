package com.novateleop.discovery;

import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.ByteBuffer;
import java.util.Map;

/**
 * NTD1 discovery probe / reply (nova_teleop_bridge docs/DISCOVERY.md). Pure Java (host-testable).
 *
 * <pre>
 * probe (16 bytes): "NTD1" | u8 version=1 | u8 type=1 | u16 0          | nonce[8]
 * reply           : "NTD1" | u8 version=1 | u8 type=2 | u16 json bytes | nonce[8] | JSON (UTF-8)
 * </pre>
 * Little-endian. A reply is always shorter than 512 bytes.
 */
public final class ProbeCodec {
    public static final int DEFAULT_DISCOVERY_PORT = 39501;
    public static final int VERSION = 1;
    public static final int NONCE_SIZE = 8;
    public static final int PROBE_SIZE = 16;
    public static final int MAX_REPLY_SIZE = 512;
    public static final String PRODUCT = "nova_teleop_bridge";
    private static final byte[] MAGIC = {'N', 'T', 'D', '1'};
    private static final int TYPE_PROBE = 1;
    private static final int TYPE_REPLY = 2;
    private static final int MAX_TEXT = 48;

    private ProbeCodec() {}

    public static byte[] buildProbe(byte[] nonce) {
        if (nonce == null || nonce.length != NONCE_SIZE) throw new IllegalArgumentException("nonce must be 8 bytes");
        byte[] p = new byte[PROBE_SIZE];
        System.arraycopy(MAGIC, 0, p, 0, 4);
        p[4] = VERSION;
        p[5] = TYPE_PROBE;
        System.arraycopy(nonce, 0, p, 8, NONCE_SIZE);
        return p;
    }

    /** The bridge description from a reply to the probe with this nonce; null for anything else
     *  (wrong size, magic, version, type, length field, nonce, JSON or product). */
    public static BridgeInfo parseReply(byte[] d, int len, byte[] nonce) {
        if (d == null || nonce == null || nonce.length != NONCE_SIZE) return null;
        if (len < PROBE_SIZE || len >= MAX_REPLY_SIZE || len > d.length) return null;
        for (int i = 0; i < 4; i++) {
            if (d[i] != MAGIC[i]) return null;
        }
        if (d[4] != VERSION || d[5] != TYPE_REPLY) return null;
        int jsonLen = (d[6] & 0xff) | ((d[7] & 0xff) << 8);
        if (jsonLen != len - PROBE_SIZE) return null;
        for (int i = 0; i < NONCE_SIZE; i++) {
            if (d[8 + i] != nonce[i]) return null;
        }
        String text;
        try {
            text = StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(d, PROBE_SIZE, jsonLen)).toString();
        } catch (CharacterCodingException e) {
            return null;
        }
        Map<String, Object> o = MiniJson.parseObject(text);
        if (o == null) return null;
        if (!PRODUCT.equals(o.get("product"))) return null;
        Object v = o.get("v");
        if (!(v instanceof Long) || ((Long) v).longValue() != VERSION) return null;
        int port = 0;
        Object dp = o.get("data_port");
        if (dp instanceof Long) {
            long l = ((Long) dp).longValue();
            if (l >= 1 && l <= 65535 && NetUtil.portAllowed((int) l)) port = (int) l;
        }
        String mode = text(o.get("mode"));
        if (!BridgeInfo.MODE_DRY_RUN.equals(mode) && !BridgeInfo.MODE_PUBLISH.equals(mode)) mode = "";
        return new BridgeInfo(text(o.get("bridge_version")), text(o.get("model")), text(o.get("robot_id")), port,
                mode, Boolean.TRUE.equals(o.get("sender_locked")));
    }

    /** Network text for display: printable ASCII only, bounded length. */
    private static String text(Object v) {
        if (!(v instanceof String)) return "";
        String s = (String) v;
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < s.length() && sb.length() < MAX_TEXT; i++) {
            char c = s.charAt(i);
            sb.append(c >= 0x20 && c < 0x7f ? c : '?');
        }
        return sb.toString();
    }
}
