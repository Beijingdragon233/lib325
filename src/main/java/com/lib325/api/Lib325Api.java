package com.lib325.api;

import com.lib325.os.OsMediaBridge;
import com.lib325.os.OsThemeDetector;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 325的神秘妙妙库（{@code lib325}）通用公共 API 入口。
 *
 * <p>任何 Minecraft 模组均可在不硬依赖本库的前提下软探测 {@code com.lib325.api.Lib325Api}，
 * 用于获取操作系统级桌面集成能力（系统强调色与深浅色模式探测、系统媒体会话桥接 SMTC/MPRIS 等）。</p>
 */
public final class Lib325Api {

    public static final String MOD_ID = "lib325";
    public static final int API_VERSION = 2;

    private static volatile OsThemeInfo cachedTheme;
    private static volatile MediaSessionInfo cachedMedia = MediaSessionInfo.UNAVAILABLE;

    private static final ExecutorService MEDIA_EXEC = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "lib325-media-bridge");
        t.setDaemon(true);
        return t;
    });

    private Lib325Api() {}

    /** 返回本库是否已加载就绪（始终为 {@code true}）。 */
    public static boolean isAvailable() {
        return true;
    }

    // ===== 操作系统主题色与深浅色 =====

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

    // ===== 系统媒体会话桥接（Windows SMTC / macOS / Linux MPRIS） =====

    /** 返回最近一次采样缓存的系统媒体播放会话（零阻塞，渲染线程可安全读取）。 */
    public static MediaSessionInfo currentMediaSession() {
        return cachedMedia;
    }

    /** 同步查询当前系统媒体会话（如 Spotify / Apple Music / 网易云 / 浏览器）并刷新缓存。 */
    public static MediaSessionInfo refreshMediaSession() {
        MediaSessionInfo info = OsMediaBridge.queryNow();
        cachedMedia = info;
        return info;
    }

    /** 在独立守护线程异步刷新当前系统媒体会话。 */
    public static void refreshMediaSessionAsync() {
        MEDIA_EXEC.submit(Lib325Api::refreshMediaSession);
    }

    /** 同步向系统当前媒体会话发送控制指令（播放 / 暂停 / 切换 / 上一首 / 下一首 / 停止）。 */
    public static boolean sendMediaAction(MediaControlAction action) {
        boolean ok = OsMediaBridge.sendAction(action);
        if (ok) refreshMediaSessionAsync();
        return ok;
    }

    /** 异步向系统当前媒体会话发送控制指令。 */
    public static void sendMediaActionAsync(MediaControlAction action) {
        MEDIA_EXEC.submit(() -> sendMediaAction(action));
    }

    /** 同步跳转系统当前媒体会话播放进度（毫秒）。 */
    public static boolean seekMediaSession(long positionMs) {
        boolean ok = OsMediaBridge.seekTo(positionMs);
        if (ok) refreshMediaSessionAsync();
        return ok;
    }

    /** 异步跳转系统当前媒体会话播放进度（毫秒）。 */
    public static void seekMediaSessionAsync(long positionMs) {
        MEDIA_EXEC.submit(() -> seekMediaSession(positionMs));
    }

    /** 关闭并释放常驻媒体桥接工作进程。 */
    public static void shutdownMediaBridge() {
        OsMediaBridge.shutdown();
    }
}
