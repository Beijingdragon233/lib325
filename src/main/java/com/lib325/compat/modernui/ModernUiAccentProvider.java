package com.lib325.compat.modernui;

import com.lib325.api.Lib325Api;
import com.lib325.api.OsThemeInfo;
import com.mcphone.modernui.api.compat.SystemAccentData;
import com.mcphone.modernui.api.compat.SystemAccentProvider;

/**
 * 将 {@link Lib325Api} 的操作系统主题探测能力桥接到 MCphone 现代化UI 的 {@link SystemAccentProvider} SPI。
 */
public final class ModernUiAccentProvider implements SystemAccentProvider {

    public static final String PROVIDER_ID = "lib325:os_accent";

    public ModernUiAccentProvider() {}

    @Override
    public SystemAccentData detect() {
        OsThemeInfo info = Lib325Api.refreshOsTheme();
        if (!info.available()) {
            return SystemAccentData.UNAVAILABLE;
        }
        return new SystemAccentData(true, info.platform(), info.accentColor(), info.lightMode());
    }

    @Override
    public String id() {
        return PROVIDER_ID;
    }

    @Override
    public int priority() {
        return 100;
    }
}
