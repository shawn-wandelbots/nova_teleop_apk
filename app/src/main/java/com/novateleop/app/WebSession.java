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
    private String robotIp;
    private int session;
    private int commandCounter;
    private DiscoveryScanner.SocketHook hook;

    static WebSession get() {
        return INSTANCE;
    }

    synchronized String word() {
        return word;
    }

    /** Starts a new session with a new word (ending any earlier one). Returns the word. */
    synchronized String start(final String ip, final DiscoveryScanner.SocketHook hook, final int headMode) {
        stop();
        if (!NetUtil.isIpv4Literal(ip)) return null;
        final String w = WebSessionCodec.randomWord(random);
        final int session = random.nextInt();
        word = w;
        robotIp = ip;
        this.session = session;
        this.hook = hook;
        commandCounter = random.nextInt(256);
        running = true;
        thread = new Thread(new Runnable() {
            @Override
            public void run() {
                DatagramSocket socket = null;
                try {
                    InetAddress addr = InetAddress.getByName(ip);
                    byte[] hello = WebSessionCodec.pack(WebSessionCodec.HELLO, session, w, headMode);
                    while (running) {
                        try {
                            if (socket == null) {
                                socket = new DatagramSocket();
                                if (hook != null) hook.configure(socket);
                            }
                            socket.send(new DatagramPacket(hello, hello.length, addr, WebSessionCodec.DEFAULT_PORT));
                        } catch (java.io.IOException e) {
                            // After sleep or a Wi-Fi reconnect the old socket is dead for good:
                            // drop it and open a new one next second.
                            if (socket != null) socket.close();
                            socket = null;
                        }
                        try {
                            Thread.sleep(1000);
                        } catch (InterruptedException e) {
                            break;
                        }
                    }
                    if (socket == null) {
                        socket = new DatagramSocket();
                        if (hook != null) hook.configure(socket);
                    }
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
