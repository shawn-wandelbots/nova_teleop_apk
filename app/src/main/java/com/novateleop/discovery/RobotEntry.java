package com.novateleop.discovery;

import java.util.List;

/** One address found by a scan, with everything that was learned about it. */
public final class RobotEntry {
    public final String address;
    /** Host name that was answered by LLMNR, or null if this address did not answer one. */
    public String llmnrName;
    /** A records of the LLMNR answer (may differ from {@link #address} on a multi-homed robot). */
    public List<String> llmnrRecords;
    /** NTD1 reply of a teleop bridge at this address, or null. */
    public BridgeInfo bridge;

    public RobotEntry(String address) {
        this.address = address;
    }
}
