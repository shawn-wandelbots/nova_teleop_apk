package com.novateleop.discovery;

/** What a teleop bridge said about itself in an NTD1 discovery reply. */
public final class BridgeInfo {
    public static final String MODE_DRY_RUN = "dry-run";
    public static final String MODE_PUBLISH = "publish";

    public final String bridgeVersion;   // "" if not reported
    public final String model;           // "" if not reported
    public final String robotId;         // short id (tail of the robot's name), "" if not reported
    public final int dataPort;           // NTB1 port, or 0 if missing / not a port the app may use
    public final String mode;            // MODE_DRY_RUN, MODE_PUBLISH or "" (unknown)
    public final boolean senderLocked;

    public BridgeInfo(String bridgeVersion, String model, String robotId, int dataPort, String mode,
                      boolean senderLocked) {
        this.bridgeVersion = bridgeVersion;
        this.model = model;
        this.robotId = robotId;
        this.dataPort = dataPort;
        this.mode = mode;
        this.senderLocked = senderLocked;
    }

    public boolean publishing() {
        return MODE_PUBLISH.equals(mode);
    }

    public boolean dryRun() {
        return MODE_DRY_RUN.equals(mode);
    }
}
