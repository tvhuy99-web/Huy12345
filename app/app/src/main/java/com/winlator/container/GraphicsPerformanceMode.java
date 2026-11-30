package com.winlator.container;

/** Separate guest graphics compatibility from Android presentation. */
public enum GraphicsPerformanceMode {
    NORMAL("normal"), COMPATIBLE("compatible"), MAXIMUM("maximum");

    public final String id;
    GraphicsPerformanceMode(String id) { this.id = id; }

    public boolean hidesDisplay() { return this != NORMAL; }
    public boolean isMaximum() { return this == MAXIMUM; }

    public static GraphicsPerformanceMode fromConfig(String id, boolean legacyHidden) {
        for (GraphicsPerformanceMode mode : values()) if (mode.id.equals(id)) return mode;
        return legacyHidden ? COMPATIBLE : NORMAL;
    }

    /** Preserve orientation, never increase smaller user-selected resolutions. */
    public int[] limitSize(int width, int height) {
        if (!isMaximum()) return new int[]{width,height};
        boolean portrait = height > width;
        return new int[]{Math.min(width, portrait ? 480 : 640), Math.min(height, portrait ? 640 : 480)};
    }
}
