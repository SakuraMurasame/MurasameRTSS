package io.perfoverlay.app;

public enum OverlayPlacement {
    TOP("上", 0, -1),
    BOTTOM("下", 0, 1),
    LEFT("左", -1, 0),
    RIGHT("右", 1, 0),
    TOP_LEFT("左上", -1, -1),
    BOTTOM_LEFT("左下", -1, 1),
    TOP_RIGHT("右上", 1, -1),
    BOTTOM_RIGHT("右下", 1, 1);

    public final String label;
    final int horizontal, vertical;

    OverlayPlacement(String label, int horizontal, int vertical) {
        this.label = label;
        this.horizontal = horizontal;
        this.vertical = vertical;
    }

    public boolean isStacked() { return horizontal != 0; }

    public int widthLimit(boolean landscape, int displayWidth, int left, int right) {
        // Mirror the larger inset so a centered, full-width row still clears both edges.
        int reserved = landscape && horizontal == 0 ? 2 * Math.max(left, right) : left + right;
        return Math.max(1, displayWidth - reserved);
    }

    public int centerOffset(boolean landscape, int left, int right) {
        // Gravity centers in the inset frame and rounds down, so round the correction up.
        return landscape && horizontal == 0 ? (int) Math.ceil((right - left) / 2.0) : 0;
    }

    static OverlayPlacement fromPreference(String name) {
        try { return valueOf(name); }
        catch (IllegalArgumentException e) { return TOP; }
    }
}
