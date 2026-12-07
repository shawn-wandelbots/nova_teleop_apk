package com.novateleop.discovery;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The robots the operator has connected to before, and the merge of those with what the network
 * search finds now. A robot is recognised by what it says about itself (model + robot id from the
 * search reply), never by its address, because addresses come from DHCP and change.
 * A robot that was added by hand and has no identity is recognised by the text typed (address or URL).
 * Pure Java (host-testable).
 */
public final class KnownRobots {
    public static final String FILE_NAME = "nova_teleop_robots.txt";
    public static final String DEV_MODEL = "DEV";
    private static final int MAX_SAVED = 20;

    /** One robot, as saved on the headset. */
    public static final class Saved {
        public String model = "";
        public String robotId = "";
        public String host = "";      // address or URL as last used (an address for a found robot)
        public int port = TeleopSettings.DEFAULT_ROBOT_PORT;
        public long lastSeenMs;

        public String key() {
            return keyOf(model, robotId, host);
        }
    }

    /** One line of the list on the setup screen. */
    public static final class Row {
        public String key;
        public String model = "";
        public String robotId = "";
        public String host = "";      // what to connect to (address, or URL as typed)
        public int port = TeleopSettings.DEFAULT_ROBOT_PORT;
        public String mode = "";      // "test", "live" or "" (unknown)
        public boolean found;         // answered the network search just now
        public boolean lastUsed;      // the robot chosen the last time
        public boolean dev;           // the DEV stand-in: no real robot
        public long lastSeenMs;

        public String title() {
            if (!model.isEmpty()) return model;
            return host;
        }
    }

    private KnownRobots() {}

    public static String keyOf(String model, String robotId, String host) {
        if (model.isEmpty() && robotId.isEmpty()) return "manual|" + host.toLowerCase();
        return model + "|" + robotId;
    }

    public static boolean isDev(String model) {
        return DEV_MODEL.equals(model);
    }

    /** Found robots first (last used on top), then robots connected before and not found now. */
    public static List<Row> merge(List<BridgeAt> found, List<Saved> saved, String lastKey) {
        Map<String, Row> rows = new LinkedHashMap<String, Row>();
        for (BridgeAt b : found) {
            Row r = new Row();
            r.model = b.info.model;
            r.robotId = b.info.robotId;
            r.host = b.address;
            r.port = b.info.dataPort > 0 ? b.info.dataPort : TeleopSettings.DEFAULT_ROBOT_PORT;
            r.mode = b.info.publishing() ? "live" : (b.info.dryRun() ? "test" : "");
            r.found = true;
            r.key = keyOf(r.model, r.robotId, r.host);
            r.dev = isDev(r.model);
            rows.put(r.key, r);
        }
        for (Saved s : saved) {
            Row r = rows.get(s.key());
            if (r == null) {
                r = new Row();
                r.model = s.model;
                r.robotId = s.robotId;
                r.host = s.host;
                r.port = s.port;
                r.key = s.key();
                r.dev = isDev(s.model);
                rows.put(r.key, r);
            }
            r.lastSeenMs = s.lastSeenMs;
        }
        List<Row> out = new ArrayList<Row>(rows.values());
        for (Row r : out) r.lastUsed = r.key.equals(lastKey);
        // stable order: found before not-found, last used first within each group
        List<Row> sorted = new ArrayList<Row>();
        for (int pass = 0; pass < 4; pass++) {
            for (Row r : out) {
                int p = (r.found ? 0 : 2) + (r.lastUsed ? 0 : 1);
                if (p == pass) sorted.add(r);
            }
        }
        return sorted;
    }

    /** A search answer: the bridge's description and the address it came from. */
    public static final class BridgeAt {
        public final BridgeInfo info;
        public final String address;

        public BridgeAt(BridgeInfo info, String address) {
            this.info = info;
            this.address = address;
        }
    }

    /** Index of the row to preselect: the last used one if it is there, else -1. */
    public static int preselect(List<Row> rows) {
        for (int i = 0; i < rows.size(); i++) {
            if (rows.get(i).lastUsed) return i;
        }
        return -1;
    }

    /** Remember a robot (newest first, no duplicates by identity, at most 20). */
    public static List<Saved> remember(List<Saved> saved, Saved s) {
        List<Saved> out = new ArrayList<Saved>();
        out.add(s);
        for (Saved o : saved) {
            if (!o.key().equals(s.key()) && out.size() < MAX_SAVED) out.add(o);
        }
        return out;
    }

    public static List<Saved> forget(List<Saved> saved, String key) {
        List<Saved> out = new ArrayList<Saved>();
        for (Saved o : saved) {
            if (!o.key().equals(key)) out.add(o);
        }
        return out;
    }

    // ---- storage: one robot per line, tab separated; first line "last <key>" -----------------

    public static String toText(List<Saved> saved, String lastKey) {
        StringBuilder sb = new StringBuilder();
        sb.append("last\t").append(clean(lastKey == null ? "" : lastKey)).append('\n');
        for (Saved s : saved) {
            sb.append("robot\t").append(clean(s.model)).append('\t').append(clean(s.robotId)).append('\t')
                    .append(clean(s.host)).append('\t').append(s.port).append('\t').append(s.lastSeenMs).append('\n');
        }
        return sb.toString();
    }

    private static String clean(String s) {
        return s.replace('\t', ' ').replace('\n', ' ').replace('\r', ' ');
    }

    /** Lenient: lines that do not parse are skipped. */
    public static List<Saved> savedFromText(String text) {
        List<Saved> out = new ArrayList<Saved>();
        if (text == null) return out;
        for (String line : text.split("\n")) {
            String[] p = line.split("\t", -1);
            if (p.length != 6 || !p[0].equals("robot")) continue;
            Saved s = new Saved();
            s.model = p[1];
            s.robotId = p[2];
            s.host = p[3];
            try {
                s.port = Integer.parseInt(p[4]);
                s.lastSeenMs = Long.parseLong(p[5]);
            } catch (NumberFormatException e) {
                continue;
            }
            if (s.host.isEmpty() || !NetUtil.portAllowed(s.port)) continue;
            out.add(s);
            if (out.size() >= MAX_SAVED) break;
        }
        return out;
    }

    public static String lastKeyFromText(String text) {
        if (text == null) return "";
        for (String line : text.split("\n")) {
            if (line.startsWith("last\t")) return line.substring(5);
        }
        return "";
    }

    public static String readFile(File f) {
        if (f == null || !f.isFile() || f.length() > 65536) return "";
        try {
            FileInputStream in = new FileInputStream(f);
            try {
                byte[] buf = new byte[(int) f.length()];
                int n = 0;
                while (n < buf.length) {
                    int r = in.read(buf, n, buf.length - n);
                    if (r < 0) break;
                    n += r;
                }
                return new String(buf, 0, n, StandardCharsets.UTF_8);
            } finally {
                in.close();
            }
        } catch (IOException e) {
            return "";
        }
    }

    public static void writeFile(File f, String text) throws IOException {
        File tmp = new File(f.getPath() + ".tmp");
        FileOutputStream out = new FileOutputStream(tmp);
        try {
            out.write(text.getBytes(StandardCharsets.UTF_8));
            out.getFD().sync();
        } finally {
            out.close();
        }
        if (!tmp.renameTo(f)) {
            tmp.delete();
            throw new IOException("could not replace " + f.getName());
        }
    }
}
