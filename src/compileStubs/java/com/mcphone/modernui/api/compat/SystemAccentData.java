package com.mcphone.modernui.api.compat;

public record SystemAccentData(
        boolean available,
        String platform,
        int accentColor,
        boolean lightMode
) {
    public static final SystemAccentData UNAVAILABLE = new SystemAccentData(
            false, "unknown", 0xFF7CA7F8, false
    );
}
