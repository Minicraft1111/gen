package com.mcpebridge.protocol.pe;

/**
 * Supported Minecraft Pocket Edition backend target versions (0.14.x through 0.15.10).
 */
public enum PeProtocolVersion {
    MCPE_0_14(70, 0x8E, 6, "0.14.x (p70)"),
    MCPE_0_15(84, 0xFE, 6, "0.15.0–0.15.10 (p84)");

    private final int defaultProtocol;
    private final int wrapperByte;
    private final int defaultRakNetProtocol;
    private final String displayName;

    PeProtocolVersion(int defaultProtocol, int wrapperByte, int defaultRakNetProtocol, String displayName) {
        this.defaultProtocol = defaultProtocol;
        this.wrapperByte = wrapperByte;
        this.defaultRakNetProtocol = defaultRakNetProtocol;
        this.displayName = displayName;
    }

    public int defaultProtocol() {
        return defaultProtocol;
    }

    public int wrapperByte() {
        return wrapperByte;
    }

    public int defaultRakNetProtocol() {
        return defaultRakNetProtocol;
    }

    public String displayName() {
        return displayName;
    }

    public boolean supportsPistons() {
        return this == MCPE_0_15;
    }

    public static PeProtocolVersion fromWrapperByte(int wrapperByte) {
        return wrapperByte == 0x8E ? MCPE_0_14 : MCPE_0_15;
    }

    /**
     * Parses CLI/config strings such as "0.14", "0.14.3", "p70", "70", "0.15", "0.15.10", "p84", "84".
     * Returns null when "auto" is specified.
     */
    public static PeProtocolVersion parseExplicit(String value) {
        if (value == null) {
            return null;
        }
        String norm = value.trim().toLowerCase();
        if (norm.isEmpty() || norm.equals("auto")) {
            return null;
        }
        if (norm.startsWith("0.14") || norm.equals("p70") || norm.equals("70") || norm.equals("45") || norm.equals("41")) {
            return MCPE_0_14;
        }
        if (norm.startsWith("0.15") || norm.equals("p84") || norm.equals("84") || norm.equals("81") || norm.equals("82") || norm.equals("83")) {
            return MCPE_0_15;
        }
        try {
            int proto = Integer.parseInt(norm);
            return proto <= 70 ? MCPE_0_14 : MCPE_0_15;
        } catch (NumberFormatException ignored) {
            return null;
        }
    }
}
