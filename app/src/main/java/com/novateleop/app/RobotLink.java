package com.novateleop.app;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.wifi.WifiManager;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Log;

import com.novateleop.discovery.BridgeInfo;
import com.novateleop.discovery.DiscoveryScanner;
import com.novateleop.discovery.KnownRobots;
import com.novateleop.discovery.LinkMonitor;
import com.novateleop.discovery.NetUtil;

import java.io.IOException;
import java.net.InetAddress;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;

/**
 * Keeps the link to the chosen robot alive while teleop runs. When the robot stops answering, a
 * send fails, or Android reports a network change, it reopens the sockets and searches again in
 * the background; when the SAME robot (model + robot id) answers from a new address it carries on
 * there, with the same session id and the same four-letter word, so the control page stays
 * unlocked. It never says goodbye: that is only for the operator leaving on purpose.
 * The decisions are made by {@link LinkMonitor} (host-tested); this class only does the work.
 */
final class RobotLink {
    private static final String TAG = "nova_teleop";
    private static final RobotLink INSTANCE = new RobotLink();

    static RobotLink get() {
        return INSTANCE;
    }

    private final Object lock = new Object();
    private HandlerThread thread;
    private Handler handler;
    private ExecutorService worker;
    private Context app;
    private LinkMonitor monitor;
    private ConnectivityManager cm;
    private ConnectivityManager.NetworkCallback callback;
    private String key = "";
    private String host = "";           // address or URL the operator chose
    private int dataPort;
    private int discoveryPort;
    private volatile boolean busy;
    private volatile String state = "connected";
    private volatile String address = "";
    private volatile boolean active;

    /** "connected", "searching for the robot" or "reconnected at 10.0.0.5". */
    String stateText() {
        return state;
    }

    String address() {
        return address;
    }

    boolean active() {
        return active;
    }

    void start(Context context, String key, String host, String address, int dataPort, int discoveryPort) {
        stop();
        synchronized (lock) {
            this.app = context.getApplicationContext();
            this.key = key == null ? "" : key;
            this.host = host;
            this.dataPort = dataPort;
            this.discoveryPort = discoveryPort;
            this.address = address;
            this.state = "connected";
            monitor = new LinkMonitor(this.key, address, System.currentTimeMillis());
            worker = Executors.newSingleThreadExecutor();
            thread = new HandlerThread("nova-link");
            thread.start();
            handler = new Handler(thread.getLooper());
            active = true;
            cm = (ConnectivityManager) app.getSystemService(Context.CONNECTIVITY_SERVICE);
            callback = new ConnectivityManager.NetworkCallback() {
                @Override
                public void onAvailable(Network network) {
                    changed("available");
                }

                @Override
                public void onLost(Network network) {
                    changed("lost");
                }

                @Override
                public void onLinkPropertiesChanged(Network network, android.net.LinkProperties lp) {
                    changed("link properties");
                }
            };
            try {
                cm.registerDefaultNetworkCallback(callback);
            } catch (RuntimeException e) {
                Log.w(TAG, "link: no network callback: " + e);
                callback = null;
            }
            handler.postDelayed(tick, 250);
        }
        Log.i(TAG, "link: watching the robot link (" + (identified() ? "identified" : "no identity") + ")");
    }

    private boolean identified() {
        return !key.isEmpty() && !key.startsWith("manual|");
    }

    void stop() {
        synchronized (lock) {
            active = false;
            if (cm != null && callback != null) {
                try {
                    cm.unregisterNetworkCallback(callback);
                } catch (RuntimeException e) {
                    // already gone
                }
            }
            callback = null;
            if (handler != null) handler.removeCallbacksAndMessages(null);
            if (thread != null) thread.quitSafely();
            if (worker != null) worker.shutdownNow();
            thread = null;
            handler = null;
            worker = null;
            monitor = null;
        }
    }

    /** A send failed (the socket is dead): reopen and search again. */
    void sendFailed() {
        synchronized (lock) {
            if (monitor != null) monitor.onSendFailure(System.currentTimeMillis());
        }
    }

    private void changed(String why) {
        synchronized (lock) {
            if (monitor == null) return;
            Log.i(TAG, "link: network change (" + why + "): reopening and searching");
            monitor.onNetworkChanged(System.currentTimeMillis());
        }
    }

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            LinkMonitor.Actions a;
            synchronized (lock) {
                if (monitor == null || handler == null) return;
                a = monitor.tick(System.currentTimeMillis());
                publish();
                handler.postDelayed(this, 250);
            }
            if (a.any()) perform(a);
        }
    };

    private void publish() {
        LinkMonitor.State s = monitor.state();
        address = monitor.address();
        state = s == LinkMonitor.State.SEARCHING ? "searching for the robot"
                : s == LinkMonitor.State.RECONNECTED ? "reconnected at " + monitor.address() : "connected";
    }

    private void perform(final LinkMonitor.Actions a) {
        final WifiNet net = WifiNet.find(app);
        if (a.reopenSockets) {
            WebSession.get().reopenSockets(net);
            TeleopActivity.nativeReopen();
        }
        if (a.retarget != null) {
            Log.i(TAG, "link: the same robot answers at " + a.retarget + ": carrying on there");
            WebSession.get().retarget(a.retarget, net);
            TeleopActivity.nativeSetRobot(a.retarget, dataPort);
        }
        if (!(a.searchNetwork || a.probeKnownAddress) || busy) return;
        final ExecutorService w = worker;
        if (w == null) return;
        busy = true;
        try {
            w.execute(new Runnable() {
                @Override
                public void run() {
                    try {
                        look(a, net);
                    } finally {
                        busy = false;
                    }
                }
            });
        } catch (RejectedExecutionException e) {
            busy = false;
        }
    }

    /** Asks the known address and/or the whole network, and tells the monitor who answered. */
    private void look(LinkMonitor.Actions a, WifiNet net) {
        final String local = net != null ? net.address : null;
        String known;
        synchronized (lock) {
            known = monitor != null ? monitor.address() : null;
        }
        if (known == null) return;
        // A robot given as a URL may have a new address behind the same name.
        if (!NetUtil.isIpv4Literal(host)) {
            try {
                String ip = InetAddress.getByName(host).getHostAddress();
                if (NetUtil.isIpv4Literal(ip)) reply(key, ip);
            } catch (IOException e) {
                // name not resolvable now
            }
        }
        if (a.probeKnownAddress) {
            try {
                BridgeInfo info = DiscoveryScanner.check(known, discoveryPort, local, 900, net);
                if (info != null) reply(KnownRobots.keyOf(info.model, info.robotId, known), known);
            } catch (IOException | RuntimeException e) {
                // no answer is what the monitor measures
            }
        }
        if (a.searchNetwork && net != null) {
            WifiManager.MulticastLock mlock = null;
            try {
                WifiManager wm = (WifiManager) app.getSystemService(Context.WIFI_SERVICE);
                if (wm != null) {
                    mlock = wm.createMulticastLock("nova_teleop_link");
                    mlock.setReferenceCounted(false);
                    mlock.acquire();
                }
            } catch (RuntimeException e) {
                mlock = null;
            }
            try {
                DiscoveryScanner.Config c = new DiscoveryScanner.Config();
                c.localAddress = net.address;
                c.hook = net;
                c.discoveryPort = discoveryPort;
                c.durationMs = 1500;
                c.resendMs = 600;
                String broadcast = NetUtil.broadcastAddress(net.address, net.prefixLength);
                if (broadcast != null) c.probeTargets.add(broadcast);
                c.probeTargets.add("255.255.255.255");
                DiscoveryScanner.Result r = DiscoveryScanner.scan(c);
                for (com.novateleop.discovery.RobotEntry e : r.robots) {
                    if (e.bridge != null) reply(KnownRobots.keyOf(e.bridge.model, e.bridge.robotId, e.address), e.address);
                }
            } catch (IOException | RuntimeException e) {
                Log.w(TAG, "link: search failed: " + e);
            } finally {
                if (mlock != null) {
                    try {
                        mlock.release();
                    } catch (RuntimeException e) {
                        // released
                    }
                }
            }
        }
    }

    private void reply(String replyKey, String replyAddress) {
        synchronized (lock) {
            if (monitor != null) monitor.onReply(replyKey, replyAddress, System.currentTimeMillis());
        }
    }
}
