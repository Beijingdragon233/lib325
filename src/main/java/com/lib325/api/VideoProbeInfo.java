package com.lib325.api;

/**
 * 操作系统原生视频探测器返回的基础元数据。
 */
public record VideoProbeInfo(
        boolean valid,
        int width,
        int height,
        long durationMs,
        double fps,
        String videoCodec,
        String audioCodec,
        boolean hasAudio
) {
    public static final VideoProbeInfo UNAVAILABLE = new VideoProbeInfo(false, 0, 0, 0L, 0.0, "", "", false);

    public VideoProbeInfo {
        width = Math.max(0, width);
        height = Math.max(0, height);
        durationMs = Math.max(0L, durationMs);
        fps = Double.isFinite(fps) && fps > 0 ? fps : 0.0;
        videoCodec = videoCodec == null ? "" : videoCodec;
        audioCodec = audioCodec == null ? "" : audioCodec;
    }
}
