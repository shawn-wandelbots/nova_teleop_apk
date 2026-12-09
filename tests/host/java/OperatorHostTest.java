import com.novateleop.discovery.AddressEntry;
import com.novateleop.discovery.BridgeInfo;
import com.novateleop.discovery.KnownRobots;
import com.novateleop.discovery.LinkMonitor;
import com.novateleop.discovery.PanelLogic;
import com.novateleop.discovery.WebSessionCodec;
import java.util.ArrayList;
import java.util.List;

/** Robot list and remembered robot, address boxes, reconnect logic, panel logic. No Android needed. */
public final class OperatorHostTest {
    private static void check(boolean ok, String what) {
        if (!ok) throw new AssertionError(what);
    }

    private static KnownRobots.BridgeAt bridge(String model, String id, String addr, String mode) {
        return new KnownRobots.BridgeAt(new BridgeInfo("0.2.0", model, id, 39500, mode, false), addr);
    }

    private static KnownRobots.Saved saved(String model, String id, String host, long seen) {
        KnownRobots.Saved s = new KnownRobots.Saved();
        s.model = model;
        s.robotId = id;
        s.host = host;
        s.lastSeenMs = seen;
        return s;
    }

    static void robotList() {
        List<KnownRobots.BridgeAt> found = new ArrayList<KnownRobots.BridgeAt>();
        found.add(bridge("G2", "71c2", "10.0.0.7", "publish"));
        found.add(bridge("G2", "a3f9", "10.0.0.9", "dry-run"));    // the remembered robot, at a NEW address
        found.add(bridge("DEV", "dev0", "10.0.0.3", "dry-run"));
        List<KnownRobots.Saved> old = new ArrayList<KnownRobots.Saved>();
        old.add(saved("G2", "a3f9", "10.0.0.4", 5));               // same identity, old address
        old.add(saved("G2", "9d04", "10.0.0.5", 1));               // not on the network now
        List<KnownRobots.Row> rows = KnownRobots.merge(found, old, "G2|a3f9");
        check(rows.size() == 4, "identity merges the two a3f9 entries: " + rows.size());
        check(rows.get(0).key.equals("G2|a3f9") && rows.get(0).host.equals("10.0.0.9") && rows.get(0).found,
                "last used robot first, at its new address");
        check(KnownRobots.preselect(rows) == 0, "preselected");
        check(rows.get(0).mode.equals("test") && rows.get(1).mode.equals("live"), "test/live shown");
        check(rows.get(2).dev && !rows.get(0).dev, "DEV marked");
        check(!rows.get(3).found && rows.get(3).key.equals("G2|9d04"), "not-found robot listed last");
        check(KnownRobots.preselect(KnownRobots.merge(found, old, "G2|zzzz")) == -1, "unknown last key: none preselected");

        List<KnownRobots.Saved> s2 = KnownRobots.remember(old, saved("G2", "a3f9", "10.0.0.9", 9));
        check(s2.size() == 2 && s2.get(0).host.equals("10.0.0.9"), "remember replaces by identity, newest first");
        check(KnownRobots.forget(s2, "G2|9d04").size() == 1, "forget");
        String text = KnownRobots.toText(s2, "G2|a3f9");
        check(KnownRobots.lastKeyFromText(text).equals("G2|a3f9"), "last key round trip");
        List<KnownRobots.Saved> back = KnownRobots.savedFromText(text);
        check(back.size() == 2 && back.get(1).robotId.equals("9d04") && back.get(1).lastSeenMs == 1, "file round trip");
        check(KnownRobots.savedFromText("robot\tG2\tx\t\t39500\t1\nrubbish\nrobot\tG2\tx\th\t25618\t1\n").isEmpty(),
                "bad lines skipped (no host, forbidden port)");
        check(KnownRobots.keyOf("", "", "Robot.Local").equals("manual|robot.local"), "hand-added robot keyed by text");
    }

    static void address() {
        check("192.168.1.20".equals(AddressEntry.joinIp(new String[] {"192", "168", "1", "20"})), "join");
        check("10.0.0.1".equals(AddressEntry.joinIp(new String[] {"010", "0", "00", "1"})), "leading zeros are numbers");
        check(AddressEntry.joinIp(new String[] {"256", "1", "1", "1"}) == null, "256 rejected");
        check(AddressEntry.joinIp(new String[] {"1", "1", "1", ""}) == null, "empty part rejected");
        check(AddressEntry.joinIp(new String[] {"1", "1", "1"}) == null, "three parts rejected");
        check(AddressEntry.cleanPart("1a2b3c4").equals("123"), "digits only, at most three");
        check(!AddressEntry.partComplete("1") && !AddressEntry.partComplete("19") && AddressEntry.partComplete("192")
                && AddressEntry.partComplete("26") && AddressEntry.partComplete("255"), "auto-advance rule");
        check(String.join(",", AddressEntry.splitIp("10.1.2.3")).equals("10,1,2,3"), "split");
        check(String.join(",", AddressEntry.splitIp("bad")).equals(",,,"), "split of a bad address");
        check("robot.example.com".equals(AddressEntry.cleanUrl("http://robot.example.com:8080/x")), "url cleaned");
        check("hdu".equals(AddressEntry.cleanUrl(" hdu ")), "short name");
        check(AddressEntry.cleanUrl("bad host") == null && AddressEntry.cleanUrl("a..b") == null
                && AddressEntry.cleanUrl("") == null, "bad urls rejected");
    }

    static void reconnect() {
        long t = 0;
        LinkMonitor m = new LinkMonitor("G2|a3f9", "10.0.0.9", t);
        // connected: probes the known address, nothing else
        LinkMonitor.Actions a = m.tick(t);
        check(a.probeKnownAddress && !a.reopenSockets && !a.searchNetwork, "probes while connected");
        m.onReply("G2|a3f9", "10.0.0.9", t + 100);
        check(m.state() == LinkMonitor.State.CONNECTED, "still connected");
        // another robot answering is ignored
        m.onReply("G2|71c2", "10.0.0.7", t + 200);
        check(m.address().equals("10.0.0.9"), "other robot ignored");
        // silence: searching, reopen once, search
        a = m.tick(t + 100 + LinkMonitor.SILENCE_MS + 1);
        check(m.state() == LinkMonitor.State.SEARCHING && a.reopenSockets && a.searchNetwork, "silence starts the search");
        long t2 = t + 100 + LinkMonitor.SILENCE_MS + 1;
        a = m.tick(t2 + 250);
        check(!a.reopenSockets && !a.searchNetwork, "no storm of reopens and searches");
        a = m.tick(t2 + LinkMonitor.SEARCH_EVERY_MS + 1);
        check(a.searchNetwork && !a.reopenSockets, "search repeats every few seconds");
        // the same robot answers from a new address
        m.onReply("G2|a3f9", "10.0.0.44", t2 + 3500);
        a = m.tick(t2 + 3500);
        check("10.0.0.44".equals(a.retarget) && a.reopenSockets, "carry on at the new address");
        check(m.state() == LinkMonitor.State.RECONNECTED && m.address().equals("10.0.0.44"), "reconnected state");
        // network change: immediate reopen and search
        a = m.tick(t2 + 10000);
        m.onNetworkChanged(t2 + 20000);
        a = m.tick(t2 + 20000);
        check(a.reopenSockets && a.searchNetwork && m.state() == LinkMonitor.State.SEARCHING, "network change acts at once");
        m.onReply("G2|a3f9", "10.0.0.44", t2 + 20400);
        check(m.state() == LinkMonitor.State.CONNECTED, "same address answered again: connected");
        // a send failure also reopens
        m.onSendFailure(t2 + 30000);
        a = m.tick(t2 + 30000);
        check(a.reopenSockets && a.searchNetwork, "send failure reopens and searches");
        // a robot without identity (added by hand): sockets are reopened, but it never claims to be 'searching'
        LinkMonitor h = new LinkMonitor("manual|10.0.0.9", "10.0.0.9", 0);
        a = h.tick(60000);
        check(!a.reopenSockets && !a.searchNetwork && h.state() == LinkMonitor.State.CONNECTED, "no identity: no guessing");
        h.onSendFailure(60000);
        check(h.tick(60001).reopenSockets, "no identity: dead socket still reopened");
    }

    static void panels() {
        check(PanelLogic.interactive(0f, 0.1f) && !PanelLogic.interactive(0.5f, 0f) && !PanelLogic.interactive(0f, 1f),
                "panels only while both grips are released");
        PanelLogic.HoldToLeave h = new PanelLogic.HoldToLeave();
        check(h.update(0, true, true, true) == 0f, "start");
        check(h.update(1000, true, true, true) == 0.5f && !h.fired(), "half way");
        check(h.update(1500, false, true, true) == 0f, "looking away cancels");
        check(h.update(1600, true, true, true) == 0f && h.update(2900, true, true, true) < 1f, "restarts from zero");
        check(h.update(1600 + 2000, true, true, true) == 1f && h.fired(), "fires after two seconds");
        check(h.update(4000, true, true, false) == 0f, "a grip cancels");
        PanelLogic.HoldToLeave g = new PanelLogic.HoldToLeave();
        g.update(0, true, true, true);
        check(g.update(1900, true, false, true) == 0f && !g.fired(), "letting go cancels");
        PanelLogic.AutoHide ah = new PanelLogic.AutoHide();
        check(!ah.update(0, 0f, 0f), "panels shown at rest");
        check(!ah.update(100, 0.3f, 0f), "a half-pressed grip does not hide");
        check(ah.update(200, 0.9f, 0f), "one grip held (one arm follows) hides");
        check(ah.update(300, 0f, 0.8f), "the other grip alone keeps them hidden");
        check(ah.update(400, 0f, 0f) && ah.update(900, 0f, 0f), "still hidden right after letting go");
        check(!ah.update(1000, 0f, 0f), "shown again 600 ms after both grips are released");
        check(ah.update(1100, 0.6f, 0.6f), "both grips hide");
        check(ah.update(1200, 0f, 0f) && ah.update(1300, 0.9f, 0f) && ah.update(1850, 0f, 0f), "short release does not flash");
        check(!ah.update(2450, 0f, 0f), "shown after a full release");
        PanelLogic.Pins pins = PanelLogic.Pins.fromText("session, dev,bogus");
        check(pins.pinned("session") && pins.pinned("dev") && !pins.pinned("help") && !pins.pinned("bogus"), "pins parsed");
        pins.toggle("dev");
        pins.toggle("status");
        check(pins.toText().equals("status,session"), "pins stored: " + pins.toText());
        check(PanelLogic.Pins.fromText(null).toText().isEmpty() && PanelLogic.Pins.fromText("").toText().isEmpty(), "empty pins");
        PanelLogic.SessionTracker st = new PanelLogic.SessionTracker();
        check(st.line().equals("Not calibrated yet"), "starts not calibrated");
        st.update(15, true);
        check(st.line().equals("Not calibrated yet"), "chord held, not yet released");
        st.update(0, true);
        check(st.line().equals("Paused, calibration was pressed"), "chord released = calibration pressed");
        st.update(0, false);
        check(st.running() && st.line().startsWith("Session running"), "both grips held = running");
        st.update(0, true);
        st.homeWasSent();
        check(st.line().equals("Paused, arms sent home"), "home sent");
        PanelLogic.SessionTracker st2 = new PanelLogic.SessionTracker();
        st2.update(15, false);      // chord with grips held does not calibrate
        st2.update(0, false);
        check(st2.line().equals("Grips held, but no calibration seen"), "chord with grips held is not a calibration");
        PanelLogic.HomeConfirm c = new PanelLogic.HomeConfirm();
        check(!c.pressConfirm(0), "confirm without asking does nothing");
        c.pressHomeButton(100);
        check(c.asking(200) && c.pressConfirm(300) && !c.asking(400), "two steps send once");
        c.pressHomeButton(0);
        check(!c.pressConfirm(PanelLogic.CONFIRM_WINDOW_MS + 1), "ask expires");
    }

    static void robotStateAndTilt() {
        check(PanelLogic.robotView(-1, true) == null, "no state: the old text stays");
        int u = WebSessionCodec.STATE_UNLOCKED, t = WebSessionCodec.STATE_TELEOP, l = WebSessionCodec.STATE_LIVE,
                f = WebSessionCodec.STATE_FRAMES, ck = WebSessionCodec.STATE_CALIB_KNOWN, c = WebSessionCodec.STATE_CALIBRATED,
                ik = WebSessionCodec.STATE_INCR_KNOWN, i = WebSessionCodec.STATE_INCREMENTAL,
                hk = WebSessionCodec.STATE_HEAD_KNOWN;
        check(PanelLogic.robotView(0, true).line2.contains("type the word"), "first: the word");
        check(PanelLogic.robotView(u, true).line2.contains("Start teleoperation mode"), "then: teleop mode");
        check(PanelLogic.robotView(u | t, true).line2.contains("Go live"), "then: go live");
        check(PanelLogic.robotView(u | t | l, true).line2.contains("no frames"), "no frames");
        check(PanelLogic.robotView(u | t | l | f | ck, true).line2.contains("calibrate"), "then: calibrate");
        PanelLogic.RobotView v = PanelLogic.robotView(u | t | l | f | ck | c | ik, true);
        check(v.warn && v.line2.contains("press X once"), "No sensors: X once when one arm per grip is off");
        v = PanelLogic.robotView(u | t | l | f | ck | c | ik | i, true);
        check(!v.warn && v.line2.contains("that arm follows") && v.line1.contains("1 arm/grip"), "ready, one arm per grip");
        check(!PanelLogic.robotView(u | t | l | f | ck | c | ik, false).warn, "with trackers X is not asked for");
        check(PanelLogic.robotView(u | t | l | f | hk, true).line1.contains("head not set"), "head not set");
        check(!PanelLogic.robotView(u | t | l | f, true).warn, "nothing known about calibration: no warning");
        PanelLogic.SessionTracker tr = new PanelLogic.SessionTracker();
        check(tr.line(u | ck | c).equals("Paused, the robot is calibrated"), "title follows the robot's calibration");
        check(tr.line(u | ck).equals("Not calibrated yet"), "robot says not calibrated");
        check(tr.line(-1).equals("Not calibrated yet") && tr.line(u).equals("Not calibrated yet"), "no robot calibration: the buttons decide");
        check(PanelLogic.nextTilt(0, 1) == 5 && PanelLogic.nextTilt(0, -1) == -5, "tilt steps of 5");
        check(PanelLogic.nextTilt(60, 1) == 60 && PanelLogic.nextTilt(-30, -1) == -30, "tilt stays in range");
        check(PanelLogic.tiltText(0).equals("level") && PanelLogic.tiltText(10).equals("10\u00b0 down")
                && PanelLogic.tiltText(-5).equals("5\u00b0 up"), "tilt text");
    }

    public static void main(String[] args) {
        robotStateAndTilt();
        robotList();
        address();
        reconnect();
        panels();
        System.out.println("OperatorHostTest: ok");
    }
}
