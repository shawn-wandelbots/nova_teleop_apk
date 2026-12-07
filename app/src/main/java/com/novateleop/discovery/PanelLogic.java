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

    /** A grip pressed at least this far makes an arm follow (both grips, or one grip with No sensors). */
    public static final float GRIP_HELD = 0.5f;
    /** Panels come back this long after both grips were let go, so a short release does not flash them. */
    public static final long SHOW_AGAIN_MS = 600;

    /**
     * Hides the panels while an arm follows the operator: from the moment either grip is pressed
     * firmly until both grips have been released for {@link #SHOW_AGAIN_MS}. Panels can only be
     * operated with both grips released anyway, so nothing is lost while they are hidden.
     */
    public static final class AutoHide {
        private boolean moving;
        private long releasedSince = -1;

        /** Returns true while the panels should be hidden. */
        public boolean update(long now, float leftGrip, float rightGrip) {
            if (leftGrip >= GRIP_HELD || rightGrip >= GRIP_HELD) {
                moving = true;
                releasedSince = -1;
            } else if (moving && interactive(leftGrip, rightGrip)) {
                if (releasedSince < 0) releasedSince = now;
                if (now - releasedSince >= SHOW_AGAIN_MS) moving = false;
            } else {
                releasedSince = -1;               // half pressed: neither moving for sure nor released
            }
            return moving;
        }
    }

    /**
     * Which panels stay visible while an arm follows ("pinned"), chosen in the Panels list and
     * remembered between runs. Stored as a comma-separated list of panel names.
     */
    public static final class Pins {
        public static final String[] NAMES = {"status", "session", "help", "dev"};
        private final boolean[] on = new boolean[NAMES.length];

        public boolean pinned(String name) {
            int i = index(name);
            return i >= 0 && on[i];
        }

        public void toggle(String name) {
            int i = index(name);
            if (i >= 0) on[i] = !on[i];
        }

        public String toText() {
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < NAMES.length; i++) {
                if (!on[i]) continue;
                if (sb.length() > 0) sb.append(',');
                sb.append(NAMES[i]);
            }
            return sb.toString();
        }

        /** Unknown names are ignored. */
        public static Pins fromText(String text) {
            Pins p = new Pins();
            if (text == null) return p;
            for (String part : text.split(",")) {
                int i = index(part.trim());
                if (i >= 0) p.on[i] = true;
            }
            return p;
        }

        private static int index(String name) {
            for (int i = 0; i < NAMES.length; i++) {
                if (NAMES[i].equals(name)) return i;
            }
            return -1;
        }
    }
}
