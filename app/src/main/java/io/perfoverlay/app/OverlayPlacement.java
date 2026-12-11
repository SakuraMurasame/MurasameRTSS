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

    static OverlayPlacement fromPreference(String name) {
        try { return valueOf(name); }
        catch (IllegalArgumentException e) { return TOP; }
    }
}
