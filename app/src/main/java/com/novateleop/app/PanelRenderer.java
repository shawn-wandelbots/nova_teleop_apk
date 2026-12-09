package com.novateleop.app;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;

import com.novateleop.discovery.PanelLogic;

import java.nio.ByteBuffer;
import java.util.Locale;

/**
 * Draws the in-headset panels (Zero Gravity dark style) into bitmaps and hands them to the native
 * code, which shows them as quad layers over passthrough. Also decides what the controller ray means:
 * the ray and trigger operate the panels only while both grips are released ({@link PanelLogic}).
 *
 * Panels sit low or at the sides, never in the middle of the view:
 *   0 status (low left)   1 session (above it)   2 tools: Home arms / Help / Leave (low right, pointer)
 *   3 help (right)        4 ask / leaving bar (above the tools, pointer)   5 DEV readout (left, dev mode only)
 */
final class PanelRenderer {
    static final int STATUS = 0, SESSION = 1, TOOLS = 2, HELP = 3, ASK = 4, DEV = 5, PICK = 6, HEAD = 7;
    private static final float Z = -1.2f;

    /** What the panel needs to know, set by TeleopActivity. */
    static final class Info {
        String robotLabel = "";
        boolean dev;
        /** "No sensors" (arms only): no body data is expected, and each grip moves its own arm (after X). */
        boolean noSensors;
        /** Robot head in "set position": the Head panel (tilt Up / Down) is shown. */
        boolean headLocked;
        /** Current tilt, degrees (positive looks down). Changed by the Head panel, under the renderer's lock. */
        int tiltDeg;
    }

    /** Called (on the panel thread) with the new tilt after an Up / Down press. */
    interface TiltListener {
        void onTilt(int deg);
    }

    private static final class Spec {
        final int id, w, h;
        final float x, y, width;
        final boolean pointer;
        Bitmap bmp;
        Canvas canvas;
        ByteBuffer buf;

        Spec(int id, int w, int h, float x, float y, float width, boolean pointer) {
            this.id = id;
            this.w = w;
            this.h = h;
            this.x = x;
            this.y = y;
            this.width = width;
            this.pointer = pointer;
        }
    }

    private final Context ctx;
    private final Info info;
    private final HandlerThread thread = new HandlerThread("nova-panels");
    private Handler handler;
    private final Spec[] specs = {
            new Spec(STATUS, 600, 170, -0.40f, -0.50f, 0.45f, false),
            new Spec(SESSION, 600, 170, -0.40f, -0.31f, 0.45f, false),
            new Spec(TOOLS, 700, 120, 0.42f, -0.50f, 0.52f, true),
            new Spec(HELP, 760, 636, 0.54f, 0.02f, 0.54f, false),
            new Spec(ASK, 600, 190, 0.40f, -0.33f, 0.45f, true),
            new Spec(DEV, 600, 380, -0.56f, 0.12f, 0.45f, false),
            new Spec(PICK, 600, 420, 0.42f, -0.18f, 0.45f, true),
            new Spec(HEAD, 520, 110, 0.42f, -0.66f, 0.40f, true),
    };
    private static final long MENU_HOLD_MS = 1000;
    private long menuSince = -1;
    private boolean menuFired;
    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint text = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final int cSurface, cText, cMuted, cPrimary, cPrimaryLight, cDivider, cSuccess, cWarning, cError, cTertiary, cTonal;
    private Typeface face;

    // state, read and written under 'this'
    private volatile boolean running;
    private float fps;
    private int body;                  // 0 no body data (placeholder), 1 real, 2 frozen
    private boolean sending;
    private float lTrig, rTrig, lGrip, rGrip, lx, ly, rx, ry;
    private int buttons;
    private long sentTotal, sendErrors, linkReopens;
    private int fatalCode;
    private int ptrPanel = -1;
    private float ptrU, ptrV;
    private boolean ptrTrigger, ptrInteractive = true, lastTrigger;
    private String link = "connected";
    private String word = "";
    private int robotState = -1;       // the robot's last state datagram, -1: none (older robot code)
    private long helpUntil;
    private boolean helpOn;
    private long leavingSince = -1;
    private long noteUntil;
    private String note = "";
    private final PanelLogic.HoldToLeave hold = new PanelLogic.HoldToLeave();
    private final PanelLogic.HomeConfirm home = new PanelLogic.HomeConfirm();
    private final PanelLogic.SessionTracker session = new PanelLogic.SessionTracker();
    private float holdProgress;
    private boolean dirty = true;
    private final PanelLogic.AutoHide autoHide = new PanelLogic.AutoHide();
    private boolean moving;            // an arm follows: only pinned panels are shown
    private boolean pickOn;            // the Panels list is open
    private PanelLogic.Pins pins = new PanelLogic.Pins();
    private static final String PREFS = "panels", PREF_PINS = "pinned";
    private Runnable onLeave;
    private Runnable onHome;
    private TiltListener onTilt;

    PanelRenderer(Context ctx, Info info) {
        this.ctx = ctx;
        this.info = info;
        cSurface = ctx.getColor(R.color.nova_surface);
        cText = ctx.getColor(R.color.nova_text);
        cMuted = ctx.getColor(R.color.nova_text_muted);
        cPrimary = ctx.getColor(R.color.nova_primary);
        cPrimaryLight = ctx.getColor(R.color.nova_primary_light);
        cDivider = ctx.getColor(R.color.nova_input_border);
        cSuccess = ctx.getColor(R.color.nova_success);
        cWarning = ctx.getColor(R.color.nova_warning);
        cError = ctx.getColor(R.color.nova_error);
        cTertiary = ctx.getColor(R.color.nova_tertiary);
        cTonal = ctx.getColor(R.color.nova_secondary_tonal);
        try {
            face = ctx.getResources().getFont(R.font.inter_variable);
        } catch (RuntimeException e) {
            face = Typeface.DEFAULT;
        }
        text.setTypeface(face);
    }

    void setActions(Runnable onLeave, Runnable onHome) {
        this.onLeave = onLeave;
        this.onHome = onHome;
    }

    void setTiltListener(TiltListener l) {
        onTilt = l;
    }

    void start() {
        thread.start();
        handler = new Handler(thread.getLooper());
        running = true;
        helpOn = true;
        helpUntil = SystemClock.elapsedRealtime() + 15000;     // shown at entry, then hidden
        synchronized (this) {
            pins = PanelLogic.Pins.fromText(ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(PREF_PINS, ""));
        }
        handler.post(frame);
    }

    void stop() {
        running = false;
        if (handler != null) handler.removeCallbacksAndMessages(null);
        thread.quitSafely();
    }

    // ---- input from native ---------------------------------------------------------------------

    synchronized void onPointer(int panel, float u, float v, boolean trigger, boolean interactive) {
        ptrPanel = panel;
        ptrU = u;
        ptrV = v;
        ptrTrigger = trigger;
        ptrInteractive = interactive;
        dirty = true;
    }

    synchronized void onStats(float[] a) {
        if (a == null || a.length < 16) return;
        fps = a[0];
        sending = a[1] > 0.5f;
        body = (int) a[2];
        lTrig = a[3];
        rTrig = a[4];
        lGrip = a[5];
        rGrip = a[6];
        buttons = (int) a[7];
        lx = a[8];
        ly = a[9];
        rx = a[10];
        ry = a[11];
        sentTotal = (long) a[12];
        sendErrors = (long) a[13];
        fatalCode = (int) a[14];
        linkReopens = (long) a[15];
        session.update(buttons, PanelLogic.interactive(lGrip, rGrip));
        long nowMs = SystemClock.elapsedRealtime();
        boolean m = autoHide.update(nowMs, lGrip, rGrip);
        if (m && !moving) pickOn = false;           // the list closes when an arm starts to follow
        moving = m;
        boolean menuDown = (buttons & 64) != 0;
        if (menuDown && menuSince < 0) {
            menuSince = nowMs;
            menuFired = false;
        } else if (!menuDown) {
            menuSince = -1;
            menuFired = false;
        }
        if (menuSince >= 0 && !menuFired && nowMs - menuSince >= MENU_HOLD_MS) {
            menuFired = true;                      // the headset code sends the command at the same moment
            session.homeWasSent();
            showNote("Arms sent home", 2500);
        }
        dirty = true;
    }

    /** 0..1 while the left menu button is held towards the 1 s "arms home" shortcut, else 0. */
    private float menuProgress() {
        if (menuSince < 0 || menuFired) return 0f;
        return Math.min(1f, (SystemClock.elapsedRealtime() - menuSince) / (float) MENU_HOLD_MS);
    }

    synchronized void setLink(String state, String word) {
        String w = word == null ? "" : word;
        if (!state.equals(link) || !w.equals(this.word)) dirty = true;
        link = state;
        this.word = w;
    }

    synchronized void setRobotState(int st) {
        if (st != robotState) dirty = true;
        robotState = st;
    }

    synchronized long sendErrors() {
        return sendErrors;
    }

    synchronized void showNote(String n, long ms) {
        note = n;
        noteUntil = SystemClock.elapsedRealtime() + ms;
        dirty = true;
    }

    synchronized boolean leaving() {
        return leavingSince >= 0;
    }

    // ---- per tick --------------------------------------------------------------------------------

    private final Runnable frame = new Runnable() {
        @Override
        public void run() {
            if (!running) return;
            boolean leave = false, goHome = false;
            int newTilt = Integer.MIN_VALUE;
            synchronized (PanelRenderer.this) {
                long now = SystemClock.elapsedRealtime();
                boolean interactive = PanelLogic.interactive(lGrip, rGrip);
                boolean tools = ptrPanel == TOOLS && ptrInteractive;
                int hov = tools ? toolButtonAt(ptrU, ptrV) : -1;
                boolean trigEdge = ptrTrigger && !lastTrigger;
                lastTrigger = ptrTrigger;
                // hold to leave
                if (leavingSince < 0) {
                    float before = holdProgress;
                    holdProgress = hold.update(now, hov == 3, ptrTrigger, interactive);
                    if (hold.fired()) {
                        leavingSince = now;
                        leave = true;
                    }
                    if (before != holdProgress) dirty = true;
                }
                if (leavingSince < 0 && trigEdge && ptrInteractive) {
                    if (hov == 0) {
                        home.pressHomeButton(now);
                    } else if (hov == 1) {
                        helpOn = !helpOn;
                        helpUntil = helpOn ? now + 20000 : 0;
                        if (helpOn) pickOn = false;
                    } else if (hov == 2) {
                        pickOn = !pickOn;
                        if (pickOn) helpOn = false;           // they share the space on the right
                    } else if (ptrPanel == HEAD && ptrInteractive && info.headLocked) {
                        int b = headButtonAt(ptrU, ptrV);
                        if (b >= 0) {
                            int t = PanelLogic.nextTilt(info.tiltDeg, b == 0 ? -1 : 1);
                            if (t != info.tiltDeg) {
                                info.tiltDeg = t;
                                newTilt = t;
                            }
                        }
                    } else if (ptrPanel == PICK && ptrInteractive) {
                        int r = pickRowAt(ptrU, ptrV);
                        if (r >= 0 && r < pickNames().length) {
                            pins.toggle(pickNames()[r]);
                            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                                    .putString(PREF_PINS, pins.toText()).apply();
                        } else if (r == PICK_DONE) {
                            pickOn = false;
                        }
                    } else if (ptrPanel == ASK) {
                        int b = askButtonAt(ptrU, ptrV);
                        if (b == 0 && home.pressConfirm(now)) {
                            goHome = true;
                            session.homeWasSent();
                            note = "Arms sent home";
                            noteUntil = now + 4000;
                        } else if (b == 1) {
                            home.cancel();
                        }
                    }
                    dirty = true;
                }
                if (helpOn && helpUntil > 0 && now > helpUntil) {
                    helpOn = false;
                    dirty = true;
                }
                if (note.length() > 0 && now > noteUntil) {
                    note = "";
                    dirty = true;
                }
                if (home.asking(now) || leavingSince >= 0) dirty = true;
            }
            if (goHome && onHome != null) onHome.run();
            if (newTilt != Integer.MIN_VALUE && onTilt != null) onTilt.onTilt(newTilt);
            if (leave && onLeave != null) onLeave.run();
            boolean d;
            synchronized (PanelRenderer.this) {
                d = dirty;
                dirty = false;
            }
            if (d) drawAll();
            handler.postDelayed(this, 100);
        }
    };

    // button rectangles, in panel pixels (TOOLS 600x120, ASK 600x190)
    private static final RectF[] TOOL_BTN = {new RectF(16, 20, 196, 100), new RectF(206, 20, 316, 100),
            new RectF(326, 20, 476, 100), new RectF(486, 20, 684, 100)};
    // Panels list (PICK 600x420): one row per panel that can be pinned, then "Done"
    private static final int PICK_DONE = 99, PICK_ROW_TOP = 96, PICK_ROW_H = 62;

    private String[] pickNames() {
        return info.dev ? new String[] {"status", "session", "help", "dev"} : new String[] {"status", "session", "help"};
    }

    private int pickRowAt(float u, float v) {
        float y = v * 420, x = u * 600;
        if (x < 16 || x > 584) return -1;
        if (y >= 340 && y <= 404 && x >= 384) return PICK_DONE;
        if (y < PICK_ROW_TOP) return -1;
        int r = (int) ((y - PICK_ROW_TOP) / PICK_ROW_H);
        return r < pickNames().length ? r : -1;
    }
    private static final RectF[] ASK_BTN = {new RectF(16, 100, 296, 176), new RectF(304, 100, 584, 176)};

    private static int toolButtonAt(float u, float v) {
        for (int i = 0; i < TOOL_BTN.length; i++) {
            if (TOOL_BTN[i].contains(u * 700, v * 120)) return i;
        }
        return -1;
    }

    // Head panel (HEAD 520x110): Up, the value, Down
    private static final RectF[] HEAD_BTN = {new RectF(16, 16, 156, 94), new RectF(364, 16, 504, 94)};

    private static int headButtonAt(float u, float v) {
        for (int i = 0; i < HEAD_BTN.length; i++) {
            if (HEAD_BTN[i].contains(u * 520, v * 110)) return i;
        }
        return -1;
    }

    private static int askButtonAt(float u, float v) {
        for (int i = 0; i < ASK_BTN.length; i++) {
            if (ASK_BTN[i].contains(u * 600, v * 190)) return i;
        }
        return -1;
    }

    // ---- drawing ---------------------------------------------------------------------------------

    private void drawAll() {
        long now = SystemClock.elapsedRealtime();
        boolean asking, leaving, moving, menuHeld, helpVisible, pickVisible;
        PanelLogic.Pins pins;
        String note;
        synchronized (this) {
            asking = home.asking(now);
            leaving = leavingSince >= 0;
            moving = this.moving;
            menuHeld = menuSince >= 0;
            helpVisible = helpOn;
            pickVisible = pickOn;
            pins = this.pins;
            note = this.note;
        }
        for (Spec s : specs) {
            boolean visible = true;
            if (s.id == HELP) visible = helpVisible;
            if (s.id == DEV) visible = info.dev;
            if (s.id == ASK) visible = asking || leaving || note.length() > 0;
            if (s.id == PICK) visible = pickVisible && !leaving;
            if (s.id == HEAD) visible = info.headLocked && !leaving;
            if (moving && !leaving) {
                // An arm follows: only pinned panels stay. Holding Menu for "arms home" shows its bar and note.
                if (s.id == STATUS) visible &= pins.pinned("status");
                else if (s.id == SESSION) visible &= pins.pinned("session") || menuHeld;
                else if (s.id == HELP) visible &= pins.pinned("help");
                else if (s.id == DEV) visible &= pins.pinned("dev");
                else if (s.id == ASK) visible &= note.length() > 0 && !asking;
                else visible = false;           // tools and the Panels list: they cannot be used now anyway
            }
            if (s.bmp == null) {
                s.bmp = Bitmap.createBitmap(s.w, s.h, Bitmap.Config.ARGB_8888);
                s.canvas = new Canvas(s.bmp);
                s.buf = ByteBuffer.allocateDirect(s.w * s.h * 4);
            }
            if (visible) {
                s.bmp.eraseColor(Color.TRANSPARENT);
                synchronized (this) {
                    switch (s.id) {
                        case STATUS: drawStatus(s); break;
                        case SESSION: drawSession(s); break;
                        case TOOLS: drawTools(s); break;
                        case HELP: drawHelp(s); break;
                        case ASK: drawAsk(s, asking, leaving); break;
                        case DEV: drawDev(s); break;
                        case PICK: drawPick(s); break;
                        case HEAD: drawHead(s); break;
                        default: break;
                    }
                    drawCursor(s);
                }
                s.buf.rewind();
                s.bmp.copyPixelsToBuffer(s.buf);
                s.buf.rewind();
            }
            TeleopActivity.nativeSetPanel(s.id, s.w, s.h, visible ? s.buf : null, s.x, s.y, Z, s.width, visible,
                    s.pointer && visible);
        }
    }

    private void card(Canvas c, int w, int h) {
        fill.setStyle(Paint.Style.FILL);
        fill.setColor((cSurface & 0x00FFFFFF) | 0xE8000000);       // dark, nearly opaque: readable on any background
        c.drawRoundRect(new RectF(2, 2, w - 2, h - 2), 26, 26, fill);
        fill.setStyle(Paint.Style.STROKE);
        fill.setStrokeWidth(2);
        fill.setColor(cDivider);
        c.drawRoundRect(new RectF(2, 2, w - 2, h - 2), 26, 26, fill);
        fill.setStyle(Paint.Style.FILL);
    }

    private void label(Canvas c, String s, float x, float y, float size, int color, boolean bold) {
        text.setTextSize(size);
        text.setColor(color);
        text.setFakeBoldText(bold);
        c.drawText(s, x, y, text);
    }

    /** A label that shrinks (down to 70 %) so it ends before maxRight instead of running off the panel. */
    private void labelFit(Canvas c, String s, float x, float y, float size, float maxRight, int color, boolean bold) {
        text.setTextSize(size);
        text.setFakeBoldText(bold);
        float w = text.measureText(s);
        float room = maxRight - x;
        if (w > room) size = Math.max(size * 0.7f, size * room / w);
        label(c, s, x, y, size, color, bold);
    }

    private float chip(Canvas c, String s, float x, float y, int color) {
        text.setTextSize(28);
        text.setFakeBoldText(false);
        float w = text.measureText(s) + 28;
        fill.setColor((color & 0x00FFFFFF) | 0x40000000);
        c.drawRoundRect(new RectF(x, y - 32, x + w, y + 10), 21, 21, fill);
        text.setColor(color);
        c.drawText(s, x + 14, y, text);
        return x + w + 10;
    }

    private void drawStatus(Spec s) {
        Canvas c = s.canvas;
        card(c, s.w, s.h);
        label(c, info.robotLabel, 24, 50, 32, cText, true);
        if (info.dev) {
            float w = 110;
            fill.setColor(0x55000000 | (cPrimaryLight & 0xFFFFFF));
            c.drawRoundRect(new RectF(s.w - w - 24, 16, s.w - 24, 62), 22, 22, fill);
            label(c, "DEV", s.w - w - 24 + 28, 51, 30, cText, true);
        }
        float x = 24;
        boolean searching = link.startsWith("searching");
        // "connected" only while data really goes out: a send that keeps failing is not a connection.
        String linkText = !searching && !sending ? "not sending" : link;
        x = chip(c, linkText, x, 112, searching || !sending ? cWarning : cSuccess);
        x = chip(c, String.format(Locale.US, "%.0f fps", fps), x, 112, cMuted);
        // With No sensors the robot ignores body data, so a frozen or missing body is not a warning.
        String b = info.noSensors ? "no sensors: arms only" : body == 1 ? "tracking: real"
                : body == 2 ? "tracking: frozen" : "tracking: placeholder";
        // second line
        float x2 = 24;
        x2 = chip(c, b, x2, 156, info.noSensors ? cTertiary : body == 1 ? cSuccess : body == 2 ? cError : cWarning);
        if (!word.isEmpty()) chip(c, "page word " + word, x2, 156, cTertiary);
    }

    private void drawSession(Spec s) {
        Canvas c = s.canvas;
        card(c, s.w, s.h);
        label(c, robotState >= 0 ? "Session" : "Session, from the buttons of this app", 24, 44, 24, cMuted, false);
        labelFit(c, session.line(robotState), 24, 90, 32, s.w - 24, cText, true);
        float mp = menuProgress();
        if (mp > 0f) {
            label(c, "Holding Menu: arms go home", 24, 128, 22, cWarning, true);
            fill.setColor(cTonal);
            c.drawRoundRect(new RectF(24, 138, s.w - 24, 158), 10, 10, fill);
            fill.setColor(cWarning);
            c.drawRoundRect(new RectF(24, 138, 24 + (s.w - 48) * mp, 158), 10, 10, fill);
        } else {
            PanelLogic.RobotView rv = PanelLogic.robotView(robotState, info.noSensors);
            if (rv == null) {
                label(c, "The robot does not report back: calibration and", 24, 128, 22, cMuted, false);
                label(c, "its own state are not known here.", 24, 156, 22, cMuted, false);
            } else {
                labelFit(c, rv.line1, 24, 128, 22, s.w - 24, cMuted, false);
                labelFit(c, rv.line2, 24, 158, 24, s.w - 24, rv.warn ? cWarning : cSuccess, true);
            }
        }
    }

    private void drawTools(Spec s) {
        Canvas c = s.canvas;
        card(c, s.w, s.h);
        int hov = ptrPanel == TOOLS && ptrInteractive ? toolButtonAt(ptrU, ptrV) : -1;
        String[] names = {"Arms home", "Help", "Panels", "Leave"};
        for (int i = 0; i < names.length; i++) {
            RectF r = TOOL_BTN[i];
            boolean open = (i == 1 && helpOn) || (i == 2 && pickOn);
            fill.setColor(hov == i ? cPrimary : open ? ((cPrimary & 0x00FFFFFF) | 0x80000000) : cTonal);
            c.drawRoundRect(r, 16, 16, fill);
            if (i == 3 && holdProgress > 0f) {
                fill.setColor(cPrimary);
                c.drawRoundRect(new RectF(r.left, r.top, r.left + (r.width() * holdProgress), r.bottom), 16, 16, fill);
            }
            text.setTextSize(30);
            text.setFakeBoldText(true);
            text.setColor(cText);
            float tw = text.measureText(names[i]);
            c.drawText(names[i], r.centerX() - tw / 2, r.centerY() + 11, text);
        }
    }

    private void drawHead(Spec s) {
        Canvas c = s.canvas;
        card(c, s.w, s.h);
        int hov = ptrPanel == HEAD && ptrInteractive ? headButtonAt(ptrU, ptrV) : -1;
        String[] names = {"Up", "Down"};
        for (int i = 0; i < 2; i++) {
            RectF r = HEAD_BTN[i];
            fill.setColor(hov == i ? cPrimary : cTonal);
            c.drawRoundRect(r, 16, 16, fill);
            text.setTextSize(30);
            text.setFakeBoldText(true);
            text.setColor(cText);
            float tw = text.measureText(names[i]);
            c.drawText(names[i], r.centerX() - tw / 2, r.centerY() + 11, text);
        }
        text.setTextSize(20);
        text.setFakeBoldText(false);
        text.setColor(cMuted);
        String t1 = "Robot head";
        c.drawText(t1, 260 - text.measureText(t1) / 2, 44, text);
        text.setTextSize(30);
        text.setFakeBoldText(true);
        text.setColor(cText);
        String t2 = PanelLogic.tiltText(info.tiltDeg);
        c.drawText(t2, 260 - text.measureText(t2) / 2, 84, text);
    }

    private void drawHelp(Spec s) {
        Canvas c = s.canvas;
        card(c, s.w, s.h);
        label(c, "Controls", 28, 52, 34, cText, true);
        label(c, "Left hand", 300 - 50, 92, 22, cMuted, true);
        label(c, "Right hand", 460 - 52, 92, 22, cMuted, true);
        controller(c, 300, 110, true);
        controller(c, 460, 110, false);
        // labels beside the trigger, grip and menu button
        rlabel(c, "Index trigger", 222, 160, 22, cText, true);
        rlabel(c, "closes the hand", 222, 184, 20, cMuted, false);
        rlabel(c, "Grip", 222, 250, 22, cText, true);
        String gripHeld = info.noSensors ? "held: this arm follows" : "both held: arms follow";
        String gripFree = info.noSensors ? "let go: it pauses" : "let go: pause";
        rlabel(c, gripHeld, 222, 274, 20, cMuted, false);
        rlabel(c, gripFree, 222, 298, 20, cMuted, false);
        rlabel(c, "Menu, hold 1 s", 222, 345, 22, cWarning, true);
        rlabel(c, "arms go home", 222, 369, 20, cWarning, false);
        label(c, "Index trigger", 538, 160, 22, cText, true);
        label(c, "closes the hand", 538, 184, 20, cMuted, false);
        label(c, "Grip", 538, 250, 22, cText, true);
        label(c, gripHeld, 538, 274, 20, cMuted, false);
        label(c, gripFree, 538, 298, 20, cMuted, false);
        String[][] rows = {
                {"X + Y + A + B together, then let go", "Calibrate. Stand like the robot, face the way it faces."},
                info.noSensors
                        ? new String[] {"Then press X once", "One arm at a time: each grip moves its own arm."}
                        : new String[] {"Hold both grips", "Both arms follow you. Let go of both to pause."},
                {"Y + left trigger, or B + right trigger", "Next hand gesture."},
                {"Leave", "Point at Leave, hold the trigger 2 s. Both grips released."},
        };
        float y = 420;
        fill.setColor(cDivider);
        c.drawRect(28, y - 22, s.w - 28, y - 21, fill);
        for (String[] r : rows) {
            label(c, r[0], 28, y + 10, 24, cText, true);
            label(c, r[1], 28, y + 36, 21, cMuted, false);
            y += 56;
        }
    }

    private void rlabel(Canvas c, String s, float xRight, float y, float size, int color, boolean bold) {
        text.setTextSize(size);
        text.setFakeBoldText(bold);
        text.setColor(color);
        c.drawText(s, xRight - text.measureText(s), y, text);
    }

    /** One controller, front view. The trigger and grip tabs sit on the outer side; the Menu button only on the left. */
    private void controller(Canvas c, float cx, float top, boolean left) {
        float out = left ? -1f : 1f;                      // outer side
        // tracking ring behind the head
        fill.setStyle(Paint.Style.STROKE);
        fill.setStrokeWidth(9);
        fill.setColor(0xFF3A3A4D);
        c.drawCircle(cx - out * 4, top + 60, 66, fill);
        fill.setStyle(Paint.Style.FILL);
        // handle and head
        fill.setColor(0xFF2A2A3A);
        c.drawRoundRect(new RectF(cx - 32, top + 120, cx + 32, top + 270), 30, 30, fill);
        c.drawRoundRect(new RectF(cx - 50, top + 18, cx + 50, top + 160), 46, 46, fill);
        fill.setStyle(Paint.Style.STROKE);
        fill.setStrokeWidth(2);
        fill.setColor(0xFF55556B);
        c.drawRoundRect(new RectF(cx - 50, top + 18, cx + 50, top + 160), 46, 46, fill);
        fill.setStyle(Paint.Style.FILL);
        // trigger (purple) and grip (teal) tabs on the outer side
        float tx = out < 0 ? cx - 68 : cx + 52;
        fill.setColor(cPrimary);
        c.drawRoundRect(new RectF(tx, top + 40, tx + 16, top + 100), 8, 8, fill);
        fill.setColor(cSuccess);
        c.drawRoundRect(new RectF(tx + (out < 0 ? 2 : -2), top + 125, tx + (out < 0 ? 18 : 14), top + 205), 8, 8, fill);
        // thumbstick
        fill.setColor(0xFF15151F);
        c.drawCircle(cx, top + 62, 22, fill);
        fill.setColor(0xFF55556B);
        c.drawCircle(cx, top + 62, 13, fill);
        // face buttons
        float ux = cx + (left ? 22 : -22), lx2 = cx + (left ? -16 : 16);
        String up = left ? "Y" : "B", lo = left ? "X" : "A";
        fill.setColor(cTertiary);
        c.drawCircle(ux, top + 108, 16, fill);
        c.drawCircle(lx2, top + 138, 16, fill);
        text.setTextSize(20);
        text.setFakeBoldText(true);
        text.setColor(cText);
        c.drawText(up, ux - text.measureText(up) / 2, top + 115, text);
        c.drawText(lo, lx2 - text.measureText(lo) / 2, top + 145, text);
        if (left) {
            // Menu button: amber, with a ring so it stands out; its label has a leader line
            fill.setStyle(Paint.Style.STROKE);
            fill.setStrokeWidth(3);
            fill.setColor(cWarning);
            c.drawCircle(cx, top + 185, 15, fill);
            fill.setStyle(Paint.Style.FILL);
            c.drawCircle(cx, top + 185, 9, fill);
            fill.setStrokeWidth(2);
            fill.setStyle(Paint.Style.STROKE);
            c.drawLine(228, top + 228, cx - 14, top + 192, fill);
            fill.setStyle(Paint.Style.FILL);
        }
    }

    private void drawAsk(Spec s, boolean asking, boolean leaving) {
        Canvas c = s.canvas;
        card(c, s.w, s.h);
        if (leaving) {
            label(c, "Leaving…", 28, 70, 40, cText, true);
            label(c, "Sending goodbye, then back to setup.", 28, 120, 26, cMuted, false);
            return;
        }
        if (asking) {
            label(c, "Send the arms home?", 28, 64, 36, cText, true);
            label(c, "The robot returns to its start position.", 28, 96, 22, cMuted, false);
            int hov = ptrPanel == ASK && ptrInteractive ? askButtonAt(ptrU, ptrV) : -1;
            String[] names = {"Send home", "Cancel"};
            for (int i = 0; i < 2; i++) {
                RectF r = ASK_BTN[i];
                fill.setColor(hov == i ? cPrimary : (i == 0 ? ((cPrimary & 0x00FFFFFF) | 0xB0000000) : cTonal));
                c.drawRoundRect(r, 16, 16, fill);
                text.setTextSize(30);
                text.setFakeBoldText(true);
                text.setColor(cText);
                float tw = text.measureText(names[i]);
                c.drawText(names[i], r.centerX() - tw / 2, r.centerY() + 11, text);
            }
            return;
        }
        label(c, note, 28, 100, 36, cText, true);
    }

    private void drawPick(Spec s) {
        Canvas c = s.canvas;
        card(c, s.w, s.h);
        label(c, "Panels while an arm moves", 24, 48, 30, cText, true);
        label(c, "Ticked panels stay visible. The rest hide.", 24, 80, 22, cMuted, false);
        int hov = ptrPanel == PICK && ptrInteractive ? pickRowAt(ptrU, ptrV) : -1;
        String[] names = pickNames();
        String[] titles = {"Status", "Session", "Help", "DEV readout"};
        for (int i = 0; i < names.length; i++) {
            float top = PICK_ROW_TOP + i * PICK_ROW_H;
            RectF r = new RectF(16, top + 4, 584, top + PICK_ROW_H - 4);
            fill.setColor(hov == i ? cTonal : ((cTonal & 0x00FFFFFF) | 0x60000000));
            c.drawRoundRect(r, 14, 14, fill);
            boolean on = pins.pinned(names[i]);
            RectF box = new RectF(r.left + 16, r.centerY() - 16, r.left + 48, r.centerY() + 16);
            fill.setColor(on ? cPrimary : cDivider);
            c.drawRoundRect(box, 8, 8, fill);
            if (on) label(c, "\u2713", box.left + 6, box.bottom - 7, 26, cText, true);
            label(c, titles[i], r.left + 64, r.centerY() + 9, 26, cText, false);
            label(c, on ? "stays" : "hides", r.right - 90, r.centerY() + 9, 22, on ? cPrimaryLight : cMuted, false);
        }
        RectF done = new RectF(384, 340, 584, 404);
        fill.setColor(hov == PICK_DONE ? cPrimary : cTonal);
        c.drawRoundRect(done, 16, 16, fill);
        text.setTextSize(28);
        text.setFakeBoldText(true);
        text.setColor(cText);
        c.drawText("Done", done.centerX() - text.measureText("Done") / 2, done.centerY() + 10, text);
        label(c, "Arms home and Leave", 24, 362, 20, cMuted, false);
        label(c, "never show while moving.", 24, 388, 20, cMuted, false);
    }

    private void drawDev(Spec s) {
        Canvas c = s.canvas;
        card(c, s.w, s.h);
        label(c, "DEV: no robot connected", 24, 50, 32, cPrimaryLight, true);
        text.setTypeface(Typeface.MONOSPACE);
        String[] lines = {
                String.format(Locale.US, "frame loop  %5.1f fps  sending %s", fps, sending ? "yes" : "no"),
                String.format(Locale.US, "datagrams   %d   errors %d   reopens %d", sentTotal, sendErrors, linkReopens),
                String.format(Locale.US, "triggers    L %.2f   R %.2f", lTrig, rTrig),
                String.format(Locale.US, "grips       L %.2f   R %.2f", lGrip, rGrip),
                String.format(Locale.US, "sticks      L %+.1f %+.1f  R %+.1f %+.1f", lx, ly, rx, ry),
                "buttons     " + buttonNames(),
                "tracking    " + (body == 1 ? "real body" : body == 2 ? "frozen, restarting" : "no body (placeholder)"),
                "link        " + link,
                fatalCode == 1 ? "ERROR latched: sending stopped" : fatalCode == 2 ? "CONFIG error: not sending" : "",
        };
        float y = 96;
        for (String l : lines) {
            label(c, l, 24, y, 23, cText, false);
            y += 32;
        }
        text.setTypeface(face);
    }

    private String buttonNames() {
        String[] n = {"X", "Y", "A", "B", "Lclick", "Rclick", "Lmenu", "Rmenu"};
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < n.length; i++) {
            if ((buttons & (1 << i)) != 0) sb.append(n[i]).append(' ');
        }
        return sb.length() == 0 ? "-" : sb.toString();
    }

    private void drawCursor(Spec s) {
        if (!s.pointer || ptrPanel != s.id || !ptrInteractive) return;
        fill.setStyle(Paint.Style.STROKE);
        fill.setStrokeWidth(5);
        fill.setColor(ptrTrigger ? cText : cPrimaryLight);
        s.canvas.drawCircle(ptrU * s.w, ptrV * s.h, 12, fill);
        fill.setStyle(Paint.Style.FILL);
    }
}
