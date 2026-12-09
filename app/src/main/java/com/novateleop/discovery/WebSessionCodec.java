package com.novateleop.discovery;

import java.util.Random;
import java.util.zip.CRC32;

/**
 * "NTC1" session datagram: tells the robot that this headset has connected (hello) or has
 * closed the connection (goodbye). The robot opens its control web page on hello and closes
 * it on goodbye. The four-letter word is what the operator types into that page to unlock it.
 *
 * 20 bytes, little-endian: "NTC1", version 1, kind, argument u16, session u32, word (4
 * capital letters), crc32 of the first 16 bytes. Same layout as robot/session.py in the bridge.
 *
 * The argument of a hello says how the robot's head is controlled (HEAD_*). A command
 * ("return to the start position") carries the command in the high byte and a counter in the
 * low byte; it is sent several times and the robot acts once per counter value.
 */
public final class WebSessionCodec {
    public static final int DEFAULT_PORT = 39502;
    public static final int WEB_PORT = 8090;
    public static final int HELLO = 1;
    public static final int BYE = 2;
    public static final int COMMAND = 3;
    /** Sent with every hello; carries the head tilt and the "no sensors" choice. Older robots ignore this kind. */
    public static final int OPTIONS = 4;
    public static final int TILT_BIAS = 64;
    /** The robot's answer to each hello (robot -> headset). Older robots never send it. */
    public static final int STATE = 5;
    public static final int STATE_UNLOCKED = 1, STATE_TELEOP = 1 << 1, STATE_LIVE = 1 << 2, STATE_FRAMES = 1 << 3,
            STATE_CALIB_KNOWN = 1 << 4, STATE_CALIBRATED = 1 << 5, STATE_INCR_KNOWN = 1 << 6,
            STATE_INCREMENTAL = 1 << 7, STATE_HEAD_KNOWN = 1 << 8, STATE_HEAD_OK = 1 << 9;
    public static final int STATE_ALL = (1 << 10) - 1;
    public static final int HEAD_UNSET = 0;
    public static final int HEAD_OPERATOR = 1;
    public static final int HEAD_HANDS = 2;
    public static final int HEAD_LOCKED = 3;
    public static final int CMD_RETURN_TO_START = 1;
    public static final int SIZE = 20;

    /** Short, common, easy to read aloud and to type. */
    static final String[] WORDS = {
        "LAMP", "FERN", "BOAT", "CAKE", "DESK", "DOOR", "DRUM", "DUCK", "FARM", "FISH", "FROG", "GATE", "GOLD",
        "HAND", "HILL", "JUMP", "KITE", "LAKE", "LEAF", "LION", "MAPS", "MILK", "MINT", "MOON", "NEST", "PARK",
        "PEAR", "PINE", "POND", "RAIN", "RING", "ROAD", "ROCK", "ROOF", "ROSE", "SAIL", "SALT", "SAND", "SEED",
        "SHIP", "SNOW", "SOAP", "SOFA", "SONG", "STAR", "SWAN", "TENT", "TIDE", "TREE", "WAVE", "WIND", "WOLF",
        "WOOD", "WOOL", "YARD", "ZEST", "BELL", "BIRD", "BLUE", "BOOK", "CORN", "CROW", "DAWN", "DEER", "DOVE",
        "FIRE", "FOAM", "FORK", "GLOW", "HARP", "HAWK", "IRIS", "JADE", "KIWI", "LIME", "LYNX", "MOSS", "NOTE",
        "OPAL", "PALM", "PLUM", "REED", "RUBY", "SAGE", "SILK", "TUNA", "VINE", "WREN", "YOGA", "ZINC", "BARN",
        "CAVE", "CLAY", "COIN", "DICE", "DUNE", "ECHO", "FLAG", "GRID", "HIVE",
    };

    private WebSessionCodec() {}

    public static String randomWord(Random rnd) {
        return WORDS[rnd.nextInt(WORDS.length)];
    }

    public static boolean validWord(String word) {
        if (word == null || word.length() != 4) return false;
        for (int i = 0; i < 4; i++) {
            char c = word.charAt(i);
            if (c < 0x41 || c > 0x5a) return false;
        }
        return true;
    }

    public static byte[] pack(int kind, int session, String word) {
        return pack(kind, session, word, 0);
    }

    public static byte[] command(int session, String word, int command, int counter) {
        return pack(COMMAND, session, word, ((command & 0xff) << 8) | (counter & 0xff));
    }

    /** Options datagram: low byte = tilt degrees + 64 (-30..60), high byte bit 0 = no sensors (arms only). */
    public static byte[] options(int session, String word, int tiltDeg, boolean armsOnly) {
        return pack(OPTIONS, session, word, ((armsOnly ? 1 : 0) << 8) | (tiltDeg + TILT_BIAS));
    }

    public static byte[] pack(int kind, int session, String word, int arg) {
        if (kind != HELLO && kind != BYE && kind != COMMAND && kind != OPTIONS) throw new IllegalArgumentException("kind");
        if (kind == BYE && arg != 0) throw new IllegalArgumentException("goodbye takes no argument");
        if (kind == HELLO && (arg < HEAD_UNSET || arg > HEAD_LOCKED)) throw new IllegalArgumentException("head mode");
        if (kind == OPTIONS && ((arg >>> 8) > 1 || (arg & 0xff) - TILT_BIAS < -30 || (arg & 0xff) - TILT_BIAS > 60))
            throw new IllegalArgumentException("options");
        if (kind == COMMAND && (arg >>> 8) != CMD_RETURN_TO_START) throw new IllegalArgumentException("command");
        if (!validWord(word)) throw new IllegalArgumentException("word must be four capital letters");
        byte[] b = new byte[SIZE];
        b[0] = 0x4e; b[1] = 0x54; b[2] = 0x43; b[3] = 0x31;      // "NTC1"
        b[4] = 1;
        b[5] = (byte) kind;
        b[6] = (byte) arg;
        b[7] = (byte) (arg >>> 8);
        for (int i = 0; i < 4; i++) b[8 + i] = (byte) (session >>> (8 * i));
        for (int i = 0; i < 4; i++) b[12 + i] = (byte) word.charAt(i);
        CRC32 crc = new CRC32();
        crc.update(b, 0, 16);
        long c = crc.getValue();
        for (int i = 0; i < 4; i++) b[16 + i] = (byte) (c >>> (8 * i));
        return b;
    }

    /**
     * The state bits of a robot state datagram for this session and word, or -1 when it is not
     * one (wrong size, kind, session, word or checksum).
     */
    public static int parseState(byte[] d, int len, int session, String word) {
        if (d == null || len != SIZE || word == null || word.length() != 4) return -1;
        if (d[0] != 0x4e || d[1] != 0x54 || d[2] != 0x43 || d[3] != 0x31 || d[4] != 1 || d[5] != STATE) return -1;
        int arg = (d[6] & 0xff) | ((d[7] & 0xff) << 8);
        if ((arg & ~STATE_ALL) != 0) return -1;
        int sid = 0;
        for (int i = 0; i < 4; i++) sid |= (d[8 + i] & 0xff) << (8 * i);
        if (sid != session) return -1;
        for (int i = 0; i < 4; i++) if (d[12 + i] != (byte) word.charAt(i)) return -1;
        CRC32 crc = new CRC32();
        crc.update(d, 0, 16);
        long c = crc.getValue();
        for (int i = 0; i < 4; i++) if (d[16 + i] != (byte) (c >>> (8 * i))) return -1;
        return arg;
    }
}
