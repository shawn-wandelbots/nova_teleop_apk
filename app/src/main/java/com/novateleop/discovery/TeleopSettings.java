package com.novateleop.discovery;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

/**
 * The settings the setup screen edits, stored as "key = value" lines in
 * {@code <app files dir>/nova_teleop_settings.conf}. This ONE file is read by the setup screen
 * (this class) and by the immersive activity (config.cpp, same keys and syntax as the adb
 * config file nova_teleop.conf). Pure Java (host-testable).
 */
public final class TeleopSettings {
    public static final String FILE_NAME = "nova_teleop_settings.conf";
    public static final String[] PASSTHROUGH_MODES = {"auto", "alpha_blend", "fb"};
    /** How the robot's head is controlled: by the operator's head, by the hands, or not at all. */
    public static final String[] HEAD_MODES = {"operator", "hands", "locked"};
    public static final int DEFAULT_ROBOT_PORT = 39500;
    public static final int DEFAULT_RATE_HZ = 100;
    public static final int MIN_RATE_HZ = 1;
    public static final int MAX_RATE_HZ = 500;
    public static final int MIN_DISCOVERY_PORT = 1024;

    public String robotIp = "";                       // "" = not configured = the app never sends
    public int robotPort = DEFAULT_ROBOT_PORT;
    public int rateHz = DEFAULT_RATE_HZ;
    public String passthrough = PASSTHROUGH_MODES[0];
    public boolean keepRunningUnworn = true;
    /**
     * "No sensors": the robot uses only the headset and the two controllers (no motion trackers).
     * On by default: most operators have no motion trackers on, and without them the robot's
     * full-body mode gets no body data and does not start.
     */
    public boolean noSensors = true;
    public String headControl = HEAD_MODES[0];
    public int discoveryPort = ProbeCodec.DEFAULT_DISCOVERY_PORT;
    /** Tilt of the robot's head in "locked" (set position) mode: 0 looks straight ahead, positive looks down. */
    public static final int MIN_TILT_DEG = -30;
    public static final int MAX_TILT_DEG = 60;
    public int headTiltDeg = 0;

    /** Null if everything is in range, else the name of the first offending key. */
    public String firstInvalidKey() {
        if (!robotIp.isEmpty() && !NetUtil.isIpv4Literal(robotIp)) return "robot_ip";
        if (!NetUtil.portAllowed(robotPort)) return "robot_port";
        if (rateHz < MIN_RATE_HZ || rateHz > MAX_RATE_HZ) return "rate_hz";
        if (!validPassthrough(passthrough)) return "passthrough";
        if (!validDiscoveryPort(discoveryPort)) return "discovery_port";
        if (headCode(headControl) == 0) return "head_control";
        if (headTiltDeg < MIN_TILT_DEG || headTiltDeg > MAX_TILT_DEG) return "head_tilt";
        return null;
    }

    /** 1 = operator, 2 = hands, 3 = locked (the codes of the session hello); 0 = not valid. */
    public static int headCode(String s) {
        for (int i = 0; i < HEAD_MODES.length; i++) {
            if (HEAD_MODES[i].equals(s)) return i + 1;
        }
        return 0;
    }

    public static boolean validPassthrough(String s) {
        for (String m : PASSTHROUGH_MODES) {
            if (m.equals(s)) return true;
        }
        return false;
    }

    public static boolean validDiscoveryPort(int p) {
        return p >= MIN_DISCOVERY_PORT && NetUtil.portAllowed(p);
    }

    public String toText() {
        StringBuilder sb = new StringBuilder();
        sb.append("# Written by the Nova Teleop setup screen. Same syntax as nova_teleop.conf.\n");
        if (!robotIp.isEmpty()) sb.append("robot_ip = ").append(robotIp).append('\n');
        sb.append("robot_port = ").append(robotPort).append('\n');
        sb.append("rate_hz = ").append(rateHz).append('\n');
        sb.append("passthrough = ").append(passthrough).append('\n');
        sb.append("keep_running_unworn = ").append(keepRunningUnworn ? "true" : "false").append('\n');
        sb.append("discovery_port = ").append(discoveryPort).append('\n');
        sb.append("head_control = ").append(headControl).append('\n');
        sb.append("no_sensors = ").append(noSensors ? "true" : "false").append('\n');
        sb.append("head_tilt = ").append(headTiltDeg).append('\n');
        return sb.toString();
    }

    /** Lenient: a line that is missing, unknown or out of range leaves the default in place. */
    public static TeleopSettings fromText(String text) {
        TeleopSettings s = new TeleopSettings();
        if (text == null) return s;
        for (String raw : text.split("\n")) {
            String line = raw;
            int hash = indexOfComment(line);
            if (hash >= 0) line = line.substring(0, hash);
            int eq = line.indexOf('=');
            if (eq < 0) continue;
            String key = line.substring(0, eq).trim();
            String value = line.substring(eq + 1).trim();
            if (key.equals("robot_ip")) {
                if (value.isEmpty() || NetUtil.isIpv4Literal(value)) s.robotIp = value;
            } else if (key.equals("robot_port")) {
                int p = NetUtil.parsePort(value);
                if (NetUtil.portAllowed(p)) s.robotPort = p;
            } else if (key.equals("rate_hz")) {
                try {
                    int r = (int) Math.round(Double.parseDouble(value));
                    if (r >= MIN_RATE_HZ && r <= MAX_RATE_HZ) s.rateHz = r;
                } catch (NumberFormatException e) {
                    // keep the default
                }
            } else if (key.equals("passthrough")) {
                if (validPassthrough(value)) s.passthrough = value;
            } else if (key.equals("keep_running_unworn")) {
                String v = value.toLowerCase(Locale.ROOT);
                if (v.equals("true") || v.equals("1") || v.equals("yes") || v.equals("on")) s.keepRunningUnworn = true;
                if (v.equals("false") || v.equals("0") || v.equals("no") || v.equals("off")) s.keepRunningUnworn = false;
            } else if (key.equals("discovery_port")) {
                int p = NetUtil.parsePort(value);
                if (validDiscoveryPort(p)) s.discoveryPort = p;
            } else if (key.equals("head_control")) {
                if (headCode(value) != 0) s.headControl = value;
            } else if (key.equals("no_sensors")) {
                String v = value.toLowerCase(Locale.ROOT);
                if (v.equals("true") || v.equals("1") || v.equals("yes") || v.equals("on")) s.noSensors = true;
                if (v.equals("false") || v.equals("0") || v.equals("no") || v.equals("off")) s.noSensors = false;
            } else if (key.equals("head_tilt")) {
                try {
                    int t = Integer.parseInt(value);
                    if (t >= MIN_TILT_DEG && t <= MAX_TILT_DEG) s.headTiltDeg = t;
                } catch (NumberFormatException e) {
                    // keep the default
                }
            }
        }
        return s;
    }

    private static int indexOfComment(String line) {
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (c == '#' || c == ';') return i;
        }
        return -1;
    }

    /** Defaults if the file does not exist or cannot be read. */
    public static TeleopSettings load(File file) {
        if (file == null || !file.isFile() || file.length() > 65536) return new TeleopSettings();
        try {
            FileInputStream in = new FileInputStream(file);
            try {
                byte[] buf = new byte[(int) file.length()];
                int n = 0;
                while (n < buf.length) {
                    int r = in.read(buf, n, buf.length - n);
                    if (r < 0) break;
                    n += r;
                }
                return fromText(new String(buf, 0, n, StandardCharsets.UTF_8));
            } finally {
                in.close();
            }
        } catch (IOException e) {
            return new TeleopSettings();
        }
    }

    /** Writes a temporary file and renames it, so a reader never sees half a file. */
    public void save(File file) throws IOException {
        String bad = firstInvalidKey();
        if (bad != null) throw new IOException("refusing to store an invalid " + bad);
        File tmp = new File(file.getPath() + ".tmp");
        FileOutputStream out = new FileOutputStream(tmp);
        try {
            out.write(toText().getBytes(StandardCharsets.UTF_8));
            out.getFD().sync();
        } finally {
            out.close();
        }
        if (!tmp.renameTo(file)) {
            tmp.delete();
            throw new IOException("could not replace " + file.getName());
        }
    }
}
