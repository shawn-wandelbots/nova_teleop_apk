package com.novateleop.app;

import android.util.Log;
import com.novateleop.discovery.DiscoveryScanner;
import com.novateleop.discovery.NetUtil;
import com.novateleop.discovery.WebSessionCodec;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.security.SecureRandom;

/**
 * Tells the robot that this headset is connected, about once a second, and says goodbye when
 * the operator closes the connection. The robot opens its control web page while connected;
 * the page is unlocked with {@link #word()}. One session at a time, for the whole app process.
 */
final class WebSession {
    private static final String TAG = "nova_teleop";
    private static final WebSession INSTANCE = new WebSession();
    private final SecureRandom random = new SecureRandom();
    private Thread thread;
    private volatile boolean running;
    private String word;
    private volatile String robotIp;
    private volatile boolean reopen;
    private final Object wake = new Object();
    private int session;
    private int commandCounter;
    private volatile DiscoveryScanner.SocketHook hook;
    /** Sent in the options message with every hello; can change during the session ({@link #setTilt}). */
    private volatile int tiltDeg;
    /** The robot's last state datagram (answer to a hello), and when it came (elapsedRealtime ms). */
    private volatile int robotState = -1;
    private volatile long robotStateAt;
    private volatile boolean kick;

    static WebSession get() {
        return INSTANCE;
    }

    synchronized String word() {
        return word;
    }

    /** Starts a new session with a new word (ending any earlier one). Returns the word. */
    synchronized String start(final String ip, final DiscoveryScanner.SocketHook hook, final int headMode,
                              final int tiltDeg, final boolean noSensors) {
        stop();
        if (!NetUtil.isIpv4Literal(ip)) return null;
        final String w = WebSessionCodec.randomWord(random);
        final int session = random.nextInt();
        word = w;
        robotIp = ip;
        this.session = session;
        this.hook = hook;
        commandCounter = random.nextInt(256);
        this.tiltDeg = tiltDeg;
        robotState = -1;
        running = true;
        thread = new Thread(new Runnable() {
            @Override
            public void run() {
                DatagramSocket socket = null;
                InetAddress addr = null;
                String addrFor = null;
                try {
                    byte[] hello = WebSessionCodec.pack(WebSessionCodec.HELLO, session, w, headMode);
                    while (running) {
                        try {
                            // The robot's address can change while the session lives (retarget): the same
                            // session id and word keep going to the new address.
                            String cur = robotIp;
                            if (cur != null && !cur.equals(addrFor)) {
                                addr = InetAddress.getByName(cur);
                                addrFor = cur;
                            }
                            if (reopen && socket != null) {
                                socket.close();
                                socket = null;
                            }
                            reopen = false;
                            if (socket == null) {
                                socket = new DatagramSocket();
                                DiscoveryScanner.SocketHook h = WebSession.this.hook;
                                if (h != null) h.configure(socket);
                            }
                            if (addr != null) {
                                // Sent with every hello. Older robot code does not know this kind and ignores it.
                                byte[] options = WebSessionCodec.options(session, w, WebSession.this.tiltDeg, noSensors);
                                socket.send(new DatagramPacket(hello, hello.length, addr, WebSessionCodec.DEFAULT_PORT));
                                socket.send(new DatagramPacket(options, options.length, addr, WebSessionCodec.DEFAULT_PORT));
                            }
                        } catch (java.io.IOException e) {
                            // After sleep or a Wi-Fi reconnect the old socket is dead for good:
                            // drop it and open a new one next round. No goodbye: the session goes on.
                            if (socket != null) socket.close();
                            socket = null;
                        }
                        // About a second until the next hello. Meanwhile the robot's answers are read
                        // (state datagrams, NTC1 kind 5) on the same socket the hello went out on.
                        long until = android.os.SystemClock.elapsedRealtime() + 1000;
                        byte[] in = new byte[64];
                        while (running && !reopen && !kick && android.os.SystemClock.elapsedRealtime() < until) {
                            DatagramSocket sock = socket;
                            if (sock == null) {
                                synchronized (wake) {
                                    try {
                                        wake.wait(200);
                                    } catch (InterruptedException e) {
                                        break;
                                    }
                                }
                                continue;
                            }
                            try {
                                sock.setSoTimeout(200);
                                DatagramPacket p = new DatagramPacket(in, in.length);
                                sock.receive(p);
                                int st = WebSessionCodec.parseState(p.getData(), p.getLength(), session, w);
                                if (st >= 0) {
                                    robotState = st;
                                    robotStateAt = android.os.SystemClock.elapsedRealtime();
                                }
                            } catch (java.net.SocketTimeoutException e) {
                                // nothing this time
                            } catch (java.io.IOException e) {
                                break;              // the send side notices a dead socket and reopens it
                            }
                        }
                        kick = false;
                    }
                    if (socket == null) {
                        socket = new DatagramSocket();
                        if (hook != null) hook.configure(socket);
                    }
                    if (addr == null) addr = InetAddress.getByName(ip);
                    byte[] bye = WebSessionCodec.pack(WebSessionCodec.BYE, session, w);
                    for (int i = 0; i < 3; i++) {
                        socket.send(new DatagramPacket(bye, bye.length, addr, WebSessionCodec.DEFAULT_PORT));
                    }
                    Log.i(TAG, "web session: goodbye sent");
                } catch (Exception e) {
                    Log.w(TAG, "web session: " + e);
                } finally {
                    if (socket != null) socket.close();
                }
            }
        }, "nova-web-session");
        thread.setDaemon(true);
        thread.start();
        Log.i(TAG, "web session: started");
        return w;
    }

    /** The same robot now answers at another address: carry on there with the same session id and word. */
    synchronized void retarget(String newIp, DiscoveryScanner.SocketHook newHook) {
        if (thread == null || !NetUtil.isIpv4Literal(newIp)) return;
        robotIp = newIp;
        if (newHook != null) hook = newHook;
        reopen = true;
        synchronized (wake) {
            wake.notifyAll();
        }
    }

    /** The network changed: close the socket and open a new one on the current Wi-Fi network. */
    synchronized void reopenSockets(DiscoveryScanner.SocketHook newHook) {
        if (thread == null) return;
        if (newHook != null) hook = newHook;
        reopen = true;
        synchronized (wake) {
            wake.notifyAll();
        }
    }

    /**
     * New head tilt for "set position", during the session: sent at once (same session id and word,
     * so the control page stays unlocked) and with every hello after that.
     */
    synchronized void setTilt(int deg) {
        if (thread == null) return;
        tiltDeg = deg;
        kick = true;
        synchronized (wake) {
            wake.notifyAll();
        }
    }

    /**
     * State bits of the robot's last answer (WebSessionCodec.STATE_*), or -1 when none came in
     * the last 3 seconds (older robot code never answers).
     */
    int robotState() {
        int st = robotState;
        return st >= 0 && android.os.SystemClock.elapsedRealtime() - robotStateAt < 3000 ? st : -1;
    }

    synchronized String robotIp() {
        return robotIp;
    }

    /**
     * Asks the robot to move back to its start position. Sent five times over about 0.4 s
     * because UDP may lose one; the robot acts once. Does nothing without a session.
     */
    synchronized boolean returnToStart() {
        if (thread == null || word == null || robotIp == null) return false;
        commandCounter = (commandCounter + 1) & 0xff;
        final byte[] cmd = WebSessionCodec.command(session, word, WebSessionCodec.CMD_RETURN_TO_START, commandCounter);
        final String ip = robotIp;
        final DiscoveryScanner.SocketHook h = hook;
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                DatagramSocket socket = null;
                try {
                    socket = new DatagramSocket();
                    if (h != null) h.configure(socket);
                    InetAddress addr = InetAddress.getByName(ip);
                    for (int i = 0; i < 5; i++) {
                        socket.send(new DatagramPacket(cmd, cmd.length, addr, WebSessionCodec.DEFAULT_PORT));
                        Thread.sleep(100);
                    }
                    Log.i(TAG, "web session: return-to-start sent");
                } catch (Exception e) {
                    Log.w(TAG, "web session: return-to-start not sent: " + e);
                } finally {
                    if (socket != null) socket.close();
                }
            }
        }, "nova-web-command");
        t.setDaemon(true);
        t.start();
        return true;
    }

    /** Says goodbye (the robot closes its web page). Waits briefly so the goodbye gets out. */
    synchronized void stop() {
        Thread t = thread;
        if (t == null) return;
        running = false;
        synchronized (wake) {
            wake.notifyAll();
        }
        t.interrupt();
        try {
            t.join(500);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        thread = null;
        word = null;
        robotIp = null;
    }
}
