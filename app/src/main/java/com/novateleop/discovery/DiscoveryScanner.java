package com.novateleop.discovery;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.MulticastSocket;
import java.net.NetworkInterface;
import java.net.SocketTimeoutException;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * Finds robots on the local network segment with two mechanisms and merges the results by
 * address: (1) LLMNR name queries (answered by the robot's operating system) and (2) NTD1
 * probes (answered by a running teleop bridge). Blocking: call it off the UI thread.
 * Uses java.net only, so it runs on a PC for the host test as well.
 *
 * It only asks and listens. Nothing found here ever makes the app send tracking data.
 */
public final class DiscoveryScanner {
    /** Lets the Android side pin a socket to the Wi-Fi network; null on a PC. */
    public interface SocketHook {
        void configure(DatagramSocket socket) throws IOException;
    }

    public static final class Config {
        /** Local IPv4 address to send from (the Wi-Fi interface); null = let the system choose. */
        public String localAddress;
        public List<String> llmnrNames = new ArrayList<String>();
        public String llmnrAddress = LlmnrCodec.MULTICAST_ADDRESS;
        public int llmnrPort = LlmnrCodec.PORT;
        /** Destinations of the NTD1 probe: broadcast addresses and/or single hosts. */
        public List<String> probeTargets = new ArrayList<String>();
        public int discoveryPort = ProbeCodec.DEFAULT_DISCOVERY_PORT;
        public int durationMs = 2000;
        public int resendMs = 700;
        public SocketHook hook;
    }

    public static final class Result {
        public final List<RobotEntry> robots = new ArrayList<RobotEntry>();
        /** Non-fatal problems (a destination that could not be reached, ...), for the log. */
        public final List<String> warnings = new ArrayList<String>();
        public int llmnrQueriesSent;
        public int probesSent;
    }

    private static final int POLL_MS = 30;
    private static final SecureRandom RANDOM = new SecureRandom();

    private DiscoveryScanner() {}

    public static Result scan(Config c) throws IOException {
        Result result = new Result();
        if (NetUtil.portForbidden(c.discoveryPort) || NetUtil.portForbidden(c.llmnrPort)) {
            throw new IOException("discovery must not use the robot's own teleop ports");
        }
        InetAddress local = c.localAddress != null ? InetAddress.getByName(c.localAddress) : null;
        byte[] nonce = new byte[ProbeCodec.NONCE_SIZE];
        RANDOM.nextBytes(nonce);
        byte[] probe = ProbeCodec.buildProbe(nonce);

        // One transaction id per name; the id tells which name an answer belongs to.
        Map<Integer, String> names = new LinkedHashMap<Integer, String>();
        for (String name : c.llmnrNames) {
            if (!LlmnrCodec.validName(name)) {
                result.warnings.add("skipped invalid host name: " + name);
                continue;
            }
            int id;
            do {
                id = RANDOM.nextInt(0x10000);
            } while (names.containsKey(id));
            names.put(id, name);
        }

        Map<String, RobotEntry> found = new TreeMap<String, RobotEntry>(new Comparator<String>() {
            @Override
            public int compare(String a, String b) {
                return Long.compare(NetUtil.toLong(NetUtil.parseIpv4(a)), NetUtil.toLong(NetUtil.parseIpv4(b)));
            }
        });
        Set<String> probeTargets = new HashSet<String>();
        for (String t : c.probeTargets) {
            if (NetUtil.isIpv4Literal(t)) probeTargets.add(t);
        }

        MulticastSocket llmnr = null;
        DatagramSocket probeSock = null;
        try {
            if (!names.isEmpty()) {
                try {
                    llmnr = new MulticastSocket(new InetSocketAddress(local, 0));
                    if (local != null) {
                        NetworkInterface nif = NetworkInterface.getByInetAddress(local);
                        if (nif != null) llmnr.setNetworkInterface(nif);
                    }
                    llmnr.setTimeToLive(1);                // link-local: never leaves the segment
                    llmnr.setSoTimeout(POLL_MS);
                    if (c.hook != null) c.hook.configure(llmnr);
                } catch (IOException e) {
                    result.warnings.add("name query socket: " + e);
                    if (llmnr != null) llmnr.close();
                    llmnr = null;
                }
            }
            try {
                probeSock = new DatagramSocket(new InetSocketAddress(local, 0));
                probeSock.setBroadcast(true);
                probeSock.setSoTimeout(POLL_MS);
                if (c.hook != null) c.hook.configure(probeSock);
            } catch (IOException e) {
                result.warnings.add("probe socket: " + e);
                if (probeSock != null) probeSock.close();
                probeSock = null;
            }
            if (llmnr == null && probeSock == null) throw new IOException("no usable network socket");

            InetAddress llmnrDest = InetAddress.getByName(c.llmnrAddress);
            byte[] buf = new byte[2048];
            long start = System.nanoTime();
            long nextSendMs = 0;
            int rounds = 0;
            while (true) {
                long nowMs = (System.nanoTime() - start) / 1000000L;
                if (nowMs >= c.durationMs) break;
                if (rounds < 2 && nowMs >= nextSendMs) {
                    rounds++;
                    nextSendMs = nowMs + c.resendMs;
                    if (llmnr != null) {
                        for (Map.Entry<Integer, String> e : names.entrySet()) {
                            byte[] q = LlmnrCodec.buildQuery(e.getKey(), e.getValue());
                            if (send(llmnr, q, llmnrDest, c.llmnrPort, result, rounds == 1)) result.llmnrQueriesSent++;
                        }
                    }
                    if (probeSock != null) {
                        for (String t : probeTargets) {
                            if (send(probeSock, probe, InetAddress.getByName(t), c.discoveryPort, result, rounds == 1)) {
                                result.probesSent++;
                            }
                        }
                    }
                }
                if (llmnr != null) {
                    DatagramPacket p = receive(llmnr, buf);
                    if (p != null && p.getPort() == c.llmnrPort) {
                        String name = names.get(((buf[0] & 0xff) << 8) | (buf[1] & 0xff));
                        if (p.getLength() >= 2 && name != null) {
                            List<String> records = LlmnrCodec.parseResponse(buf, p.getLength(),
                                    ((buf[0] & 0xff) << 8) | (buf[1] & 0xff), name);
                            if (!records.isEmpty()) {
                                // The answer's source address is by construction reachable from here;
                                // the A records are kept for display (multi-homed robots).
                                String src = p.getAddress().getHostAddress();
                                RobotEntry e = entry(found, src);
                                if (e != null) {
                                    e.llmnrName = name;
                                    e.llmnrRecords = records;
                                    // Ask that host directly as well: unicast often works where
                                    // broadcast is filtered.
                                    if (probeSock != null && probeTargets.add(src)
                                            && send(probeSock, probe, p.getAddress(), c.discoveryPort, result, true)) {
                                        result.probesSent++;
                                    }
                                }
                            }
                        }
                    }
                }
                if (probeSock != null) {
                    DatagramPacket p = receive(probeSock, buf);
                    if (p != null && p.getPort() == c.discoveryPort) {
                        BridgeInfo info = ProbeCodec.parseReply(buf, p.getLength(), nonce);
                        if (info != null) {
                            RobotEntry e = entry(found, p.getAddress().getHostAddress());
                            if (e != null) e.bridge = info;
                        }
                    }
                }
            }
        } finally {
            if (llmnr != null) llmnr.close();
            if (probeSock != null) probeSock.close();
        }
        result.robots.addAll(found.values());
        return result;
    }

    /**
     * Connection check: asks one address whether a teleop bridge is answering there.
     * Returns its description, or null if nothing valid came back within the timeout.
     */
    public static BridgeInfo check(String address, int discoveryPort, String localAddress, int timeoutMs,
                                   SocketHook hook) throws IOException {
        if (!NetUtil.isIpv4Literal(address)) throw new IOException("not an IPv4 address");
        if (!NetUtil.portAllowed(discoveryPort)) throw new IOException("discovery port not allowed");
        InetAddress dest = InetAddress.getByName(address);
        InetAddress local = localAddress != null ? InetAddress.getByName(localAddress) : null;
        byte[] nonce = new byte[ProbeCodec.NONCE_SIZE];
        RANDOM.nextBytes(nonce);
        byte[] probe = ProbeCodec.buildProbe(nonce);
        DatagramSocket sock = new DatagramSocket(new InetSocketAddress(local, 0));
        try {
            sock.setSoTimeout(POLL_MS);
            if (hook != null) hook.configure(sock);
            byte[] buf = new byte[2048];
            long start = System.nanoTime();
            long nextSendMs = 0;
            int sent = 0;
            IOException sendError = null;
            while (true) {
                long nowMs = (System.nanoTime() - start) / 1000000L;
                if (nowMs >= timeoutMs) break;
                if (sent < 3 && nowMs >= nextSendMs) {
                    sent++;
                    nextSendMs = nowMs + 400;
                    try {
                        sock.send(new DatagramPacket(probe, probe.length, dest, discoveryPort));
                    } catch (IOException e) {
                        sendError = e;
                    }
                }
                DatagramPacket p = receive(sock, buf);
                if (p != null && p.getPort() == discoveryPort && p.getAddress().equals(dest)) {
                    BridgeInfo info = ProbeCodec.parseReply(buf, p.getLength(), nonce);
                    if (info != null) return info;
                }
            }
            if (sendError != null) throw sendError;
            return null;
        } finally {
            sock.close();
        }
    }

    private static RobotEntry entry(Map<String, RobotEntry> found, String address) {
        if (!NetUtil.isIpv4Literal(address)) return null;
        RobotEntry e = found.get(address);
        if (e == null) {
            e = new RobotEntry(address);
            found.put(address, e);
        }
        return e;
    }

    private static boolean send(DatagramSocket s, byte[] data, InetAddress dest, int port, Result r, boolean report) {
        try {
            s.send(new DatagramPacket(data, data.length, dest, port));
            return true;
        } catch (IOException e) {
            if (report) r.warnings.add("send to " + dest.getHostAddress() + ":" + port + " failed: " + e.getMessage());
            return false;
        } catch (RuntimeException e) {
            if (report) r.warnings.add("send to " + dest.getHostAddress() + ":" + port + " failed: " + e);
            return false;
        }
    }

    /** One datagram, or null on timeout / a receive error (e.g. an ICMP "port unreachable"). */
    private static DatagramPacket receive(DatagramSocket s, byte[] buf) {
        DatagramPacket p = new DatagramPacket(buf, buf.length);
        try {
            s.receive(p);
            return p;
        } catch (SocketTimeoutException e) {
            return null;
        } catch (IOException e) {
            try {
                Thread.sleep(5);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
            return null;
        }
    }
}
