package com.novateleop.app;

import android.app.NativeActivity;
import android.content.Context;
import android.content.Intent;
import android.net.wifi.WifiManager;
import android.os.Bundle;
import android.util.Log;
import com.novateleop.discovery.TeleopSettings;

/**
 * The immersive OpenXR activity. All work happens in libnova_teleop.so (main.cpp); this class
 * only exists because the native code reads its settings once, at start-up: when the setup
 * screen starts teleop again with different settings while an old instance is still alive,
 * that instance is finished and a fresh one is started instead of silently keeping the old
 * robot address.
 */
public class TeleopActivity extends NativeActivity {
    private static final String TAG = "nova_teleop";
    /** Intent extras understood by the native code (config.cpp keys). */
    static final String[] SETTING_KEYS = {"robot_ip", "robot_port", "rate_hz", "passthrough", "keep_running_unworn",
            "stale_ms", "pose_time", "body_require_tracked", "reference_space", "robot_label", "robot_dev",
            "no_sensors", "head_control", "head_tilt"};

    static {
        // The native code is started by NativeActivity itself; loading the same library here makes the
        // native methods below resolvable from Java.
        System.loadLibrary("nova_teleop");
    }

    /** Panel pixels (RGBA premultiplied, top row first) and place; a null buffer only moves or hides it. */
    static native void nativeSetPanel(int id, int w, int h, java.nio.ByteBuffer pixels, float x, float y, float z,
                                      float width, boolean visible, boolean pointer);

    /** The same robot now answers at another address: send there (same session). */
    static native boolean nativeSetRobot(String ip, int port);

    /** Open the data socket again (network change). */
    static native void nativeReopen();

    private Intent relaunch;
    private WifiManager.WifiLock wifiLock;
    private PanelRenderer panels;
    private final android.os.Handler ui = new android.os.Handler(android.os.Looper.getMainLooper());
    private long lastSendErrors;
    private boolean leaving;

    /**
     * Hold a low-latency Wi-Fi lock for as long as the immersive activity exists. Without it the
     * system runs a connectivity scan roughly every minute; each scan takes the radio off the
     * channel for 300-400 ms at a time over about 9 s, which trips the 100 ms watchdog of the
     * robot bridge. The lock also switches Wi-Fi power save off. It only takes effect while the
     * activity is in the foreground with the screen on.
     */
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        try {
            WifiManager wm = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "nova_teleop:stream");
            wifiLock.setReferenceCounted(false);
            wifiLock.acquire();
            Log.i(TAG, "wifi: low-latency lock acquired");
        } catch (RuntimeException e) {
            Log.w(TAG, "wifi: could not acquire the low-latency lock: " + e);
        }
        PanelRenderer.Info info = new PanelRenderer.Info();
        Intent in = getIntent();
        info.robotLabel = in != null && in.getStringExtra("robot_label") != null ? in.getStringExtra("robot_label") : "Robot";
        info.dev = in != null && in.getBooleanExtra("robot_dev", false);
        info.noSensors = in != null && in.getBooleanExtra("no_sensors", true);
        info.headLocked = in != null && "locked".equals(in.getStringExtra("head_control"));
        info.tiltDeg = in != null ? in.getIntExtra("head_tilt", 0) : 0;
        panels = new PanelRenderer(this, info);
        panels.setTiltListener(new PanelRenderer.TiltListener() {
            @Override
            public void onTilt(int deg) {
                // To the robot at once (same session, the page stays unlocked), and kept for next time.
                WebSession.get().setTilt(deg);
                java.io.File f = new java.io.File(getFilesDir(), TeleopSettings.FILE_NAME);
                TeleopSettings s = TeleopSettings.load(f);
                s.headTiltDeg = deg;
                try {
                    s.save(f);
                } catch (java.io.IOException e) {
                    Log.w(TAG, "head tilt: could not store it: " + e);
                }
                Log.i(TAG, "head tilt from the panel: " + deg + " deg");
            }
        });
        panels.setActions(new Runnable() {
            @Override
            public void run() {
                leave();
            }
        }, new Runnable() {
            @Override
            public void run() {
                boolean sent = WebSession.get().returnToStart();
                Log.i(TAG, "arms home from the panel: " + (sent ? "sent" : "no robot session"));
            }
        });
        panels.start();
        ui.post(linkTick);
    }

    /** Link state for the status panel, once a second. */
    private final Runnable linkTick = new Runnable() {
        @Override
        public void run() {
            if (panels == null) return;
            panels.setLink(RobotLink.get().stateText(), WebSession.get().word());
            panels.setRobotState(WebSession.get().robotState());
            ui.postDelayed(this, 500);
        }
    };

    /** Called by the native code about ten times a second. */
    @SuppressWarnings("unused")
    public void onStats(float[] values) {
        PanelRenderer p = panels;
        if (p == null) return;
        p.onStats(values);
        long errs = p.sendErrors();
        if (errs > lastSendErrors) RobotLink.get().sendFailed();    // sending failed: reopen and search again
        lastSendErrors = errs;
    }

    /** Called by the native code when the controller ray moves over a panel or the trigger changes. */
    @SuppressWarnings("unused")
    public void onPointer(int panel, float u, float v, boolean trigger, boolean interactive) {
        PanelRenderer p = panels;
        if (p != null) p.onPointer(panel, u, v, trigger, interactive);
    }

    /** The operator chose "Leave": show "Leaving...", say goodbye, go back to the setup screen. */
    void leave() {
        if (leaving) return;
        leaving = true;
        ui.postDelayed(new Runnable() {
            @Override
            public void run() {
                Thread t = new Thread(new Runnable() {
                    @Override
                    public void run() {
                        RobotLink.get().stop();
                        WebSession.get().stop();      // the goodbye: the robot leaves teleoperation mode
                    }
                }, "nova-leave");
                t.start();
                try {
                    t.join(900);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                Intent back = new Intent(TeleopActivity.this, SetupActivity.class);
                back.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
                startActivity(back);
                finish();
            }
        }, 1200);
    }

    /**
     * Called by the native code when the operator holds the left controller's menu button:
     * asks the robot to move back to its start position.
     */
    @SuppressWarnings("unused")
    public void onReturnToStart() {
        boolean sent = WebSession.get().returnToStart();
        Log.i(TAG, "return to start requested by the operator: " + (sent ? "sent" : "no robot session"));
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        if (intent == null || !hasSettings(intent) || sameSettings(getIntent(), intent)) return;
        Log.i(TAG, "started again with different settings: restarting the immersive activity");
        relaunch = new Intent(intent);
        finish();
    }

    @Override
    protected void onDestroy() {
        ui.removeCallbacksAndMessages(null);
        if (panels != null) panels.stop();
        panels = null;
        super.onDestroy();      // returns after the native thread has shut down (sending stopped)
        if (isFinishing() && relaunch == null) {
            RobotLink.get().stop();
            // The operator closed the connection: say goodbye so the robot closes its web page.
            // Off the main thread (network), and stop() waits only half a second.
            Thread t = new Thread(new Runnable() {
                @Override
                public void run() {
                    WebSession.get().stop();
                }
            }, "nova-web-session-stop");
            t.start();
            try {
                t.join(700);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        if (wifiLock != null) {
            try {
                if (wifiLock.isHeld()) wifiLock.release();
            } catch (RuntimeException e) {
                Log.w(TAG, "wifi: could not release the low-latency lock: " + e);
            }
            wifiLock = null;
        }
        if (relaunch != null && isFinishing()) {
            Intent i = relaunch;
            relaunch = null;
            i.setClass(getApplicationContext(), TeleopActivity.class);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            try {
                getApplicationContext().startActivity(i);
            } catch (RuntimeException e) {
                Log.w(TAG, "could not restart the immersive activity: " + e);
            }
        }
    }

    private static boolean hasSettings(Intent intent) {
        Bundle b = intent.getExtras();
        if (b == null) return false;
        for (String k : SETTING_KEYS) {
            if (b.containsKey(k)) return true;
        }
        return false;
    }

    private static boolean sameSettings(Intent a, Intent b) {
        Bundle ea = a != null ? a.getExtras() : null;
        Bundle eb = b.getExtras();
        for (String k : SETTING_KEYS) {
            Object va = ea != null ? ea.get(k) : null;
            Object vb = eb != null ? eb.get(k) : null;
            if (!String.valueOf(va).equals(String.valueOf(vb))) return false;
        }
        return true;
    }
}
