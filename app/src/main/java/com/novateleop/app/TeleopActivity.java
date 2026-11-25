package com.novateleop.app;

import android.app.NativeActivity;
import android.content.Intent;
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
