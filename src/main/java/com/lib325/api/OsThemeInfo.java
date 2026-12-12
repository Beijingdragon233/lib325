package com.lib325.api;

/**
 * 操作系统主题与强调色快照（供任意模组通过 {@link Lib325Api} 读取）。
 */
public record OsThemeInfo(
        /** 是否成功从操作系统读取到配色信息 */
        boolean available,
        /** 平台标识（windows / macos / linux / unknown） */
        String platform,
        /** 系统强调色（ARGB 0xFFRRGGBB） */
        int accentColor,
        /** 系统当前是否为浅色模式 */
        boolean lightMode
) {
    public static final OsThemeInfo UNAVAILABLE = new OsThemeInfo(false, "unknown", 0xFF7CA7F8, false);

    public String accentHex() {
        return String.format("#%06X", accentColor & 0x00FFFFFF);
    }
}
