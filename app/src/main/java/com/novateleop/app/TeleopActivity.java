package com.novateleop.app;

import android.app.NativeActivity;
import android.content.Context;
import android.content.Intent;
import android.net.wifi.WifiManager;
import android.os.Bundle;
import android.util.Log;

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
            "stale_ms", "pose_time", "body_require_tracked", "reference_space"};

    private Intent relaunch;
    private WifiManager.WifiLock wifiLock;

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
        super.onDestroy();      // returns after the native thread has shut down (sending stopped)
        if (isFinishing() && relaunch == null) {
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
