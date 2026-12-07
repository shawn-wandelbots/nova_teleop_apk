package com.novateleop.discovery;

/**
 * Logic of the in-headset panels that does not depend on drawing: hold-to-leave, the two-step
 * "arms home", and the session line. Pointing at a panel only counts while both grips are
 * released, so the ray and trigger can never move the robot or close a hand. Pure Java.
 */
public final class PanelLogic {
    public static final long HOLD_MS = 2000;
    public static final long CONFIRM_WINDOW_MS = 6000;
    public static final float GRIP_RELEASED = 0.15f;

    private PanelLogic() {}

    /** True when neither grip is held: the session is not running, so the panels may be operated. */
    public static boolean interactive(float leftGrip, float rightGrip) {
        return leftGrip < GRIP_RELEASED && rightGrip < GRIP_RELEASED;
    }

    /** Hold the trigger on "Leave" for two seconds. Letting go, looking away or a grip cancels. */
    public static final class HoldToLeave {
        private long since = -1;
        private boolean fired;

        /** Returns the progress 0..1; {@link #fired()} turns true once, when it reaches 1. */
        public float update(long now, boolean onLeave, boolean trigger, boolean interactive) {
            if (!(onLeave && trigger && interactive)) {
                since = -1;
                if (!trigger) fired = false;
                return 0f;
            }
            if (fired) return 1f;
            if (since < 0) since = now;
            float p = Math.min(1f, (now - since) / (float) HOLD_MS);
            if (p >= 1f) fired = true;
            return p;
        }

        public boolean fired() {
            return fired;
        }
    }

    /** Two steps: the first press asks "Send arms home?", the second press on "Home" sends. */
    public static final class HomeConfirm {
        private long askedAt = -1;

        public boolean asking(long now) {
            return askedAt >= 0 && now - askedAt <= CONFIRM_WINDOW_MS;
        }

        public void pressHomeButton(long now) {
            askedAt = now;
        }

        /** True if the robot should be sent home now. */
        public boolean pressConfirm(long now) {
            boolean go = asking(now);
            askedAt = -1;
            return go;
        }

        public void cancel() {
            askedAt = -1;
        }
    }

    /**
     * What the app can know about the session from its own controller buttons alone: the
     * calibration chord (X + Y + A + B together, then released, with grips released) and the grips.
     * The robot does not report back, so this can be out of date (for example after the robot reset
     * the calibration by itself).
     */
    public static final class SessionTracker {
        public static final int CHORD = 1 | 2 | 4 | 8;      // left X, left Y, right A, right B (bits of the stats)
        private boolean armed;
        private boolean calibrationSeen;
        private boolean running;
        private boolean homeSent;

        public void update(int buttons, boolean interactive) {
            running = !interactive;
            if (interactive && (buttons & CHORD) == CHORD) armed = true;
            if (armed && (buttons & CHORD) == 0 && interactive) {
                calibrationSeen = true;
                armed = false;
            }
            if (running) homeSent = false;
        }

        public void homeWasSent() {
            homeSent = true;
        }

        public boolean running() {
            return running;
        }

        public String line() {
            if (running) return calibrationSeen ? "Session running (both grips held)" : "Grips held, but no calibration seen";
            if (homeSent) return "Paused, arms sent home";
            return calibrationSeen ? "Paused, calibration was pressed" : "Not calibrated yet";
        }
    }

    public static final String SESSION_NOTE =
            "The robot does not report back, so calibration and the robot's own state are not known here.";
}
