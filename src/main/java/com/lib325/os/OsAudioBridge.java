package com.lib325.os;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

/**
 * 跨平台系统原生音频解码桥（将 MPEG-2 MP3、ALAC、WMA、AAC-HE、M4A、OPUS 或视频音轨等
 * 转码为标准 16-bit PCM WAV 字节流）：
 * <ul>
 *   <li><b>Windows 10/11</b>：使用系统 WinRT Media Foundation（{@code Windows.Media.Transcoding.MediaTranscoder}
 *       → {@code MediaEncodingProfile.CreateWav}），常驻单个隐藏 PowerShell 工作进程（按需懒启动、JVM 退出自动销毁）；
 *       失败时回退本机 {@code ffmpeg}。</li>
 *   <li><b>macOS</b>：使用系统内置 {@code /usr/bin/afconvert -f WAVE -d LEI16}，失败时回退 {@code ffmpeg}。</li>
 *   <li><b>Linux</b>：依次尝试 {@code ffmpeg}、{@code sox}。</li>
 * </ul>
 */
public final class OsAudioBridge {

    private static final int MAX_INPUT_BYTES = 64 * 1024 * 1024;
    private static final int MAX_OUTPUT_BYTES = 128 * 1024 * 1024;
    private static final long CLI_TIMEOUT_MS = 20_000L;

    private static final Object WIN_LOCK = new Object();
    private static volatile Process winWorker;
    private static volatile BufferedWriter winStdin;
    private static volatile BufferedReader winStdout;
    private static volatile boolean shutdownHookRegistered;

    /**
     * Windows WinRT MediaTranscoder 常驻转码脚本（UTF-8 行协议）：
     *   输入：TRANSCODE|<inPathB64>|<outPathB64>  或  QUIT
     *   输出：OK  或  ERR|<reason>
     */
    private static final String WINDOWS_AUDIO_SCRIPT = String.join("\n",
            "$OutputEncoding = [System.Text.Encoding]::UTF8",
            "[Console]::InputEncoding = [System.Text.Encoding]::UTF8",
            "[Console]::OutputEncoding = [System.Text.Encoding]::UTF8",
            "Add-Type -AssemblyName System.Runtime.WindowsRuntime | Out-Null",
            "$asTaskGeneric = ([System.WindowsRuntimeSystemExtensions].GetMethods() | Where-Object { $_.Name -eq 'AsTask' -and $_.GetParameters().Count -eq 1 -and $_.GetParameters()[0].ParameterType.Name -eq 'IAsyncOperation`1' })[0]",
            "$asTaskProgress = ([System.WindowsRuntimeSystemExtensions].GetMethods() | Where-Object { $_.Name -eq 'AsTask' -and $_.GetParameters().Count -eq 1 -and $_.GetParameters()[0].ParameterType.Name -eq 'IAsyncActionWithProgress`1' })[0]",
            "function Await-Op($op, $resType) {",
            "  $m = $asTaskGeneric.MakeGenericMethod($resType)",
            "  $t = $m.Invoke($null, @($op))",
            "  if (-not $t.Wait(15000)) { throw 'timeout' }",
            "  return $t.Result",
            "}",
            "function Await-Prog($act) {",
            "  $m = $asTaskProgress.MakeGenericMethod([double])",
            "  $t = $m.Invoke($null, @($act))",
            "  if (-not $t.Wait(20000)) { throw 'timeout' }",
            "}",
            "[void][Windows.Media.Transcoding.MediaTranscoder, Windows.Media.Transcoding, ContentType=WindowsRuntime]",
            "[void][Windows.Media.Transcoding.PrepareTranscodeResult, Windows.Media.Transcoding, ContentType=WindowsRuntime]",
            "[void][Windows.Media.MediaProperties.MediaEncodingProfile, Windows.Media.MediaProperties, ContentType=WindowsRuntime]",
            "[void][Windows.Media.MediaProperties.AudioEncodingQuality, Windows.Media.MediaProperties, ContentType=WindowsRuntime]",
            "[void][Windows.Storage.StorageFile, Windows.Storage, ContentType=WindowsRuntime]",
            "$tc = New-Object Windows.Media.Transcoding.MediaTranscoder",
            "$profile = [Windows.Media.MediaProperties.MediaEncodingProfile]::CreateWav([Windows.Media.MediaProperties.AudioEncodingQuality]::High)",
            "[Console]::Out.WriteLine('READY')",
            "[Console]::Out.Flush()",
            "while (($line = [Console]::In.ReadLine()) -ne $null) {",
            "  if ($line -eq 'QUIT') { break }",
            "  if (-not $line.StartsWith('TRANSCODE|')) { [Console]::Out.WriteLine('ERR|bad_cmd'); [Console]::Out.Flush(); continue }",
            "  $parts = $line.Split('|')",
            "  if ($parts.Length -lt 3) { [Console]::Out.WriteLine('ERR|bad_fmt'); [Console]::Out.Flush(); continue }",
            "  try {",
            "    $inPath = [System.Text.Encoding]::UTF8.GetString([Convert]::FromBase64String($parts[1]))",
            "    $outPath = [System.Text.Encoding]::UTF8.GetString([Convert]::FromBase64String($parts[2]))",
            "    $inSf = Await-Op ([Windows.Storage.StorageFile]::GetFileFromPathAsync($inPath)) ([Windows.Storage.StorageFile])",
            "    $outSf = Await-Op ([Windows.Storage.StorageFile]::GetFileFromPathAsync($outPath)) ([Windows.Storage.StorageFile])",
            "    $prep = Await-Op ($tc.PrepareFileTranscodeAsync($inSf, $outSf, $profile)) ([Windows.Media.Transcoding.PrepareTranscodeResult])",
            "    if (-not $prep -or -not $prep.CanTranscode) { [Console]::Out.WriteLine('ERR|cannot'); [Console]::Out.Flush(); continue }",
            "    Await-Prog ($prep.TranscodeAsync())",
            "    [Console]::Out.WriteLine('OK')",
            "  } catch {",
            "    [Console]::Out.WriteLine('ERR|transcode')",
            "  }",
            "  [Console]::Out.Flush()",
            "}"
    );

    private OsAudioBridge() {}

    /**
     * 将任意音频（或带音轨的视频）字节流经系统原生解码器转为标准 WAV 字节。
     *
     * @param rawBytes 原始媒体字节
     * @param hintExt  可选格式提示（如 {@code "mp3"}, {@code "m4a"}, {@code "wma"}, {@code "mp4"}），可为 {@code null}
     * @return 标准 RIFF WAVE 字节数组，失败返回 {@code null}
     */
    public static byte[] decodeToWav(byte[] rawBytes, String hintExt) {
        if (rawBytes == null || rawBytes.length < 8 || rawBytes.length > MAX_INPUT_BYTES) {
            return null;
        }
        String ext = normalizeExt(hintExt, rawBytes);
        Path inFile = null;
        try {
            inFile = Files.createTempFile("lib325-aud-in-", ext);
            Files.write(inFile, rawBytes);
            return decodeFileToWav(inFile);
        } catch (IOException ignored) {
            return null;
        } finally {
            deleteQuietly(inFile);
        }
    }

    /**
     * 将本地音频或视频文件的音轨经系统原生解码器转为标准 WAV 字节。
     */
    public static byte[] decodeFileToWav(Path inFile) {
        if (inFile == null || !Files.isRegularFile(inFile)) return null;
        Path outFile = null;
        try {
            outFile = Files.createTempFile("lib325-aud-out-", ".wav");
            String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
            if (os.contains("win")) {
                if (transcodeWindows(inFile, outFile)) {
                    byte[] wav = readIfValidWav(outFile);
                    if (wav != null) return wav;
                }
                if (runFfmpegToWav(inFile, outFile)) {
                    return readIfValidWav(outFile);
                }
                return null;
            }
            if (os.contains("mac") || os.contains("darwin")) {
                if (runCli(List.of("/usr/bin/afconvert", "-f", "WAVE", "-d", "LEI16",
                        inFile.toAbsolutePath().toString(), outFile.toAbsolutePath().toString()))) {
                    byte[] wav = readIfValidWav(outFile);
                    if (wav != null) return wav;
                }
                if (runFfmpegToWav(inFile, outFile)) {
                    return readIfValidWav(outFile);
                }
                return null;
            }
            if (os.contains("nix") || os.contains("nux")) {
                if (runFfmpegToWav(inFile, outFile)) {
                    byte[] wav = readIfValidWav(outFile);
                    if (wav != null) return wav;
                }
                if (runCli(List.of("sox", inFile.toAbsolutePath().toString(),
                        "-b", "16", "-e", "signed-integer", outFile.toAbsolutePath().toString()))) {
                    return readIfValidWav(outFile);
                }
            }
        } catch (IOException ignored) {
        } finally {
            deleteQuietly(outFile);
        }
        return null;
    }

    /** 关闭并释放常驻音频转码工作进程。 */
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

    private static boolean transcodeWindows(Path inFile, Path outFile) {
        String inB64 = Base64.getEncoder().encodeToString(inFile.toAbsolutePath().toString().getBytes(StandardCharsets.UTF_8));
        String outB64 = Base64.getEncoder().encodeToString(outFile.toAbsolutePath().toString().getBytes(StandardCharsets.UTF_8));
        String resp = sendWindowsRaw("TRANSCODE|" + inB64 + "|" + outB64);
        return "OK".equals(resp);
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
                WINDOWS_AUDIO_SCRIPT.getBytes(StandardCharsets.UTF_16LE));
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
            throw new IOException("Windows audio worker failed to start: " + ready);
        }
        winWorker = p;
        winStdin = in;
        winStdout = out;
        if (!shutdownHookRegistered) {
            shutdownHookRegistered = true;
            Runtime.getRuntime().addShutdownHook(new Thread(OsAudioBridge::shutdown, "lib325-audio-shutdown"));
        }
    }

    private static boolean runFfmpegToWav(Path inFile, Path outFile) {
        return runCli(List.of(
                "ffmpeg", "-y", "-loglevel", "error",
                "-i", inFile.toAbsolutePath().toString(),
                "-vn", "-acodec", "pcm_s16le", "-f", "wav",
                outFile.toAbsolutePath().toString()
        ));
    }

    private static boolean runCli(List<String> command) {
        Process p = null;
        try {
            ProcessBuilder pb = new ProcessBuilder(command);
            pb.redirectErrorStream(true);
            p = pb.start();
            p.getInputStream().close();
            if (!p.waitFor(CLI_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                p.destroyForcibly();
                return false;
            }
            return p.exitValue() == 0;
        } catch (Exception ignored) {
            if (p != null) p.destroyForcibly();
            return false;
        }
    }

    private static byte[] readIfValidWav(Path outFile) {
        if (outFile == null) return null;
        try {
            if (!Files.isRegularFile(outFile)) return null;
            long size = Files.size(outFile);
            if (size <= 44 || size > MAX_OUTPUT_BYTES) return null;
            byte[] b = Files.readAllBytes(outFile);
            return isWav(b) ? b : null;
        } catch (IOException ignored) {
            return null;
        }
    }

    public static boolean isWav(byte[] b) {
        return b != null && b.length >= 12
                && b[0] == 'R' && b[1] == 'I' && b[2] == 'F' && b[3] == 'F'
                && b[8] == 'W' && b[9] == 'A' && b[10] == 'V' && b[11] == 'E';
    }

    private static String normalizeExt(String hintExt, byte[] b) {
        if (hintExt != null && !hintExt.isBlank()) {
            String clean = hintExt.trim().toLowerCase(Locale.ROOT);
            int slash = clean.lastIndexOf('/');
            if (slash >= 0) clean = clean.substring(slash + 1);
            int dot = clean.lastIndexOf('.');
            if (dot >= 0) clean = clean.substring(dot + 1);
            if (clean.matches("[a-z0-9]{2,6}")) {
                if ("mpeg".equals(clean)) return ".mp3";
                return "." + clean;
            }
        }
        if (b.length >= 12 && b[4] == 'f' && b[5] == 't' && b[6] == 'y' && b[7] == 'p') return ".m4a";
        if (b.length >= 4 && b[0] == 'f' && b[1] == 'L' && b[2] == 'a' && b[3] == 'C') return ".flac";
        if (b.length >= 4 && b[0] == 'O' && b[1] == 'g' && b[2] == 'g' && b[3] == 'S') return ".ogg";
        if (b.length >= 4 && b[0] == 'I' && b[1] == 'D' && b[2] == '3') return ".mp3";
        if (b.length >= 4 && (b[0] & 0xFF) == 0x30 && (b[1] & 0xFF) == 0x26
                && (b[2] & 0xFF) == 0xB2 && (b[3] & 0xFF) == 0x75) return ".wma";
        if (b.length >= 2 && (b[0] & 0xFF) == 0xFF && ((b[1] & 0xE0) == 0xE0)) return ".mp3";
        return ".bin";
    }

    private static void deleteQuietly(Path p) {
        if (p == null) return;
        try {
            Files.deleteIfExists(p);
        } catch (IOException ignored) {}
    }
}
