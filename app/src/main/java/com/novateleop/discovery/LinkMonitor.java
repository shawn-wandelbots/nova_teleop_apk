package com.novateleop.discovery;

/**
 * Decides what the app does when the robot stops answering, a send fails, or Android reports a
 * network change: reopen the sockets, search again, and when the SAME robot (model + robot id)
 * answers from a new address, carry on with that address. It never ends the session: the caller
 * keeps the same session id and word, and never sends a goodbye because of a lost network.
 * Time is passed in (milliseconds), so it can be tested without waiting. Pure Java.
 */
public final class LinkMonitor {
    public enum State { CONNECTED, SEARCHING, RECONNECTED }

    public static final long SILENCE_MS = 4000;       // no answer for this long = the robot is gone
    public static final long PROBE_EVERY_MS = 2000;   // ask the known address while connected
    public static final long SEARCH_EVERY_MS = 3000;  // search the network while hunting
    public static final long MIN_REOPEN_GAP_MS = 1000;

    /** What the caller must do now. */
    public static final class Actions {
        public boolean reopenSockets;
        public boolean searchNetwork;      // broadcast search
        public boolean probeKnownAddress;  // unicast probe to the current address
        public String retarget;            // new robot address to send to, or null
        public boolean any() {
            return reopenSockets || searchNetwork || probeKnownAddress || retarget != null;
        }
    }

    private final String key;                 // model|robot id, or "" for a robot without identity
    private String address;
    private State state = State.CONNECTED;
    private long lastAnswer;
    private long lastProbe = Long.MIN_VALUE / 2;
    private long lastSearch = Long.MIN_VALUE / 2;
    private long lastReopen = Long.MIN_VALUE / 2;
    private boolean reopenWanted;
    private boolean searchWanted;
    private String pendingRetarget;

    public LinkMonitor(String key, String address, long now) {
        this.key = key == null ? "" : key;
        this.address = address;
        this.lastAnswer = now;
    }

    public State state() {
        return state;
    }

    public String address() {
        return address;
    }

    /** True if the robot can be told apart (it answered the search with a model and id). */
    public boolean identified() {
        return !key.isEmpty() && !key.startsWith("manual|");
    }

    /** An answer to the network search or to the unicast probe. */
    public void onReply(String replyKey, String replyAddress, long now) {
        if (!identified() || !key.equals(replyKey)) return;     // another robot: ignore
        lastAnswer = now;
        if (!replyAddress.equals(address)) {
            address = replyAddress;
            pendingRetarget = replyAddress;
            state = State.RECONNECTED;
        } else if (state == State.SEARCHING) {
            state = State.CONNECTED;
        }
    }

    /** A send on the socket failed (the socket is dead after Wi-Fi changes or sleep). */
    public void onSendFailure(long now) {
        reopenWanted = true;
        searchWanted = true;
        if (identified() && state != State.SEARCHING) state = State.SEARCHING;
    }

    /** Android says the network changed. */
    public void onNetworkChanged(long now) {
        reopenWanted = true;
        searchWanted = true;
        if (identified()) {
            state = State.SEARCHING;
            lastAnswer = Math.min(lastAnswer, now - SILENCE_MS);
        }
    }

    /** Call about every 250 ms. */
    public Actions tick(long now) {
        Actions a = new Actions();
        if (pendingRetarget != null) {
            a.retarget = pendingRetarget;
            a.reopenSockets = true;         // the destination changed: start from a fresh socket
            lastReopen = now;
            pendingRetarget = null;
        }
        if (identified() && state != State.SEARCHING && now - lastAnswer > SILENCE_MS) {
            state = State.SEARCHING;
            reopenWanted = true;
            searchWanted = true;
        }
        if (reopenWanted && now - lastReopen >= MIN_REOPEN_GAP_MS) {
            a.reopenSockets = true;
            lastReopen = now;
            reopenWanted = false;
        }
        if (identified()) {
            if (state == State.SEARCHING) {
                if (searchWanted || now - lastSearch >= SEARCH_EVERY_MS) {
                    a.searchNetwork = true;
                    a.probeKnownAddress = true;
                    lastSearch = now;
                    searchWanted = false;
                }
            } else if (now - lastProbe >= PROBE_EVERY_MS) {
                a.probeKnownAddress = true;
                lastProbe = now;
            }
        } else {
            searchWanted = false;
        }
        return a;
    }
}
