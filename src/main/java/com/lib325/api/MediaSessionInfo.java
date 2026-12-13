package com.lib325.api;

/**
 * 操作系统当前媒体播放会话只读快照（Windows SMTC / macOS Music &amp; Spotify / Linux MPRIS）。
 */
public record MediaSessionInfo(
        boolean available,
        String platform,
        String sourceAppId,
        PlaybackStatus status,
        String title,
        String artist,
        String album,
        long positionMs,
        long durationMs,
        byte[] thumbnailBytes,
        long capturedAtMs
) {
    public enum PlaybackStatus {
        UNKNOWN, CLOSED, OPENED, CHANGING, STOPPED, PLAYING, PAUSED
    }

    public static final MediaSessionInfo UNAVAILABLE = new MediaSessionInfo(
            false, "unknown", "", PlaybackStatus.CLOSED, "", "", "", 0L, 0L, new byte[0], 0L);

    public MediaSessionInfo {
        platform = platform == null ? "unknown" : platform;
        sourceAppId = sourceAppId == null ? "" : sourceAppId.trim();
        status = status == null ? PlaybackStatus.UNKNOWN : status;
        title = title == null ? "" : title.trim();
        artist = artist == null ? "" : artist.trim();
        album = album == null ? "" : album.trim();
        positionMs = Math.max(0L, positionMs);
        durationMs = Math.max(0L, durationMs);
        thumbnailBytes = thumbnailBytes == null ? new byte[0] : thumbnailBytes;
        capturedAtMs = Math.max(0L, capturedAtMs);
    }

    public boolean isPlaying() {
        return available && status == PlaybackStatus.PLAYING;
    }

    public boolean hasTrack() {
        return available && (!title.isEmpty() || !artist.isEmpty());
    }

    public boolean hasThumbnail() {
        return thumbnailBytes.length > 0;
    }

    /**
     * 估算当前实时播放进度（毫秒）：播放中自动叠加距上次采样的时间差并钳位至总时长，
     * 供 UI 进度条 60fps 平滑推进，无需高频轮询系统接口。
     */
    public long estimatedPositionMs() {
        if (!available) return 0L;
        if (status != PlaybackStatus.PLAYING || capturedAtMs <= 0L) {
            return durationMs > 0L ? Math.min(positionMs, durationMs) : positionMs;
        }
        long elapsed = Math.max(0L, System.currentTimeMillis() - capturedAtMs);
        long est = positionMs + elapsed;
        return durationMs > 0L ? Math.min(est, durationMs) : est;
    }
}
