package com.lib325.api;

import com.lib325.os.OsAudioBridge;
import com.lib325.os.OsImageBridge;
import com.lib325.os.OsMediaBridge;
import com.lib325.os.OsThemeDetector;
import com.lib325.os.OsVideoBridge;

import java.nio.file.Path;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 325的神秘妙妙库（{@code lib325}）通用公共 API 入口。
 *
 * <p>任何 Minecraft 模组均可在不硬依赖本库的前提下软探测 {@code com.lib325.api.Lib325Api}，
 * 用于获取操作系统级桌面集成能力（系统强调色与深浅色模式探测、系统媒体会话桥接 SMTC/MPRIS、
 * 系统原生图片/音频/视频解码桥 HEIC/WebP/AVIF/Media Foundation/FFmpeg 等）。</p>
 */
public final class Lib325Api {

    public static final String MOD_ID = "lib325";
    public static final int API_VERSION = 4;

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

    // ===== 系统原生图片解码（HEIC / HEIF / WebP / AVIF / JXL → PNG） =====

    /**
     * 使用操作系统原生图像编解码器将任意格式图片字节（如 HEIC/HEIF、WebP、AVIF、JXL）解码为标准 PNG 字节。
     *
     * @param rawBytes 原始图片字节
     * @return 标准 PNG 字节数组；解码失败或系统不支持该格式时返回 {@code null}
     */
    public static byte[] decodeImageToPng(byte[] rawBytes) {
        return OsImageBridge.decodeToPng(rawBytes, 0);
    }

    /**
     * 使用操作系统原生图像编解码器将任意格式图片字节解码为标准 PNG 字节，并按比例限制最大边长（仅缩小、不放大）。
     *
     * @param rawBytes     原始图片字节
     * @param maxDimension 最大边长像素上限（{@code <= 0} 表示保持原尺寸）
     * @return 标准 PNG 字节数组；解码失败或系统不支持该格式时返回 {@code null}
     */
    public static byte[] decodeImageToPng(byte[] rawBytes, int maxDimension) {
        return OsImageBridge.decodeToPng(rawBytes, maxDimension);
    }

    /** 关闭并释放常驻图片解码工作进程。 */
    public static void shutdownImageBridge() {
        OsImageBridge.shutdown();
    }

    // ===== 系统原生音频解码（MPEG-2 MP3 / ALAC / WMA / AAC-HE / 视频音轨 → WAV） =====

    /** 使用操作系统原生音频解码器（Windows Media Foundation / macOS afconvert / ffmpeg）将音频字节转为 WAV。 */
    public static byte[] decodeAudioToWav(byte[] rawBytes, String hintExt) {
        return OsAudioBridge.decodeToWav(rawBytes, hintExt);
    }

    /** 使用操作系统原生音频解码器将本地音频或视频文件音轨转为 WAV。 */
    public static byte[] decodeAudioFileToWav(Path file) {
        return OsAudioBridge.decodeFileToWav(file);
    }

    /** 关闭并释放常驻音频解码工作进程。 */
    public static void shutdownAudioBridge() {
        OsAudioBridge.shutdown();
    }

    // ===== 系统原生视频探测 / 抽帧 / 实时 RGBA 帧流（WinRT MediaComposition / ffmpeg） =====

    /** 探测本地视频文件基础元数据（宽高、时长、帧率、编码、音轨）。 */
    public static VideoProbeInfo probeVideo(Path videoFile) {
        return OsVideoBridge.probe(videoFile);
    }

    /** 探测内存视频字节基础元数据。 */
    public static VideoProbeInfo probeVideo(byte[] rawBytes, String hintExt) {
        return OsVideoBridge.probe(rawBytes, hintExt);
    }

    /** 抽取本地视频在指定时间点（毫秒）的画面并编码为 PNG。 */
    public static byte[] extractVideoFramePng(Path videoFile, long timeMs, int maxWidth) {
        return OsVideoBridge.extractFramePng(videoFile, timeMs, maxWidth);
    }

    /** 抽取内存视频字节在指定时间点（毫秒）的画面并编码为 PNG。 */
    public static byte[] extractVideoFramePng(byte[] rawBytes, String hintExt, long timeMs, int maxWidth) {
        return OsVideoBridge.extractFramePng(rawBytes, hintExt, timeMs, maxWidth);
    }

    /** 提取本地视频文件的音轨为标准 16-bit PCM WAV。 */
    public static byte[] extractVideoAudioToWav(Path videoFile) {
        return OsAudioBridge.decodeFileToWav(videoFile);
    }

    /** 检查本机 PATH 是否安装了可用的 {@code ffmpeg}（用于高速实时视频流）。 */
    public static boolean hasSystemFfmpeg() {
        return OsVideoBridge.hasFfmpeg();
    }

    /** 打开基于系统 {@code ffmpeg} 的实时 RGBA32 逐帧管道；若未安装 ffmpeg 则返回 {@code null}。 */
    public static Process openVideoRgbaPipe(String sourcePathOrUrl, int width, int height, double fps, long startMs) {
        return OsVideoBridge.openRgbaFramePipe(sourcePathOrUrl, width, height, fps, startMs);
    }

    /** 关闭并释放常驻视频工作进程。 */
    public static void shutdownVideoBridge() {
        OsVideoBridge.shutdown();
    }

    /** 一键关闭并释放所有常驻系统桥接进程。 */
    public static void shutdownAllBridges() {
        OsMediaBridge.shutdown();
        OsImageBridge.shutdown();
        OsAudioBridge.shutdown();
        OsVideoBridge.shutdown();
    }
}
