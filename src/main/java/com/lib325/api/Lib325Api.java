package com.lib325.api;

import com.lib325.os.OsThemeDetector;

/**
 * 325的神秘妙妙库（{@code lib325}）通用公共 API 入口。
 *
 * <p>任何 Minecraft 模组均可在不硬依赖本库的前提下软探测 {@code com.lib325.api.Lib325Api}，
 * 用于获取操作系统级桌面集成能力（当前已提供只读系统强调色与深浅色模式探测，后续可持续扩展）。</p>
 */
public final class Lib325Api {

    public static final String MOD_ID = "lib325";
    public static final int API_VERSION = 1;

    private static volatile OsThemeInfo cachedTheme;

    private Lib325Api() {}

    /** 返回本库是否已加载就绪（始终为 {@code true}）。 */
    public static boolean isAvailable() {
        return true;
    }

    /** 立即实时探测当前操作系统强调色与深浅色模式（不读写缓存）。 */
    public static OsThemeInfo detectOsTheme() {
        return OsThemeDetector.detectNow();
    }

    /** 获取已缓存的操作系统主题快照；首次调用时自动探测。 */
    public static OsThemeInfo currentOsTheme() {
        OsThemeInfo snap = cachedTheme;
        if (snap == null) {
            snap = refreshOsTheme();
        }
        return snap;
    }

    /** 重新从操作系统读取主题快照并刷新缓存。 */
    public static OsThemeInfo refreshOsTheme() {
        OsThemeInfo detected = OsThemeDetector.detectNow();
        cachedTheme = detected;
        return detected;
    }

    /** 在后台守护线程异步刷新操作系统主题缓存（避免阻塞渲染线程）。 */
    public static void refreshOsThemeAsync() {
        Thread t = new Thread(Lib325Api::refreshOsTheme, "lib325-ostheme");
        t.setDaemon(true);
        t.start();
    }
}
