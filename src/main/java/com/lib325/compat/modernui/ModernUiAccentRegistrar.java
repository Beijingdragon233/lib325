package com.lib325.compat.modernui;

import com.mcphone.modernui.api.compat.SystemAccentBridge;

/**
 * 隔离持有 {@code mcphone-modern-ui} API 引用的注册器类，确保未安装现代化 UI 时不触发类加载失败。
 */
public final class ModernUiAccentRegistrar {

    private ModernUiAccentRegistrar() {}

    public static void register() {
        SystemAccentBridge.registerProvider(new ModernUiAccentProvider());
        SystemAccentBridge.refreshAsync();
    }
}
