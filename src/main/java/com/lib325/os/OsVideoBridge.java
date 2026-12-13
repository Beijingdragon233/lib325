package com.lib325.os;

import com.lib325.api.VideoProbeInfo;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

/**
 * 跨平台系统原生视频桥（视频探测、任意时间点抽帧、音轨提取、以及安装 {@code ffmpeg} 时的实时 RGBA 帧流）：
 * <ul>
 *   <li><b>Windows 10/11</b>：使用系统 WinRT {@code Windows.Media.Editing.MediaComposition} +
 *       {@code MediaClip} 常驻隐藏工作进程，无需安装 ffmpeg 即可直接探测 MP4/MOV/WMV/MKV(H.264/HEVC/VP9/AV1)
 *       的宽高、时长、帧率、编码，并抽取任意毫秒时间戳的帧；音轨提取复用 {@link OsAudioBridge}；
 *       若系统 PATH 存在 {@code ffmpeg}/{@code ffprobe}，则额外支持高速实时逐帧 RGBA 管道流。</li>
 *   <li><b>macOS / Linux</b>：优先使用 {@code ffprobe} / {@code ffmpeg} 进行视频探测、抽帧与实时 RGBA 帧流。</li>
 * </ul>
 */
public final class OsVideoBridge {

    private static final int MAX_INPUT_BYTES = 128 * 1024 * 1024;
    private static final long CLI_TIMEOUT_MS = 12_000L;

    private static final Object WIN_LOCK = new Object();
    private static volatile Process winWorker;
    private static volatile BufferedWriter winStdin;
    private static volatile BufferedReader winStdout;
    private static volatile boolean shutdownHookRegistered;

    private static volatile Boolean ffmpegAvailable;

    /**
     * Windows WinRT MediaComposition 常驻视频脚本（UTF-8 行协议）：
     *   输入：PROBE|<pathB64>
     *         FRAME|<pathB64>|<timeMs>|<maxW>|<outPathB64>
     *         QUIT
     *   输出：PROBE_OK|<w>|<h>|<durMs>|<fpsNum>|<fpsDen>|<subtype>|<hasAudio>
     *         FRAME_OK
     *         ERR|<reason>
     */
    private static final String WINDOWS_VIDEO_SCRIPT = String.join("\n",
            "$OutputEncoding = [System.Text.Encoding]::UTF8",
            "[Console]::InputEncoding = [System.Text.Encoding]::UTF8",
            "[Console]::OutputEncoding = [System.Text.Encoding]::UTF8",
            "Add-Type -AssemblyName System.Runtime.WindowsRuntime | Out-Null",
            "$asTaskGeneric = ([System.WindowsRuntimeSystemExtensions].GetMethods() | Where-Object { $_.Name -eq 'AsTask' -and $_.GetParameters().Count -eq 1 -and $_.GetParameters()[0].ParameterType.Name -eq 'IAsyncOperation`1' })[0]",
            "function Await-Op($op, $resType) {",
            "  $m = $asTaskGeneric.MakeGenericMethod($resType)",
            "  $t = $m.Invoke($null, @($op))",
            "  if (-not $t.Wait(10000)) { throw 'timeout' }",
            "  return $t.Result",
            "}",
            "[void][Windows.Media.Editing.MediaClip, Windows.Media.Editing, ContentType=WindowsRuntime]",
            "[void][Windows.Media.Editing.MediaComposition, Windows.Media.Editing, ContentType=WindowsRuntime]",
            "[void][Windows.Media.Editing.VideoFramePrecision, Windows.Media.Editing, ContentType=WindowsRuntime]",
            "[void][Windows.Graphics.Imaging.ImageStream, Windows.Graphics.Imaging, ContentType=WindowsRuntime]",
            "[void][Windows.Storage.StorageFile, Windows.Storage, ContentType=WindowsRuntime]",
            "[void][Windows.Storage.Streams.DataReader, Windows.Storage.Streams, ContentType=WindowsRuntime]",
            "$addClipMethod = [System.Collections.Generic.ICollection[Windows.Media.Editing.MediaClip]].GetMethod('Add')",
            "[Console]::Out.WriteLine('READY')",
            "[Console]::Out.Flush()",
            "while (($line = [Console]::In.ReadLine()) -ne $null) {",
            "  if ($line -eq 'QUIT') { break }",
            "  $parts = $line.Split('|')",
            "  $cmd = $parts[0]",
            "  try {",
            "    if ($cmd -eq 'PROBE' -and $parts.Length -ge 2) {",
            "      $p = [System.Text.Encoding]::UTF8.GetString([Convert]::FromBase64String($parts[1]))",
            "      $sf = Await-Op ([Windows.Storage.StorageFile]::GetFileFromPathAsync($p)) ([Windows.Storage.StorageFile])",
            "      $clip = Await-Op ([Windows.Media.Editing.MediaClip]::CreateFromFileAsync($sf)) ([Windows.Media.Editing.MediaClip])",
            "      $vp = $clip.GetVideoEncodingProperties()",
            "      $w = if ($vp) { [int]$vp.Width } else { 0 }",
            "      $h = if ($vp) { [int]$vp.Height } else { 0 }",
            "      $durMs = [long]$clip.OriginalDuration.TotalMilliseconds",
            "      $fpsNum = if ($vp -and $vp.FrameRate) { [long]$vp.FrameRate.Numerator } else { 0 }",
            "      $fpsDen = if ($vp -and $vp.FrameRate) { [long]$vp.FrameRate.Denominator } else { 1 }",
            "      $sub = if ($vp) { '' + $vp.Subtype } else { '' }",
            "      $hasAud = if ($clip.EmbeddedAudioTracks -and $clip.EmbeddedAudioTracks.Count -gt 0) { '1' } else { '0' }",
            "      [Console]::Out.WriteLine(('PROBE_OK|' + $w + '|' + $h + '|' + $durMs + '|' + $fpsNum + '|' + $fpsDen + '|' + $sub + '|' + $hasAud))",
            "    } elseif ($cmd -eq 'FRAME' -and $parts.Length -ge 5) {",
            "      $p = [System.Text.Encoding]::UTF8.GetString([Convert]::FromBase64String($parts[1]))",
            "      $tMs = [long]$parts[2]",
            "      $maxW = [int]$parts[3]",
            "      $outP = [System.Text.Encoding]::UTF8.GetString([Convert]::FromBase64String($parts[4]))",
            "      $sf = Await-Op ([Windows.Storage.StorageFile]::GetFileFromPathAsync($p)) ([Windows.Storage.StorageFile])",
            "      $clip = Await-Op ([Windows.Media.Editing.MediaClip]::CreateFromFileAsync($sf)) ([Windows.Media.Editing.MediaClip])",
            "      $durMs = [long]$clip.OriginalDuration.TotalMilliseconds",
            "      if ($tMs -lt 0) { $tMs = 0 }",
            "      if ($durMs -gt 10 -and $tMs -ge $durMs) { $tMs = $durMs - 10 }",
            "      $comp = New-Object Windows.Media.Editing.MediaComposition",
            "      $addClipMethod.Invoke($comp.Clips, @($clip)) | Out-Null",
            "      $reqW = if ($maxW -gt 0) { $maxW } else { 0 }",
            "      $thumb = Await-Op ($comp.GetThumbnailAsync([TimeSpan]::FromMilliseconds($tMs), $reqW, 0, [Windows.Media.Editing.VideoFramePrecision]::NearestFrame)) ([Windows.Graphics.Imaging.ImageStream])",
            "      try {",
            "        $sz = [uint32]$thumb.Size",
            "        if ($sz -le 8) { throw 'empty' }",
            "        $dr = New-Object Windows.Storage.Streams.DataReader($thumb.GetInputStreamAt(0))",
            "        Await-Op ($dr.LoadAsync($sz)) ([uint32]) | Out-Null",
            "        $buf = New-Object byte[] $sz",
            "        $dr.ReadBytes($buf)",
            "        $dr.Dispose()",
            "        [System.IO.File]::WriteAllBytes($outP, $buf)",
            "      } finally { $thumb.Dispose() }",
            "      [Console]::Out.WriteLine('FRAME_OK')",
            "    } else {",
            "      [Console]::Out.WriteLine('ERR|bad_cmd')",
            "    }",
            "  } catch {",
            "    [Console]::Out.WriteLine('ERR|video')",
            "  }",
            "  [Console]::Out.Flush()",
            "}"
    );

    private OsVideoBridge() {}

    /** 探测本地视频文件基础元数据（宽高、时长、帧率、编码、是否含音轨）。 */
    public static VideoProbeInfo probe(Path videoFile) {
        if (videoFile == null || !Files.isRegularFile(videoFile)) return VideoProbeInfo.UNAVAILABLE;
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        if (os.contains("win")) {
            VideoProbeInfo win = probeWindows(videoFile);
            if (win.valid()) return win;
        }
        VideoProbeInfo ff = probeWithFfprobe(videoFile.toAbsolutePath().toString());
        return ff.valid() ? ff : VideoProbeInfo.UNAVAILABLE;
    }

    /** 探测内存视频字节的基础元数据。 */
    public static VideoProbeInfo probe(byte[] rawBytes, String hintExt) {
        if (rawBytes == null || rawBytes.length < 16 || rawBytes.length > MAX_INPUT_BYTES) {
            return VideoProbeInfo.UNAVAILABLE;
        }
        Path tmp = null;
        try {
            tmp = Files.createTempFile("lib325-vid-in-", normalizeVideoExt(hintExt));
            Files.write(tmp, rawBytes);
            return probe(tmp);
        } catch (IOException ignored) {
            return VideoProbeInfo.UNAVAILABLE;
        } finally {
            deleteQuietly(tmp);
        }
    }

    /** 抽取本地视频在指定时间点（毫秒）的画面并编码为标准 PNG 字节。 */
    public static byte[] extractFramePng(Path videoFile, long timeMs, int maxWidth) {
        if (videoFile == null || !Files.isRegularFile(videoFile)) return null;
        long clampedMs = Math.max(0L, timeMs);
        int clampedW = maxWidth <= 0 ? 0 : Math.min(maxWidth, 4096);
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        if (os.contains("win")) {
            byte[] png = extractFrameWindows(videoFile, clampedMs, clampedW);
            if (png != null) return png;
        }
        return extractFrameWithFfmpeg(videoFile.toAbsolutePath().toString(), clampedMs, clampedW);
    }

    /** 抽取内存视频字节在指定时间点（毫秒）的画面并编码为标准 PNG 字节。 */
    public static byte[] extractFramePng(byte[] rawBytes, String hintExt, long timeMs, int maxWidth) {
        if (rawBytes == null || rawBytes.length < 16 || rawBytes.length > MAX_INPUT_BYTES) {
            return null;
        }
        Path tmp = null;
        try {
            tmp = Files.createTempFile("lib325-vid-in-", normalizeVideoExt(hintExt));
            Files.write(tmp, rawBytes);
            return extractFramePng(tmp, timeMs, maxWidth);
        } catch (IOException ignored) {
            return null;
        } finally {
            deleteQuietly(tmp);
        }
    }

    /** 检查本机 PATH 是否存在可用的 {@code ffmpeg}（结果缓存）。 */
    public static boolean hasFfmpeg() {
        Boolean cached = ffmpegAvailable;
        if (cached != null) return cached;
        boolean ok = false;
        Process p = null;
        try {
            ProcessBuilder pb = new ProcessBuilder("ffmpeg", "-version");
            pb.redirectErrorStream(true);
            p = pb.start();
            p.getInputStream().close();
            ok = p.waitFor(3000, TimeUnit.MILLISECONDS) && p.exitValue() == 0;
        } catch (Exception ignored) {
            if (p != null) p.destroyForcibly();
        }
        ffmpegAvailable = ok;
        return ok;
    }

    /**
     * 启动一个 {@code ffmpeg} 实时原始 RGBA32 逐帧解码管道进程（每帧固定输出 {@code width * height * 4} 字节），
     * 供上层视频播放器实现高帧率音画同步渲染。未安装 {@code ffmpeg} 时返回 {@code null}。
     */
    public static Process openRgbaFramePipe(String sourcePathOrUrl, int width, int height, double fps, long startMs) {
        if (sourcePathOrUrl == null || sourcePathOrUrl.isBlank() || width <= 0 || height <= 0) {
            return null;
        }
        if (!hasFfmpeg()) return null;
        int w = Math.min(width, 2048);
        int h = Math.min(height, 2048);
        double clampedFps = Double.isFinite(fps) && fps > 0 ? Math.min(60.0, Math.max(1.0, fps)) : 24.0;
        List<String> cmd = new ArrayList<>();
        cmd.add("ffmpeg");
        cmd.add("-loglevel");
        cmd.add("error");
        if (startMs > 0) {
            cmd.add("-ss");
            cmd.add(String.format(Locale.ROOT, "%.3f", startMs / 1000.0));
        }
        cmd.add("-i");
        cmd.add(sourcePathOrUrl);
        cmd.add("-an");
        cmd.add("-vf");
        cmd.add(String.format(Locale.ROOT, "fps=%.3f,scale=%d:%d:flags=bilinear", clampedFps, w, h));
        cmd.add("-pix_fmt");
        cmd.add("rgba");
        cmd.add("-f");
        cmd.add("rawvideo");
        cmd.add("pipe:1");
        try {
            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.redirectError(ProcessBuilder.Redirect.DISCARD);
            return pb.start();
        } catch (IOException ignored) {
            return null;
        }
    }

    /** 关闭并释放常驻视频工作进程。 */
    public static void shutdown() {
        synchronized (WIN_LOCK) {
            if (winStdin != null) {
                try {
                    winStdin.write("QUIT\n");
                    winStdin.flush();
                } catch (IOException ignored) {}
            }
            if (winWorker != null) {
                winWorker.destroyForcibly();
            }
            winWorker = null;
            winStdin = null;
            winStdout = null;
        }
    }

    // ===== Windows WinRT MediaComposition =====

    private static VideoProbeInfo probeWindows(Path videoFile) {
        String pB64 = Base64.getEncoder().encodeToString(
                videoFile.toAbsolutePath().toString().getBytes(StandardCharsets.UTF_8));
        String resp = sendWindowsRaw("PROBE|" + pB64);
        return parseWindowsProbeLine(resp);
    }

    /** 解析 Windows 视频探测响应行（供单测直接覆盖）。 */
    public static VideoProbeInfo parseWindowsProbeLine(String line) {
        if (line == null || !line.startsWith("PROBE_OK|")) return VideoProbeInfo.UNAVAILABLE;
        String[] p = line.split("\\|", -1);
        if (p.length < 8) return VideoProbeInfo.UNAVAILABLE;
        try {
            int w = Integer.parseInt(p[1].trim());
            int h = Integer.parseInt(p[2].trim());
            long durMs = Long.parseLong(p[3].trim());
            long fpsNum = Long.parseLong(p[4].trim());
            long fpsDen = Long.parseLong(p[5].trim());
            double fps = (fpsNum > 0 && fpsDen > 0) ? ((double) fpsNum / (double) fpsDen) : 0.0;
            String subtype = p[6].trim();
            boolean hasAud = "1".equals(p[7].trim());
            if (w <= 0 || h <= 0) return VideoProbeInfo.UNAVAILABLE;
            return new VideoProbeInfo(true, w, h, durMs, fps, subtype, hasAud ? "native" : "", hasAud);
        } catch (NumberFormatException ignored) {
            return VideoProbeInfo.UNAVAILABLE;
        }
    }

    private static byte[] extractFrameWindows(Path videoFile, long timeMs, int maxWidth) {
        Path outFile = null;
        try {
            outFile = Files.createTempFile("lib325-vid-frame-", ".img");
            String pB64 = Base64.getEncoder().encodeToString(
                    videoFile.toAbsolutePath().toString().getBytes(StandardCharsets.UTF_8));
            String outB64 = Base64.getEncoder().encodeToString(
                    outFile.toAbsolutePath().toString().getBytes(StandardCharsets.UTF_8));
            String resp = sendWindowsRaw("FRAME|" + pB64 + "|" + timeMs + "|" + maxWidth + "|" + outB64);
            if (!"FRAME_OK".equals(resp)) return null;
            byte[] rawFrame = Files.readAllBytes(outFile);
            if (rawFrame.length <= 8) return null;
            if (OsImageBridge.isPng(rawFrame)) return rawFrame;
            // WinRT GetThumbnailAsync 通常输出 JPEG，用 ImageIO 在 1ms 内无损封装为 PNG
            BufferedImage img = ImageIO.read(new ByteArrayInputStream(rawFrame));
            if (img == null) return null;
            ByteArrayOutputStream baos = new ByteArrayOutputStream(Math.max(4096, rawFrame.length));
            if (!ImageIO.write(img, "png", baos)) return null;
            byte[] png = baos.toByteArray();
            return OsImageBridge.isPng(png) ? png : null;
        } catch (IOException ignored) {
            return null;
        } finally {
            deleteQuietly(outFile);
        }
    }

    private static String sendWindowsRaw(String line) {
        synchronized (WIN_LOCK) {
            try {
                ensureWindowsWorker();
                if (winStdin == null || winStdout == null) return null;
                winStdin.write(line);
                winStdin.newLine();
                winStdin.flush();
                return winStdout.readLine();
            } catch (Exception e) {
                shutdown();
                return null;
            }
        }
    }

    private static void ensureWindowsWorker() throws IOException {
        if (winWorker != null && winWorker.isAlive()) return;
        shutdown();
        String encoded = Base64.getEncoder().encodeToString(
                WINDOWS_VIDEO_SCRIPT.getBytes(StandardCharsets.UTF_16LE));
        ProcessBuilder pb = new ProcessBuilder(
                "powershell.exe",
                "-NoProfile",
                "-NonInteractive",
                "-WindowStyle", "Hidden",
                "-EncodedCommand", encoded);
        pb.redirectErrorStream(false);
        Process p = pb.start();
        BufferedWriter in = new BufferedWriter(new OutputStreamWriter(p.getOutputStream(), StandardCharsets.UTF_8));
        BufferedReader out = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8));
        String ready = out.readLine();
        if (!"READY".equals(ready)) {
            p.destroyForcibly();
            throw new IOException("Windows video worker failed to start: " + ready);
        }
        winWorker = p;
        winStdin = in;
        winStdout = out;
        if (!shutdownHookRegistered) {
            shutdownHookRegistered = true;
            Runtime.getRuntime().addShutdownHook(new Thread(OsVideoBridge::shutdown, "lib325-video-shutdown"));
        }
    }

    // ===== ffprobe / ffmpeg 跨平台路径 =====

    private static VideoProbeInfo probeWithFfprobe(String source) {
        Process p = null;
        try {
            ProcessBuilder pb = new ProcessBuilder(
                    "ffprobe", "-v", "error",
                    "-show_entries", "stream=codec_type,codec_name,width,height,r_frame_rate:format=duration",
                    "-of", "default=noprint_wrappers=1",
                    source);
            pb.redirectErrorStream(true);
            p = pb.start();
            String output = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            if (!p.waitFor(CLI_TIMEOUT_MS, TimeUnit.MILLISECONDS) || p.exitValue() != 0) {
                p.destroyForcibly();
                return VideoProbeInfo.UNAVAILABLE;
            }
            return parseFfprobeOutput(output);
        } catch (Exception ignored) {
            if (p != null) p.destroyForcibly();
            return VideoProbeInfo.UNAVAILABLE;
        }
    }

    /** 解析 ffprobe 默认键值对输出（供单测覆盖）。 */
    public static VideoProbeInfo parseFfprobeOutput(String output) {
        if (output == null || output.isBlank()) return VideoProbeInfo.UNAVAILABLE;
        int width = 0, height = 0;
        double fps = 0.0;
        long durMs = 0L;
        String vCodec = "";
        String aCodec = "";
        boolean hasAudio = false;

        String curType = "";
        String curCodec = "";
        for (String rawLine : output.split("\r?\n")) {
            int eq = rawLine.indexOf('=');
            if (eq <= 0) continue;
            String k = rawLine.substring(0, eq).trim();
            String v = rawLine.substring(eq + 1).trim();
            switch (k) {
                case "codec_name" -> curCodec = v;
                case "codec_type" -> {
                    curType = v;
                    if ("video".equals(curType) && vCodec.isEmpty()) vCodec = curCodec;
                    if ("audio".equals(curType)) {
                        hasAudio = true;
                        if (aCodec.isEmpty()) aCodec = curCodec;
                    }
                }
                case "width" -> {
                    if (width == 0) width = parseIntSafe(v);
                }
                case "height" -> {
                    if (height == 0) height = parseIntSafe(v);
                }
                case "r_frame_rate" -> {
                    if (fps == 0.0 && "video".equals(curType)) fps = parseRatio(v);
                }
                case "duration" -> {
                    try {
                        double sec = Double.parseDouble(v);
                        if (Double.isFinite(sec) && sec > 0) durMs = Math.round(sec * 1000.0);
                    } catch (NumberFormatException ignored) {}
                }
                default -> {}
            }
        }
        if (width <= 0 || height <= 0) return VideoProbeInfo.UNAVAILABLE;
        return new VideoProbeInfo(true, width, height, durMs, fps, vCodec, aCodec, hasAudio);
    }

    private static byte[] extractFrameWithFfmpeg(String source, long timeMs, int maxWidth) {
        if (!hasFfmpeg()) return null;
        Process p = null;
        try {
            List<String> cmd = new ArrayList<>();
            cmd.add("ffmpeg");
            cmd.add("-loglevel");
            cmd.add("error");
            if (timeMs > 0) {
                cmd.add("-ss");
                cmd.add(String.format(Locale.ROOT, "%.3f", timeMs / 1000.0));
            }
            cmd.add("-i");
            cmd.add(source);
            cmd.add("-frames:v");
            cmd.add("1");
            if (maxWidth > 0) {
                cmd.add("-vf");
                cmd.add("scale='min(" + maxWidth + ",iw)':-2");
            }
            cmd.add("-f");
            cmd.add("image2pipe");
            cmd.add("-vcodec");
            cmd.add("png");
            cmd.add("pipe:1");
            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.redirectError(ProcessBuilder.Redirect.DISCARD);
            p = pb.start();
            byte[] png = p.getInputStream().readAllBytes();
            if (!p.waitFor(CLI_TIMEOUT_MS, TimeUnit.MILLISECONDS) || p.exitValue() != 0) {
                p.destroyForcibly();
                return null;
            }
            return OsImageBridge.isPng(png) ? png : null;
        } catch (Exception ignored) {
            if (p != null) p.destroyForcibly();
            return null;
        }
    }

    private static int parseIntSafe(String s) {
        try { return Integer.parseInt(s); } catch (NumberFormatException e) { return 0; }
    }

    private static double parseRatio(String s) {
        int slash = s.indexOf('/');
        try {
            if (slash > 0) {
                double n = Double.parseDouble(s.substring(0, slash));
                double d = Double.parseDouble(s.substring(slash + 1));
                return d > 0 ? n / d : 0.0;
            }
            return Double.parseDouble(s);
        } catch (NumberFormatException e) {
            return 0.0;
        }
    }

    private static String normalizeVideoExt(String hintExt) {
        if (hintExt != null && !hintExt.isBlank()) {
            String clean = hintExt.trim().toLowerCase(Locale.ROOT);
            int dot = clean.lastIndexOf('.');
            if (dot >= 0) clean = clean.substring(dot + 1);
            if (clean.matches("[a-z0-9]{2,6}")) return "." + clean;
        }
        return ".mp4";
    }

    private static void deleteQuietly(Path p) {
        if (p == null) return;
        try { Files.deleteIfExists(p); } catch (IOException ignored) {}
    }
}
