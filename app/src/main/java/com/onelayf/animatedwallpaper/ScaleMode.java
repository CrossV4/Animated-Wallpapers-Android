package com.onelayf.animatedwallpaper;

/**
 * Video scaling modes supported by both the live wallpaper engine and preview.
 */
public enum ScaleMode {
    FILL("fill"),
    FIT("fit"),
    STRETCH("stretch"),
    ORIGINAL("original");

    private final String key;

    ScaleMode(String key) {
        this.key = key;
    }

    public String getKey() {
        return key;
    }

    public static ScaleMode fromKey(String key) {
        if (key == null) {
            return FILL;
        }
        for (ScaleMode mode : values()) {
            if (mode.key.equalsIgnoreCase(key)) {
                return mode;
            }
        }
        return FILL;
    }
}
