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
        System.out.println("SessionHostTest: OK (" + seen.size() + " words)");
    }
}
