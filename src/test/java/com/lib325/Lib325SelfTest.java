package com.lib325;

import com.lib325.api.Lib325Api;
import com.lib325.api.MediaSessionInfo;
import com.lib325.api.OsThemeInfo;
import com.lib325.api.VideoProbeInfo;
import com.lib325.compat.modernui.ModernUiAccentProvider;
import com.lib325.os.OsAudioBridge;
import com.lib325.os.OsImageBridge;
import com.lib325.os.OsMediaBridge;
import com.lib325.os.OsThemeDetector;
import com.lib325.os.OsVideoBridge;
import com.mcphone.modernui.api.compat.SystemAccentBridge;
import com.mcphone.modernui.api.compat.SystemAccentData;
import com.mcphone.modernui.api.compat.SystemAccentProvider;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Locale;
import java.util.ServiceLoader;

public final class Lib325SelfTest {

    public static void main(String[] args) {
        testPublicApiAndParsers();
        testModernUiAdapterAndSpi();
        testMediaBridgeParsersAndLiveQuery();
        testImageBridge();
        testAudioAndVideoBridges();
        System.out.println("Lib325SelfTest PASSED");
    }

    private static void testPublicApiAndParsers() {
        assertTrue(Lib325Api.isAvailable(), "Lib325Api.isAvailable() 应返回 true");
        assertTrue("lib325".equals(Lib325Api.MOD_ID), "MOD_ID 应为 lib325");

        Integer accent = OsThemeDetector.parseWindowsDwmAccentAbgr(
                "    AccentColor    REG_DWORD    0xffd47800\n");
        assertTrue(accent != null && accent == 0xFF0078D4,
                "Windows ABGR 转换应为 #0078D4，实际 " + accent);

        Integer colorization = OsThemeDetector.parseWindowsDwmColorizationArgb(
                "    ColorizationColor    REG_DWORD    0xc40078d4\n");
        assertTrue(colorization != null && colorization == 0xFF0078D4,
                "Windows ColorizationColor 应为 #0078D4");

        assertTrue(Boolean.TRUE.equals(OsThemeDetector.parseWindowsLightTheme(
                "    AppsUseLightTheme    REG_DWORD    0x1\n")), "0x1 应识别为浅色模式");
        assertTrue(Boolean.FALSE.equals(OsThemeDetector.parseWindowsLightTheme(
                "    AppsUseLightTheme    REG_DWORD    0x0\n")), "0x0 应识别为深色模式");

        assertTrue(OsThemeDetector.parseMacOsAccent("5") == 0xFFAF52DE, "macOS 5 应映射为紫色");
        assertTrue(OsThemeDetector.parseGnomeAccent("'teal'") == 0xFF2190A4, "GNOME teal 应映射为青色");

        OsThemeInfo live = Lib325Api.currentOsTheme();
        System.out.println("Lib325Api.currentOsTheme: available=" + live.available()
                + ", platform=" + live.platform()
                + ", accent=" + live.accentHex()
                + ", light=" + live.lightMode());
    }

    private static void testModernUiAdapterAndSpi() {
        SystemAccentBridge.clearStubProviders();
        Lib325Bootstrap.initClient();
        assertTrue(SystemAccentBridge.registeredStubProviders().size() == 1,
                "initClient 应向 SystemAccentBridge 注册 1 个提供者");
        assertTrue(ModernUiAccentProvider.PROVIDER_ID.equals(
                SystemAccentBridge.registeredStubProviders().get(0).id()),
                "注册的提供者 ID 应为 lib325:os_accent");

        boolean foundSpi = false;
        for (SystemAccentProvider p : ServiceLoader.load(SystemAccentProvider.class)) {
            if (ModernUiAccentProvider.PROVIDER_ID.equals(p.id())) {
                foundSpi = true;
                SystemAccentData data = p.detect();
                assertTrue(data != null, "SPI detect 不应返回 null");
            }
        }
        assertTrue(foundSpi, "META-INF/services 应能通过 ServiceLoader 发现 ModernUiAccentProvider");
    }

    private static void testMediaBridgeParsersAndLiveQuery() {
        assertTrue(Lib325Api.API_VERSION >= 2, "API_VERSION 应升级至 >= 2");
        String b64App = java.util.Base64.getEncoder().encodeToString("Spotify.exe".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        String b64Title = java.util.Base64.getEncoder().encodeToString("夜曲".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        String b64Artist = java.util.Base64.getEncoder().encodeToString("周杰伦".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        String b64Album = java.util.Base64.getEncoder().encodeToString("十一月的萧邦".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        String b64Thumb = java.util.Base64.getEncoder().encodeToString(new byte[]{1, 2, 3, 4});

        long now = System.currentTimeMillis();
        MediaSessionInfo parsed = OsMediaBridge.parseWindowsQueryLine(
                "OK|" + b64App + "|Playing|" + b64Title + "|" + b64Artist + "|" + b64Album + "|12000|226000|" + b64Thumb,
                now - 500L);
        assertTrue(parsed.available() && parsed.isPlaying(), "Windows SMTC 应识别 PLAYING 状态");
        assertTrue("Spotify.exe".equals(parsed.sourceAppId()), "sourceAppId 解析正确");
        assertTrue("夜曲".equals(parsed.title()) && "周杰伦".equals(parsed.artist()) && "十一月的萧邦".equals(parsed.album()),
                "SMTC UTF-8 曲目元数据解析正确");
        assertTrue(parsed.hasThumbnail() && parsed.thumbnailBytes().length == 4, "SMTC 封面缩略图解析正确");
        assertTrue(parsed.estimatedPositionMs() >= 12000L && parsed.estimatedPositionMs() <= 226000L,
                "estimatedPositionMs 应在合法区间内");

        MediaSessionInfo linux = OsMediaBridge.parseLinuxPlayerctlLine(
                "spotify|Paused|晴天|周杰伦|叶惠美|30000000|269000000", now);
        assertTrue(linux.available() && linux.status() == MediaSessionInfo.PlaybackStatus.PAUSED
                && linux.positionMs() == 30000L && linux.durationMs() == 269000L,
                "Linux MPRIS playerctl 解析正确");

        // 实时探测本机 SMTC（无正在播放媒体时也必须安全返回 UNAVAILABLE 而非抛异常）
        try {
            MediaSessionInfo live = Lib325Api.refreshMediaSession();
            System.out.println("Lib325Api.refreshMediaSession: available=" + live.available()
                    + ", app=" + live.sourceAppId()
                    + ", status=" + live.status()
                    + ", title=" + live.title());
        } finally {
            Lib325Api.shutdownMediaBridge();
        }
    }

    private static void testImageBridge() {
        assertTrue(Lib325Api.API_VERSION >= 3, "API_VERSION 应升级至 >= 3");
        assertTrue(OsImageBridge.looksLikeTextOrHtml("  <html>403</html>".getBytes(StandardCharsets.UTF_8)),
                "HTML 错误页应被快速拒绝");
        assertTrue(OsImageBridge.decodeToPng("<html>not an image</html>".getBytes(StandardCharsets.UTF_8), 256) == null,
                "HTML 字节应返回 null");
        assertTrue(".heic".equals(OsImageBridge.guessExtension(new byte[]{0, 0, 0, 24, 'f', 't', 'y', 'p', 'h', 'e', 'i', 'c'})),
                "ftypheic 应识别为 .heic");
        assertTrue(".avif".equals(OsImageBridge.guessExtension(new byte[]{0, 0, 0, 24, 'f', 't', 'y', 'p', 'a', 'v', 'i', 'f'})),
                "ftypavif 应识别为 .avif");
        assertTrue(".webp".equals(OsImageBridge.guessExtension(new byte[]{'R', 'I', 'F', 'F', 0, 0, 0, 0, 'W', 'E', 'B', 'P'})),
                "RIFF WEBP 应识别为 .webp");

        try {
            // 1) 生成 96x64 JPEG 并测试系统桥解码 + 最大边长等比缩放至 48
            BufferedImage img = new BufferedImage(96, 64, BufferedImage.TYPE_INT_RGB);
            Graphics2D g = img.createGraphics();
            g.setColor(new Color(0x3366CC));
            g.fillRect(0, 0, 96, 64);
            g.dispose();
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            ImageIO.write(img, "jpg", baos);
            byte[] jpegBytes = baos.toByteArray();

            byte[] pngScaled = Lib325Api.decodeImageToPng(jpegBytes, 48);
            assertTrue(pngScaled != null && OsImageBridge.isPng(pngScaled),
                    "Lib325Api.decodeImageToPng 应能输出合法 PNG");
            BufferedImage decoded = ImageIO.read(new ByteArrayInputStream(pngScaled));
            assertTrue(decoded != null && decoded.getWidth() == 48 && decoded.getHeight() == 32,
                    "等比缩放应为 48x32，实际 " + (decoded == null ? "null" : decoded.getWidth() + "x" + decoded.getHeight()));

            // 2) Windows 环境下构造真实 ftypheic 图片并端到端测试 HEIC -> PNG 解码
            String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
            if (os.contains("win")) {
                byte[] realHeic = generateSampleHeicViaWindows();
                if (realHeic != null && OsImageBridge.isIsoBmff(realHeic)) {
                    byte[] heicPng = Lib325Api.decodeImageToPng(realHeic, 0);
                    assertTrue(heicPng != null && OsImageBridge.isPng(heicPng),
                            "真实 HEIC 字节应通过 Windows WIC 解码为 PNG");
                    BufferedImage heicImg = ImageIO.read(new ByteArrayInputStream(heicPng));
                    assertTrue(heicImg != null && heicImg.getWidth() == 60 && heicImg.getHeight() == 80,
                            "HEIC 解码尺寸应为 60x80，实际 " + (heicImg == null ? "null" : heicImg.getWidth() + "x" + heicImg.getHeight()));
                    System.out.println("Lib325Api.decodeImageToPng(HEIC): OK " + realHeic.length + "B -> " + heicPng.length + "B (" + heicImg.getWidth() + "x" + heicImg.getHeight() + ")");
                } else {
                    System.out.println("Lib325Api.decodeImageToPng(HEIC): skipped (system has no HEIF encoder)");
                }
            }
        } catch (Exception e) {
            throw new AssertionError("testImageBridge 失败: " + e, e);
        } finally {
            Lib325Api.shutdownImageBridge();
        }
    }

    private static void testAudioAndVideoBridges() {
        assertTrue(Lib325Api.API_VERSION >= 4, "API_VERSION 应升级至 >= 4");
        VideoProbeInfo wp = OsVideoBridge.parseWindowsProbeLine("PROBE_OK|1920|1080|65000|30000|1001|H264|1");
        assertTrue(wp.valid() && wp.width() == 1920 && wp.height() == 1080 && wp.durationMs() == 65000L
                && wp.hasAudio() && "H264".equals(wp.videoCodec()) && wp.fps() > 29.9 && wp.fps() < 30.0,
                "Windows 视频探测行解析正确");
        VideoProbeInfo ffp = OsVideoBridge.parseFfprobeOutput(
                "codec_name=h264\ncodec_type=video\nwidth=1280\nheight=720\nr_frame_rate=24000/1001\n"
                        + "codec_name=aac\ncodec_type=audio\nduration=12.500000\n");
        assertTrue(ffp.valid() && ffp.width() == 1280 && ffp.height() == 720 && ffp.durationMs() == 12500L
                && ffp.hasAudio() && "h264".equals(ffp.videoCodec()) && "aac".equals(ffp.audioCodec()),
                "ffprobe 输出解析正确");

        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        try {
            // 1) 构造 0.1s 16-bit PCM WAV 并通过系统音频桥转码验证
            byte[] srcWav = buildTinyWav(44100, 1, 4410);
            byte[] outWav = Lib325Api.decodeAudioToWav(srcWav, "wav");
            if (os.contains("win") || os.contains("mac")) {
                assertTrue(outWav != null && OsAudioBridge.isWav(outWav),
                        "系统音频桥应能成功转码输出合法 WAV");
                System.out.println("Lib325Api.decodeAudioToWav: OK " + srcWav.length + "B -> " + outWav.length + "B");
            }

            // 2) Windows 环境下生成真实 0.4s H.264 MP4 并测试视频探测 + 抽帧为 PNG
            if (os.contains("win")) {
                java.nio.file.Path mp4 = generateSampleMp4ViaWindows();
                if (mp4 != null) {
                    try {
                        VideoProbeInfo liveProbe = Lib325Api.probeVideo(mp4);
                        assertTrue(liveProbe.valid() && liveProbe.width() > 0 && liveProbe.height() > 0
                                && liveProbe.durationMs() >= 300,
                                "真实 MP4 视频探测应有效: " + liveProbe);
                        byte[] framePng = Lib325Api.extractVideoFramePng(mp4, 150, 160);
                        assertTrue(framePng != null && OsImageBridge.isPng(framePng),
                                "真实 MP4 抽帧应返回合法 PNG");
                        BufferedImage frameImg = ImageIO.read(new ByteArrayInputStream(framePng));
                        assertTrue(frameImg != null && frameImg.getWidth() > 0 && frameImg.getWidth() <= 160,
                                "抽帧尺寸应 <= 160，实际 " + (frameImg == null ? "null" : frameImg.getWidth() + "x" + frameImg.getHeight()));
                        System.out.println("Lib325Api.video(MP4): OK " + liveProbe.width() + "x" + liveProbe.height()
                                + " " + liveProbe.durationMs() + "ms " + liveProbe.videoCodec()
                                + ", frame=" + frameImg.getWidth() + "x" + frameImg.getHeight() + " (" + framePng.length + "B)");
                    } finally {
                        java.nio.file.Files.deleteIfExists(mp4);
                    }
                }
            }
        } catch (Exception e) {
            throw new AssertionError("testAudioAndVideoBridges 失败: " + e, e);
        } finally {
            Lib325Api.shutdownAllBridges();
        }
    }

    private static byte[] buildTinyWav(int sampleRate, int channels, int frames) {
        int dataSize = frames * channels * 2;
        byte[] wav = new byte[44 + dataSize];
        wav[0] = 'R'; wav[1] = 'I'; wav[2] = 'F'; wav[3] = 'F';
        putLe32(wav, 4, 36 + dataSize);
        wav[8] = 'W'; wav[9] = 'A'; wav[10] = 'V'; wav[11] = 'E';
        wav[12] = 'f'; wav[13] = 'm'; wav[14] = 't'; wav[15] = ' ';
        putLe32(wav, 16, 16);
        putLe16(wav, 20, 1);
        putLe16(wav, 22, channels);
        putLe32(wav, 24, sampleRate);
        putLe32(wav, 28, sampleRate * channels * 2);
        putLe16(wav, 32, channels * 2);
        putLe16(wav, 34, 16);
        wav[36] = 'd'; wav[37] = 'a'; wav[38] = 't'; wav[39] = 'a';
        putLe32(wav, 40, dataSize);
        for (int i = 0; i < frames; i++) {
            short s = (short) (Math.sin(2.0 * Math.PI * 440.0 * i / sampleRate) * 12000.0);
            int off = 44 + i * channels * 2;
            wav[off] = (byte) (s & 0xFF);
            wav[off + 1] = (byte) ((s >>> 8) & 0xFF);
        }
        return wav;
    }

    private static void putLe16(byte[] b, int off, int v) {
        b[off] = (byte) (v & 0xFF);
        b[off + 1] = (byte) ((v >>> 8) & 0xFF);
    }

    private static void putLe32(byte[] b, int off, int v) {
        b[off] = (byte) (v & 0xFF);
        b[off + 1] = (byte) ((v >>> 8) & 0xFF);
        b[off + 2] = (byte) ((v >>> 16) & 0xFF);
        b[off + 3] = (byte) ((v >>> 24) & 0xFF);
    }

    private static java.nio.file.Path generateSampleMp4ViaWindows() {
        java.nio.file.Path png = null;
        java.nio.file.Path mp4 = null;
        try {
            png = java.nio.file.Files.createTempFile("lib325-test-frame-", ".png");
            mp4 = java.nio.file.Files.createTempFile("lib325-test-vid-", ".mp4");
            BufferedImage img = new BufferedImage(160, 120, BufferedImage.TYPE_INT_RGB);
            Graphics2D g = img.createGraphics();
            g.setColor(new Color(0x2878DC));
            g.fillRect(0, 0, 160, 120);
            g.dispose();
            ImageIO.write(img, "png", png.toFile());

            String ps = String.join("\n",
                    "Add-Type -AssemblyName System.Runtime.WindowsRuntime | Out-Null",
                    "$asTaskGeneric = ([System.WindowsRuntimeSystemExtensions].GetMethods() | Where-Object { $_.Name -eq 'AsTask' -and $_.GetParameters().Count -eq 1 -and $_.GetParameters()[0].ParameterType.Name -eq 'IAsyncOperation`1' })[0]",
                    "$asTaskOpProg = ([System.WindowsRuntimeSystemExtensions].GetMethods() | Where-Object { $_.Name -eq 'AsTask' -and $_.GetParameters().Count -eq 1 -and $_.GetParameters()[0].ParameterType.Name -eq 'IAsyncOperationWithProgress`2' })[0]",
                    "function Await-Op($op, $resType) { $m = $asTaskGeneric.MakeGenericMethod($resType); $t = $m.Invoke($null, @($op)); $t.Wait(8000) | Out-Null; return $t.Result }",
                    "[void][Windows.Media.Editing.MediaClip, Windows.Media.Editing, ContentType=WindowsRuntime]",
                    "[void][Windows.Media.Editing.MediaComposition, Windows.Media.Editing, ContentType=WindowsRuntime]",
                    "[void][Windows.Storage.StorageFile, Windows.Storage, ContentType=WindowsRuntime]",
                    "[void][Windows.Media.MediaProperties.MediaEncodingProfile, Windows.Media.MediaProperties, ContentType=WindowsRuntime]",
                    "[void][Windows.Media.MediaProperties.VideoEncodingQuality, Windows.Media.MediaProperties, ContentType=WindowsRuntime]",
                    "[void][Windows.Media.Transcoding.TranscodeFailureReason, Windows.Media.Transcoding, ContentType=WindowsRuntime]",
                    "$sfPng = Await-Op ([Windows.Storage.StorageFile]::GetFileFromPathAsync('" + png.toAbsolutePath().toString().replace("'", "''") + "')) ([Windows.Storage.StorageFile])",
                    "$clip = Await-Op ([Windows.Media.Editing.MediaClip]::CreateFromImageFileAsync($sfPng, [TimeSpan]::FromMilliseconds(400))) ([Windows.Media.Editing.MediaClip])",
                    "$comp = New-Object Windows.Media.Editing.MediaComposition",
                    "[System.Collections.Generic.ICollection[Windows.Media.Editing.MediaClip]].GetMethod('Add').Invoke($comp.Clips, @($clip)) | Out-Null",
                    "$sfMp4 = Await-Op ([Windows.Storage.StorageFile]::GetFileFromPathAsync('" + mp4.toAbsolutePath().toString().replace("'", "''") + "')) ([Windows.Storage.StorageFile])",
                    "$prof = [Windows.Media.MediaProperties.MediaEncodingProfile]::CreateMp4([Windows.Media.MediaProperties.VideoEncodingQuality]::Qvga)",
                    "$op = $comp.RenderToFileAsync($sfMp4, [Windows.Media.Editing.MediaTrimmingPreference]::Fast, $prof)",
                    "$m = $asTaskOpProg.MakeGenericMethod([Windows.Media.Transcoding.TranscodeFailureReason], [double])",
                    "$t = $m.Invoke($null, @($op)); $t.Wait(10000) | Out-Null"
            );
            String enc = Base64.getEncoder().encodeToString(ps.getBytes(StandardCharsets.UTF_16LE));
            Process p = new ProcessBuilder("powershell.exe", "-NoProfile", "-NonInteractive", "-WindowStyle", "Hidden", "-EncodedCommand", enc).start();
            p.waitFor();
            if (p.exitValue() == 0 && java.nio.file.Files.size(mp4) > 1024) {
                return mp4;
            }
            java.nio.file.Files.deleteIfExists(mp4);
        } catch (Exception ignored) {
            if (mp4 != null) try { java.nio.file.Files.deleteIfExists(mp4); } catch (Exception ignored2) {}
        } finally {
            if (png != null) try { java.nio.file.Files.deleteIfExists(png); } catch (Exception ignored2) {}
        }
        return null;
    }

    private static byte[] generateSampleHeicViaWindows() {
        try {
            String ps = String.join("\n",
                    "Add-Type -AssemblyName System.Runtime.WindowsRuntime | Out-Null",
                    "$asTaskGeneric = ([System.WindowsRuntimeSystemExtensions].GetMethods() | Where-Object { $_.Name -eq 'AsTask' -and $_.GetParameters().Count -eq 1 -and $_.GetParameters()[0].ParameterType.Name -eq 'IAsyncOperation`1' })[0]",
                    "$asTaskAction = ([System.WindowsRuntimeSystemExtensions].GetMethods() | Where-Object { $_.Name -eq 'AsTask' -and $_.GetParameters().Count -eq 1 -and $_.GetParameters()[0].ParameterType.Name -eq 'IAsyncAction' })[0]",
                    "function Await-Op($op, $resType) { $m = $asTaskGeneric.MakeGenericMethod($resType); $t = $m.Invoke($null, @($op)); $t.Wait(5000) | Out-Null; return $t.Result }",
                    "function Await-Act($act) { $t = $asTaskAction.Invoke($null, @($act)); $t.Wait(5000) | Out-Null }",
                    "[void][Windows.Graphics.Imaging.BitmapEncoder, Windows.Graphics.Imaging, ContentType=WindowsRuntime]",
                    "[void][Windows.Graphics.Imaging.BitmapPixelFormat, Windows.Graphics.Imaging, ContentType=WindowsRuntime]",
                    "[void][Windows.Graphics.Imaging.BitmapAlphaMode, Windows.Graphics.Imaging, ContentType=WindowsRuntime]",
                    "[void][Windows.Graphics.Imaging.SoftwareBitmap, Windows.Graphics.Imaging, ContentType=WindowsRuntime]",
                    "[void][Windows.Storage.Streams.InMemoryRandomAccessStream, Windows.Storage.Streams, ContentType=WindowsRuntime]",
                    "[void][Windows.Storage.Streams.DataReader, Windows.Storage.Streams, ContentType=WindowsRuntime]",
                    "$sbm = New-Object Windows.Graphics.Imaging.SoftwareBitmap([Windows.Graphics.Imaging.BitmapPixelFormat]::Bgra8, 60, 80, [Windows.Graphics.Imaging.BitmapAlphaMode]::Straight)",
                    "$st = New-Object Windows.Storage.Streams.InMemoryRandomAccessStream",
                    "$enc = Await-Op ([Windows.Graphics.Imaging.BitmapEncoder]::CreateAsync([Windows.Graphics.Imaging.BitmapEncoder]::HeifEncoderId, $st)) ([Windows.Graphics.Imaging.BitmapEncoder])",
                    "$enc.SetSoftwareBitmap($sbm)",
                    "Await-Act ($enc.FlushAsync())",
                    "$sz = [uint32]$st.Size",
                    "$dr = New-Object Windows.Storage.Streams.DataReader($st.GetInputStreamAt(0))",
                    "Await-Op ($dr.LoadAsync($sz)) ([uint32]) | Out-Null",
                    "$buf = New-Object byte[] $sz",
                    "$dr.ReadBytes($buf)",
                    "[Console]::Out.WriteLine([Convert]::ToBase64String($buf))"
            );
            String enc = Base64.getEncoder().encodeToString(ps.getBytes(StandardCharsets.UTF_16LE));
            Process p = new ProcessBuilder("powershell.exe", "-NoProfile", "-NonInteractive", "-WindowStyle", "Hidden", "-EncodedCommand", enc).start();
            String line = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
            p.waitFor();
            if (p.exitValue() == 0 && !line.isEmpty()) {
                return Base64.getDecoder().decode(line);
            }
        } catch (Exception ignored) {}
        return null;
    }

    private static void assertTrue(boolean cond, String msg) {
        if (!cond) {
            throw new AssertionError(msg);
        }
    }
}
