import com.novateleop.discovery.BridgeInfo;
import com.novateleop.discovery.DiscoveryScanner;
import com.novateleop.discovery.LlmnrCodec;
import com.novateleop.discovery.MiniJson;
import com.novateleop.discovery.NetUtil;
import com.novateleop.discovery.ProbeCodec;
import com.novateleop.discovery.RobotEntry;
import com.novateleop.discovery.TeleopSettings;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * Host test for the pure-Java discovery package (no Android, no test framework):
 *   java DiscoveryHostTest <out dir> <path to nova_teleop_bridge>
 * Loopback only, UDP ports >= 39600. The last part starts the bridge's real Python program in
 * dry-run mode and lets the Java scanner find it.
 */
public final class DiscoveryHostTest {
    private static int checks;
    private static int failures;

    private static void check(boolean ok, String what) {
        checks++;
        if (!ok) {
            failures++;
            System.out.println("FAIL: " + what);
        }
    }

    private static void eq(Object got, Object want, String what) {
        check(want == null ? got == null : want.equals(got), what + ": got " + got + ", want " + want);
    }

    private static byte[] hex(String s) {
        s = s.replace(" ", "");
        byte[] b = new byte[s.length() / 2];
        for (int i = 0; i < b.length; i++) b[i] = (byte) Integer.parseInt(s.substring(2 * i, 2 * i + 2), 16);
        return b;
    }

    public static void main(String[] args) throws Exception {
        File out = new File(args[0]);
        File bridge = new File(args[1]);
        testNetUtil();
        testLlmnr();
        testMiniJson();
        testProbe();
        testSettings(out);
        testScanAgainstPythonBridge(bridge, out);
        System.out.println("discovery host test: " + checks + " checks, " + failures + " failures");
        if (failures != 0) System.exit(1);
    }

    // -------------------------------------------------------------------------------------
    private static void testNetUtil() {
        for (String good : new String[] {"192.168.1.20", "0.0.0.0", "255.255.255.255", "10.0.0.1"}) {
            check(NetUtil.isIpv4Literal(good), "valid " + good);
        }
        for (String bad : new String[] {"", "1.2.3", "1.2.3.4.5", "256.1.1.1", "1.2.3.", ".1.2.3", "1..2.3", "a.b.c.d",
                " 1.2.3.4", "1.2.3.4 ", "0001.2.3.4", "1.2.3.-4", "hdu"}) {
            check(!NetUtil.isIpv4Literal(bad), "invalid '" + bad + "'");
        }
        check(!NetUtil.isIpv4Literal(null), "null address");
        eq(NetUtil.broadcastAddress("192.168.1.37", 24), "192.168.1.255", "broadcast /24");
        eq(NetUtil.broadcastAddress("10.20.30.40", 16), "10.20.255.255", "broadcast /16");
        eq(NetUtil.broadcastAddress("172.16.5.130", 25), "172.16.5.255", "broadcast /25");
        eq(NetUtil.broadcastAddress("172.16.5.3", 25), "172.16.5.127", "broadcast /25 low half");
        eq(NetUtil.broadcastAddress("192.168.1.37", 30), "192.168.1.39", "broadcast /30");
        eq(NetUtil.broadcastAddress("10.1.2.3", 8), "10.255.255.255", "broadcast /8");
        eq(NetUtil.broadcastAddress("192.168.1.37", 32), null, "no broadcast for /32");
        eq(NetUtil.broadcastAddress("192.168.1.37", 31), null, "no broadcast for /31");
        eq(NetUtil.broadcastAddress("192.168.1.37", 0), null, "no broadcast for /0");
        eq(NetUtil.broadcastAddress("nonsense", 24), null, "broadcast of bad address");
        for (int p : new int[] {25618, 25619, 15000, 51000}) {
            check(NetUtil.portForbidden(p) && !NetUtil.portAllowed(p), "forbidden port " + p);
        }
        check(NetUtil.portAllowed(39500) && NetUtil.portAllowed(1) && NetUtil.portAllowed(65535), "allowed ports");
        check(!NetUtil.portAllowed(0) && !NetUtil.portAllowed(65536) && !NetUtil.portAllowed(-1), "out-of-range ports");
        eq(NetUtil.parsePort("39500"), 39500, "parsePort");
        eq(NetUtil.parsePort(" 80 "), 80, "parsePort trims");
        for (String bad : new String[] {"", "0", "65536", "12a", "-1", "1.5", "999999", null}) {
            eq(NetUtil.parsePort(bad), -1, "parsePort('" + bad + "')");
        }
    }

    // -------------------------------------------------------------------------------------
    /** A response the way systemd-resolved / Windows build it: question echoed, answer name is
     *  a compression pointer to the question. */
    private static byte[] llmnrResponse(int id, String name, byte[]... answers) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        o.write(id >>> 8);
        o.write(id);
        o.write(0x80);
        o.write(0x00);
        o.write(0);
        o.write(1);
        o.write(0);
        o.write(answers.length);
        o.write(0);
        o.write(0);
        o.write(0);
        o.write(0);
        o.write(name.length());
        o.write(name.getBytes(StandardCharsets.US_ASCII), 0, name.length());
        o.write(0);
        o.write(0);
        o.write(1);
        o.write(0);
        o.write(1);
        for (byte[] a : answers) o.write(a, 0, a.length);
        return o.toByteArray();
    }

    /** Resource record with owner name = pointer to offset 12 (the question name). */
    private static byte[] rr(int type, byte[] rdata) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        o.write(0xc0);
        o.write(12);
        o.write(type >>> 8);
        o.write(type);
        o.write(0);
        o.write(1);
        o.write(0);
        o.write(0);
        o.write(0);
        o.write(30);
        o.write(rdata.length >>> 8);
        o.write(rdata.length);
        o.write(rdata, 0, rdata.length);
        return o.toByteArray();
    }

    private static void testLlmnr() {
        byte[] q = LlmnrCodec.buildQuery(0xbeef, "hdu");
        check(Arrays.equals(q, hex("beef 0000 0001 0000 0000 0000 03 686475 00 0001 0001")), "LLMNR query bytes");
        eq(q.length, 21, "LLMNR query length");
        for (String bad : new String[] {"", "a.b", "has space", "xä", null,
                "0123456789012345678901234567890123456789012345678901234567890123"}) {
            check(!LlmnrCodec.validName(bad), "invalid LLMNR name '" + bad + "'");
            boolean threw = false;
            try {
                LlmnrCodec.buildQuery(1, bad);
            } catch (IllegalArgumentException e) {
                threw = true;
            }
            check(threw, "buildQuery rejects '" + bad + "'");
        }

        byte[] a1 = {(byte) 192, (byte) 168, 1, 20};
        byte[] a2 = {10, 0, 0, 7};
        byte[] r = llmnrResponse(0xbeef, "hdu", rr(1, a1));
        eq(LlmnrCodec.parseResponse(r, r.length, 0xbeef, "hdu"), Arrays.asList("192.168.1.20"), "one A record");
        eq(LlmnrCodec.parseResponse(r, r.length, 0xbeef, "HDU"), Arrays.asList("192.168.1.20"), "name is case-insensitive");
        r = llmnrResponse(0xbeef, "HDU", rr(1, a1));
        eq(LlmnrCodec.parseResponse(r, r.length, 0xbeef, "hdu"), Arrays.asList("192.168.1.20"), "upper-case answer");

        // AAAA first, then two A records, then trailing bytes after the A rdata: the address is
        // NOT "the last four bytes" of the datagram.
        byte[] aaaa = new byte[16];
        aaaa[15] = 9;
        r = llmnrResponse(0xbeef, "hdu", rr(28, aaaa), rr(1, a1), rr(1, a2), rr(1, a1), rr(16, new byte[] {3, 'x', 'y', 'z'}));
        eq(LlmnrCodec.parseResponse(r, r.length, 0xbeef, "hdu"), Arrays.asList("192.168.1.20", "10.0.0.7"),
                "A records among other records, de-duplicated");
        byte[] padded = Arrays.copyOf(r, r.length + 40);
        eq(LlmnrCodec.parseResponse(padded, r.length, 0xbeef, "hdu").size(), 2, "length argument is honoured");

        // answer with an uncompressed owner name
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        byte[] head = llmnrResponse(0x0102, "hdu");
        head[7] = 1;
        o.write(head, 0, head.length);
        byte[] plain = hex("03 686475 00 0001 0001 0000001e 0004 c0a80114");
        o.write(plain, 0, plain.length);
        r = o.toByteArray();
        eq(LlmnrCodec.parseResponse(r, r.length, 0x0102, "hdu"), Arrays.asList("192.168.1.20"), "uncompressed owner name");

        // things that must give nothing
        r = llmnrResponse(0xbeef, "hdu", rr(1, a1));
        check(LlmnrCodec.parseResponse(r, r.length, 0xbee0, "hdu").isEmpty(), "wrong transaction id");
        check(LlmnrCodec.parseResponse(r, r.length, 0xbeef, "other").isEmpty(), "answer for another name");
        check(LlmnrCodec.parseResponse(q, q.length, 0xbeef, "hdu").isEmpty(), "a query is not a response");
        byte[] bad = r.clone();
        bad[3] = 3;
        check(LlmnrCodec.parseResponse(bad, bad.length, 0xbeef, "hdu").isEmpty(), "RCODE != 0");
        bad = r.clone();
        bad[2] = (byte) 0x88;
        check(LlmnrCodec.parseResponse(bad, bad.length, 0xbeef, "hdu").isEmpty(), "OPCODE != 0");
        r = llmnrResponse(0xbeef, "hdu", rr(1, new byte[] {1, 2, 3}));
        check(LlmnrCodec.parseResponse(r, r.length, 0xbeef, "hdu").isEmpty(), "A record with rdlength 3");
        r = llmnrResponse(0xbeef, "hdu", rr(28, aaaa));
        check(LlmnrCodec.parseResponse(r, r.length, 0xbeef, "hdu").isEmpty(), "AAAA only");
        r = llmnrResponse(0xbeef, "hdu", rr(1, a1));
        for (int n = 0; n < r.length; n++) {
            check(LlmnrCodec.parseResponse(r, n, 0xbeef, "hdu").isEmpty(), "truncated to " + n + " bytes");
        }
        check(LlmnrCodec.parseResponse(null, 0, 1, "hdu").isEmpty(), "null datagram");
        // compression pointer loops and pointers past the end must terminate without an answer
        bad = r.clone();
        bad[bad.length - 16] = (byte) 0xc0;
        bad[bad.length - 15] = (byte) (bad.length - 16);
        check(LlmnrCodec.parseResponse(bad, bad.length, 0xbeef, "hdu").isEmpty(), "self-referencing pointer");
        bad = r.clone();
        bad[bad.length - 15] = (byte) 0xff;
        check(LlmnrCodec.parseResponse(bad, bad.length, 0xbeef, "hdu").isEmpty(), "pointer past the end");
        // random garbage never throws
        java.util.Random rnd = new java.util.Random(1234);
        boolean threw = false;
        for (int i = 0; i < 20000; i++) {
            byte[] g = new byte[rnd.nextInt(80)];
            rnd.nextBytes(g);
            if (g.length > 3) {
                g[0] = (byte) 0xbe;
                g[1] = (byte) 0xef;
                g[2] = (byte) 0x80;
                g[3] = 0;
            }
            try {
                LlmnrCodec.parseResponse(g, g.length, 0xbeef, "hdu");
                ProbeCodec.parseReply(g, g.length, new byte[8]);
            } catch (RuntimeException e) {
                threw = true;
            }
        }
        check(!threw, "garbage never throws");
    }

    // -------------------------------------------------------------------------------------
    private static void testMiniJson() {
        Map<String, Object> m = MiniJson.parseObject(
                " {\"a\":1,\"b\":\"x\\\"y\\u0041\",\"c\":true,\"d\":null,\"e\":[1,{\"f\":2.5}],\"g\":-7, \"h\":false} ");
        check(m != null, "json parses");
        if (m != null) {
            eq(m.get("a"), 1L, "json int");
            eq(m.get("b"), "x\"yA", "json string escapes");
            eq(m.get("c"), Boolean.TRUE, "json true");
            check(m.containsKey("d") && m.get("d") == null, "json null");
            check(m.get("e") instanceof List, "json array");
            eq(m.get("g"), -7L, "json negative");
            eq(m.get("h"), Boolean.FALSE, "json false");
        }
        for (String bad : new String[] {"", "[]", "1", "{", "{\"a\"}", "{\"a\":}", "{\"a\":1,}", "{\"a\":1} x", "{a:1}",
                "{\"a\":\"unterminated}", "{\"a\":tru}", "{\"a\":[[[[[[[[[[[1]]]]]]]]]]]}", null}) {
            check(MiniJson.parseObject(bad) == null, "bad json rejected: " + bad);
        }
    }

    // -------------------------------------------------------------------------------------
    private static byte[] reply(byte[] nonce, String json) {
        byte[] j = json.getBytes(StandardCharsets.UTF_8);
        byte[] r = new byte[16 + j.length];
        System.arraycopy(hex("4e544431 01 02"), 0, r, 0, 6);
        r[6] = (byte) j.length;
        r[7] = (byte) (j.length >>> 8);
        System.arraycopy(nonce, 0, r, 8, 8);
        System.arraycopy(j, 0, r, 16, j.length);
        return r;
    }

    private static void testProbe() {
        byte[] nonce = hex("0102030405060708");
        check(Arrays.equals(ProbeCodec.buildProbe(nonce), hex("4e544431 01 01 0000 0102030405060708")), "probe bytes");
        String json = "{\"v\":1,\"product\":\"nova_teleop_bridge\",\"bridge_version\":\"0.2.0\",\"model\":\"A3_TEST\","
                + "\"robot_id\":\"Z9Z9\",\"data_port\":39500,\"mode\":\"publish\",\"sender_locked\":true,\"future\":[1,2]}";
        byte[] r = reply(nonce, json);
        BridgeInfo b = ProbeCodec.parseReply(r, r.length, nonce);
        check(b != null, "reply parses");
        if (b != null) {
            eq(b.bridgeVersion, "0.2.0", "bridge version");
            eq(b.model, "A3_TEST", "model");
            eq(b.robotId, "Z9Z9", "robot id");
            eq(b.dataPort, 39500, "data port");
            check(b.publishing() && !b.dryRun(), "mode publish");
            check(b.senderLocked, "sender locked");
        }
        b = ProbeCodec.parseReply(r, r.length, hex("0102030405060709"));
        check(b == null, "foreign nonce rejected");
        check(ProbeCodec.parseReply(r, r.length - 1, nonce) == null, "length mismatch rejected");
        byte[] bad = r.clone();
        bad[0] = 'X';
        check(ProbeCodec.parseReply(bad, bad.length, nonce) == null, "wrong magic rejected");
        bad = r.clone();
        bad[4] = 2;
        check(ProbeCodec.parseReply(bad, bad.length, nonce) == null, "wrong version rejected");
        bad = r.clone();
        bad[5] = 1;
        check(ProbeCodec.parseReply(bad, bad.length, nonce) == null, "a probe is not a reply");
        byte[] probe = ProbeCodec.buildProbe(nonce);
        check(ProbeCodec.parseReply(probe, probe.length, nonce) == null, "our own probe (broadcast echo) rejected");
        r = reply(nonce, json.replace("nova_teleop_bridge", "something_else"));
        check(ProbeCodec.parseReply(r, r.length, nonce) == null, "other product rejected");
        r = reply(nonce, json.replace("\"v\":1", "\"v\":2"));
        check(ProbeCodec.parseReply(r, r.length, nonce) == null, "other JSON version rejected");
        r = reply(nonce, "not json");
        check(ProbeCodec.parseReply(r, r.length, nonce) == null, "non-JSON rejected");
        r = reply(nonce, json);
        r[r.length - 3] = (byte) 0xff;
        check(ProbeCodec.parseReply(r, r.length, nonce) == null, "invalid UTF-8 rejected");
        StringBuilder big = new StringBuilder("{\"v\":1,\"product\":\"nova_teleop_bridge\",\"pad\":\"");
        while (big.length() < 520) big.append('x');
        big.append("\"}");
        r = reply(nonce, big.toString());
        check(ProbeCodec.parseReply(r, r.length, nonce) == null, "reply of 512 bytes or more rejected");

        // tolerant where it is safe: missing / hostile fields degrade, they do not reach the UI raw
        r = reply(nonce, "{\"v\":1,\"product\":\"nova_teleop_bridge\",\"data_port\":25618,\"mode\":\"armed\","
                + "\"model\":\"A\\u0007B\\nC\",\"robot_id\":7}");
        b = ProbeCodec.parseReply(r, r.length, nonce);
        check(b != null, "minimal reply parses");
        if (b != null) {
            eq(b.dataPort, 0, "forbidden data port is not offered");
            eq(b.mode, "", "unknown mode");
            check(!b.publishing() && !b.dryRun() && !b.senderLocked, "unknown mode flags");
            eq(b.model, "A?B?C", "control characters replaced");
            eq(b.robotId, "", "non-string id ignored");
        }
        r = reply(nonce, "{\"v\":1,\"product\":\"nova_teleop_bridge\",\"data_port\":70000,\"mode\":\"dry-run\"}");
        b = ProbeCodec.parseReply(r, r.length, nonce);
        check(b != null && b.dataPort == 0 && b.dryRun(), "out-of-range data port ignored");
    }

    // -------------------------------------------------------------------------------------
    private static void testSettings(File out) throws IOException {
        TeleopSettings d = new TeleopSettings();
        eq(d.robotIp, "", "default: no address");
        eq(d.robotPort, 39500, "default port");
        eq(d.discoveryPort, 39501, "default discovery port");
        eq(d.firstInvalidKey(), null, "defaults are valid");
        check(!d.toText().contains("robot_ip"), "no robot_ip line without an address");

        TeleopSettings s = new TeleopSettings();
        s.robotIp = "192.168.1.20";
        s.robotPort = 39510;
        s.rateHz = 90;
        s.passthrough = "fb";
        s.keepRunningUnworn = false;
        s.discoveryPort = 39511;
        File f = new File(out, "settings_from_java.conf");     // also read by the C++ config test
        s.save(f);
        TeleopSettings t = TeleopSettings.load(f);
        eq(t.toText(), s.toText(), "settings round trip");
        eq(t.robotIp, "192.168.1.20", "round trip address");
        check(!t.keepRunningUnworn && t.rateHz == 90 && t.robotPort == 39510 && t.discoveryPort == 39511
                && t.passthrough.equals("fb"), "round trip values");
        check(!new File(f.getPath() + ".tmp").exists(), "no temporary file left");

        t = TeleopSettings.fromText("robot_ip = 999.1.1.1\nrobot_port = 25618\nrate_hz = 9000\npassthrough = off\n"
                + "discovery_port = 80\nkeep_running_unworn = maybe\nunknown = 1\ngarbage\n# robot_port = 1\n");
        eq(t.toText(), d.toText(), "invalid stored values fall back to defaults");
        t = TeleopSettings.fromText("robot_ip=10.0.0.7 # comment\r\nrate_hz = 72.0\r\n");
        check(t.robotIp.equals("10.0.0.7") && t.rateHz == 72, "comments, CRLF and float rate");
        eq(TeleopSettings.load(new File(out, "does_not_exist.conf")).toText(), d.toText(), "missing file gives defaults");

        s.robotPort = 51000;
        eq(s.firstInvalidKey(), "robot_port", "forbidden port detected");
        boolean threw = false;
        try {
            s.save(new File(out, "must_not_exist.conf"));
        } catch (IOException e) {
            threw = true;
        }
        check(threw && !new File(out, "must_not_exist.conf").exists(), "invalid settings are never stored");
    }

    // -------------------------------------------------------------------------------------
    private static int freePort(int from) throws IOException {
        for (int p = from; p < 39990; p++) {
            try {
                new DatagramSocket(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), p)).close();
                return p;
            } catch (SocketException e) {
                // in use
            }
        }
        throw new IOException("no free loopback port");
    }

    /** Stand-in for the robot's operating system: answers LLMNR queries for "hdu" (unicast on
     *  loopback instead of the multicast group) and ignores every other name. */
    private static final class FakeLlmnrResponder extends Thread {
        final DatagramSocket sock;
        volatile int answered;

        FakeLlmnrResponder(int port) throws IOException {
            sock = new DatagramSocket(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), port));
            sock.setSoTimeout(100);
            setDaemon(true);
        }

        @Override
        public void run() {
            byte[] buf = new byte[512];
            while (!sock.isClosed()) {
                DatagramPacket p = new DatagramPacket(buf, buf.length);
                try {
                    sock.receive(p);
                } catch (SocketTimeoutException e) {
                    continue;
                } catch (IOException e) {
                    return;
                }
                int id = ((buf[0] & 0xff) << 8) | (buf[1] & 0xff);
                if (!Arrays.equals(Arrays.copyOf(buf, p.getLength()), LlmnrCodec.buildQuery(id, "hdu"))) continue;
                // multi-homed robot: one record for the address asked on, one for another interface
                byte[] r = llmnrResponse(id, "hdu", rr(1, new byte[] {127, 0, 0, 1}), rr(1, new byte[] {10, 0, 0, 7}));
                try {
                    sock.send(new DatagramPacket(r, r.length, p.getSocketAddress()));
                    answered++;
                } catch (IOException e) {
                    return;
                }
            }
        }
    }

    private static String read(File f) throws IOException {
        return f.isFile() ? new String(java.nio.file.Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8) : "";
    }

    private static void testScanAgainstPythonBridge(File bridge, File out) throws Exception {
        int llmnrPort = freePort(39600);
        int dataPort = freePort(llmnrPort + 1);
        int discoveryPort = freePort(dataPort + 1);
        int deadPort = freePort(discoveryPort + 1);
        check(llmnrPort >= 39600 && dataPort >= 39600 && discoveryPort >= 39600, "private test ports");

        FakeLlmnrResponder llmnr = new FakeLlmnrResponder(llmnrPort);
        llmnr.start();
        ProcessBuilder pb = new ProcessBuilder("python3", new File(bridge, "robot/teleop_bridge.py").getPath(),
                "--dry-run", "--listen-ip", "127.0.0.1", "--port", String.valueOf(dataPort),
                "--discovery-port", String.valueOf(discoveryPort), "--stats-interval", "0");
        File log = new File(out, "bridge_discovery.log");
        log.delete();
        pb.redirectErrorStream(true);
        pb.redirectOutput(log);
        pb.environment().put("PYTHONDONTWRITEBYTECODE", "1");
        Process py = pb.start();
        try {
            boolean up = false;
            for (int i = 0; i < 100 && !up && py.isAlive(); i++) {
                up = read(log).contains("discovery: answering NTD1 probes on UDP " + discoveryPort);
                if (!up) Thread.sleep(100);
            }
            check(up, "python bridge started with discovery:\n" + read(log));
            if (!up) return;

            // 1. full scan: LLMNR (fake OS responder) + NTD1 probe (real Python responder)
            DiscoveryScanner.Config c = new DiscoveryScanner.Config();
            c.localAddress = "127.0.0.1";
            c.llmnrNames.add("hdu");
            c.llmnrNames.add("nobody-has-this-name");
            c.llmnrNames.add("not a valid name");
            c.llmnrAddress = "127.0.0.1";
            c.llmnrPort = llmnrPort;
            c.probeTargets.add("127.0.0.1");
            c.discoveryPort = discoveryPort;
            c.durationMs = 1200;
            c.resendMs = 400;
            long t0 = System.nanoTime();
            DiscoveryScanner.Result res = DiscoveryScanner.scan(c);
            long ms = (System.nanoTime() - t0) / 1000000L;
            check(ms >= 1150 && ms < 2500, "scan listens for the whole duration (" + ms + " ms)");
            eq(res.robots.size(), 1, "results are merged by address");
            eq(res.llmnrQueriesSent, 4, "two rounds of two name queries");
            eq(res.probesSent, 2, "two rounds of one probe");
            eq(res.warnings.size(), 1, "the invalid name is reported: " + res.warnings);
            check(llmnr.answered == 2, "fake LLMNR responder answered both rounds, ignored the other name");
            if (res.robots.size() == 1) {
                RobotEntry e = res.robots.get(0);
                eq(e.address, "127.0.0.1", "address is the answer's source");
                eq(e.llmnrName, "hdu", "found by name query");
                eq(e.llmnrRecords, Arrays.asList("127.0.0.1", "10.0.0.7"), "A records kept");
                check(e.bridge != null, "found by bridge probe");
                if (e.bridge != null) {
                    eq(e.bridge.dataPort, dataPort, "bridge reports its data port");
                    check(e.bridge.dryRun() && !e.bridge.publishing(), "bridge reports dry-run");
                    check(!e.bridge.senderLocked, "no sender locked");
                    check(e.bridge.robotId.length() <= 4, "short robot id only");
                    check(!e.bridge.bridgeVersion.isEmpty(), "bridge version reported");
                }
            }

            // 2. LLMNR only finds the host; the scanner then asks it directly (unicast follow-up)
            c.probeTargets.clear();
            res = DiscoveryScanner.scan(c);
            check(res.robots.size() == 1 && res.robots.get(0).bridge != null, "unicast follow-up probe after a name answer");
            eq(res.probesSent, 2, "one follow-up probe, repeated in the second round");

            // 3. bridge only (no name service)
            c.llmnrNames.clear();
            c.probeTargets.add("127.0.0.1");
            res = DiscoveryScanner.scan(c);
            check(res.robots.size() == 1 && res.robots.get(0).llmnrName == null && res.robots.get(0).bridge != null,
                    "bridge found without a name answer");

            // 4. nothing there
            c.discoveryPort = deadPort;
            res = DiscoveryScanner.scan(c);
            eq(res.robots.size(), 0, "nothing found on a dead port");

            // 5. connection check
            BridgeInfo info = DiscoveryScanner.check("127.0.0.1", discoveryPort, "127.0.0.1", 1500, null);
            check(info != null && info.dryRun() && info.dataPort == dataPort, "connection check: bridge is answering");
            t0 = System.nanoTime();
            info = DiscoveryScanner.check("127.0.0.1", deadPort, "127.0.0.1", 600, null);
            ms = (System.nanoTime() - t0) / 1000000L;
            check(info == null && ms >= 550 && ms < 1500, "connection check: no answer (" + ms + " ms)");
            // a probe to the NTB1 data port is not answered either
            check(DiscoveryScanner.check("127.0.0.1", dataPort, "127.0.0.1", 400, null) == null, "data port does not answer probes");
            for (int forbidden : new int[] {25618, 25619, 15000, 51000}) {
                boolean threw = false;
                try {
                    DiscoveryScanner.check("127.0.0.1", forbidden, "127.0.0.1", 100, null);
                } catch (IOException e) {
                    threw = true;
                }
                check(threw, "connection check refuses port " + forbidden);
                c.discoveryPort = forbidden;
                threw = false;
                try {
                    DiscoveryScanner.scan(c);
                } catch (IOException e) {
                    threw = true;
                }
                check(threw, "scan refuses port " + forbidden);
            }
        } finally {
            llmnr.sock.close();
            py.destroy();                       // SIGTERM: the bridge exits cleanly
            if (!py.waitFor(10, TimeUnit.SECONDS)) py.destroyForcibly();
            String tail = read(log);
            check(tail.contains("valid=0"), "probes never counted as teleop frames:\n" + tail);
            check(tail.contains("'replies':"), "bridge logged its discovery replies:\n" + tail);
            eq(py.exitValue(), 0, "python bridge exit code");
        }
    }
}
