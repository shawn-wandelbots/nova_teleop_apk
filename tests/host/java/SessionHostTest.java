import com.novateleop.discovery.WebSessionCodec;
import java.util.Random;

/** NTC1 session datagram: bytes must equal what the bridge (robot/session.py) packs. */
public final class SessionHostTest {
    private static String hex(byte[] b) {
        StringBuilder sb = new StringBuilder();
        for (byte x : b) sb.append(String.format("%02x", x & 0xff));
        return sb.toString();
    }

    private static void check(boolean ok, String what) {
        if (!ok) throw new AssertionError(what);
    }

    public static void main(String[] args) {
        check(hex(WebSessionCodec.pack(WebSessionCodec.HELLO, 0x12345678, "LAMP"))
                .equals("4e54433101010000785634124c414d504508e36f"), "hello bytes");
        check(hex(WebSessionCodec.pack(WebSessionCodec.BYE, 0xFFFFFFFF, "ZEST"))
                .equals("4e54433101020000ffffffff5a4553547ac2f077"), "goodbye bytes");
        check(hex(WebSessionCodec.options(0x12345678, "LAMP", 20, true))
                .equals("4e54433101045401785634124c414d50769630b9"), "options bytes (same as the robot's session.py)");
        check(WebSessionCodec.options(1, "LAMP", -30, false)[6] == 34, "tilt -30 is sent as 34");
        // robot state (kind 5): bytes made by the robot's session.py pack_state
        byte[] st = new byte[20];
        String sh = "4e54433101057300785634124c414d505c4544c2";
        for (int i = 0; i < 20; i++) st[i] = (byte) Integer.parseInt(sh.substring(2 * i, 2 * i + 2), 16);
        int bits = WebSessionCodec.parseState(st, 20, 0x12345678, "LAMP");
        check(bits == (WebSessionCodec.STATE_UNLOCKED | WebSessionCodec.STATE_TELEOP | WebSessionCodec.STATE_CALIB_KNOWN
                | WebSessionCodec.STATE_CALIBRATED | WebSessionCodec.STATE_INCR_KNOWN), "state bits from the robot's bytes");
        check(WebSessionCodec.parseState(st, 20, 0x12345679, "LAMP") == -1, "state of another session is ignored");
        check(WebSessionCodec.parseState(st, 20, 0x12345678, "LAMB") == -1, "state with another word is ignored");
        check(WebSessionCodec.parseState(st, 19, 0x12345678, "LAMP") == -1, "short state is ignored");
        st[6] ^= 1;
        check(WebSessionCodec.parseState(st, 20, 0x12345678, "LAMP") == -1, "state with a bad checksum is ignored");
        byte[] helloDg = WebSessionCodec.pack(WebSessionCodec.HELLO, 0x12345678, "LAMP");
        check(WebSessionCodec.parseState(helloDg, 20, 0x12345678, "LAMP") == -1, "a hello is not a state");
        for (int[] bad : new int[][] {{61, 0}, {-31, 0}}) {
            try {
                WebSessionCodec.options(1, "LAMP", bad[0], bad[1] == 1);
                throw new AssertionError("tilt " + bad[0] + " must be refused");
            } catch (IllegalArgumentException expected) {
                // fine
            }
        }
        com.novateleop.discovery.TeleopSettings ts = new com.novateleop.discovery.TeleopSettings();
        check(ts.noSensors, "No sensors is on by default");
        check(com.novateleop.discovery.TeleopSettings.fromText("").noSensors, "empty settings file: No sensors on");
        ts.noSensors = false;
        ts.headControl = "locked";
        ts.headTiltDeg = 25;
        com.novateleop.discovery.TeleopSettings back = com.novateleop.discovery.TeleopSettings.fromText(ts.toText());
        check(!back.noSensors && back.headTiltDeg == 25 && "locked".equals(back.headControl), "settings round trip (off)");
        ts.noSensors = true;
        check(com.novateleop.discovery.TeleopSettings.fromText(ts.toText()).noSensors, "settings round trip (on)");
        check(com.novateleop.discovery.TeleopSettings.fromText("no_sensors = maybe\n").noSensors, "bad value keeps default");
        Random rnd = new Random(1);
        java.util.Set<String> seen = new java.util.HashSet<String>();
        for (int i = 0; i < 5000; i++) {
            String w = WebSessionCodec.randomWord(rnd);
            check(WebSessionCodec.validWord(w), "word " + w);
            seen.add(w);
        }
        check(seen.size() >= 90, "word list has no duplicates worth of variety: " + seen.size());
        for (String bad : new String[] {null, "", "ABC", "ABCDE", "abcd", "AB1D"}) {
            check(!WebSessionCodec.validWord(bad), "invalid word accepted: " + bad);
            boolean threw = false;
            try {
                WebSessionCodec.pack(WebSessionCodec.HELLO, 1, bad);
            } catch (IllegalArgumentException e) {
                threw = true;
            }
            check(threw, "pack accepted " + bad);
        }
        byte[] hello = WebSessionCodec.pack(WebSessionCodec.HELLO, 7, "LAMP", WebSessionCodec.HEAD_LOCKED);
        check(hello[5] == 1 && hello[6] == 3 && hello[7] == 0, "hello carries the head mode");
        byte[] cmd = WebSessionCodec.command(7, "LAMP", WebSessionCodec.CMD_RETURN_TO_START, 0x1fe);
        check(cmd[5] == 3 && (cmd[6] & 0xff) == 0xfe && cmd[7] == 1, "command carries code and counter");
        check(WebSessionCodec.pack(WebSessionCodec.HELLO, 7, "LAMP")[6] == 0, "old hello has no head mode");
        for (int[] bad : new int[][] {{WebSessionCodec.BYE, 1}, {WebSessionCodec.HELLO, 4}, {WebSessionCodec.COMMAND, 0x0200}}) {
            boolean threw = false;
            try {
                WebSessionCodec.pack(bad[0], 7, "LAMP", bad[1]);
            } catch (IllegalArgumentException e) {
                threw = true;
            }
            check(threw, "pack accepted kind " + bad[0] + " arg " + bad[1]);
        }
        System.out.println("SessionHostTest: OK (" + seen.size() + " words)");
    }
}
