package com.novateleop.discovery;

import java.util.Random;
import java.util.zip.CRC32;

/**
 * "NTC1" session datagram: tells the robot that this headset has connected (hello) or has
 * closed the connection (goodbye). The robot opens its control web page on hello and closes
 * it on goodbye. The four-letter word is what the operator types into that page to unlock it.
 *
 * 20 bytes, little-endian: "NTC1", version 1, kind, reserved u16 = 0, session u32, word (4
 * capital letters), crc32 of the first 16 bytes. Same layout as robot/session.py in the bridge.
 */
public final class WebSessionCodec {
    public static final int DEFAULT_PORT = 39502;
    public static final int WEB_PORT = 8090;
    public static final int HELLO = 1;
    public static final int BYE = 2;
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
        if (kind != HELLO && kind != BYE) throw new IllegalArgumentException("kind");
        if (!validWord(word)) throw new IllegalArgumentException("word must be four capital letters");
        byte[] b = new byte[SIZE];
        b[0] = 0x4e; b[1] = 0x54; b[2] = 0x43; b[3] = 0x31;      // "NTC1"
        b[4] = 1;
        b[5] = (byte) kind;
        for (int i = 0; i < 4; i++) b[8 + i] = (byte) (session >>> (8 * i));
        for (int i = 0; i < 4; i++) b[12 + i] = (byte) word.charAt(i);
        CRC32 crc = new CRC32();
        crc.update(b, 0, 16);
        long c = crc.getValue();
        for (int i = 0; i < 4; i++) b[16 + i] = (byte) (c >>> (8 * i));
        return b;
    }
}
