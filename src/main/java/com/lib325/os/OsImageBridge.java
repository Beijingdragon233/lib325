package com.lib325.os;

import java.io.BufferedReader;
import java.io.BufferedWriter;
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
 * 跨平台系统原生图片解码桥（将 HEIC/HEIF、AVIF、WebP、JXL 等 JDK {@code ImageIO} 不支持的格式
 * 转为标准 PNG 字节流）：
 * <ul>
 *   <li><b>Windows 10/11</b>：使用系统 WinRT WIC（{@code Windows.Graphics.Imaging.BitmapDecoder}
 *       → {@code PngEncoderId}），常驻单个轻量隐藏 PowerShell 工作进程（按需懒启动、JVM 退出自动销毁），
 *       支持系统已安装的 HEIF/HEVC、WebP、AVIF、JXL、ICO、DDS 等全部 WIC 编解码器，单张解码仅十余毫秒；
 *       若系统缺少对应 WIC 扩展，则自动回退到本机 PATH 中的 {@code ffmpeg} / {@code magick}。</li>
 *   <li><b>macOS</b>：使用系统内置 {@code /usr/bin/sips}（原生支持 HEIC/HEIF/WebP/AVIF），失败时回退 {@code ffmpeg} / {@code magick}。</li>
 *   <li><b>Linux</b>：按格式头依次尝试 {@code heif-convert}、{@code dwebp}、{@code ffmpeg}、{@code magick}/{@code convert}。</li>
 * </ul>
 */
public final class OsImageBridge {

    private static final int MAX_INPUT_BYTES = 16 * 1024 * 1024;
    private static final int MAX_OUTPUT_BYTES = 32 * 1024 * 1024;
    private static final long CLI_TIMEOUT_MS = 8000L;

    private static final Object WIN_LOCK = new Object();
    private static volatile Process winWorker;
    private static volatile BufferedWriter winStdin;
    private static volatile BufferedReader winStdout;
    private static volatile boolean shutdownHookRegistered;

    /**
     * Windows WinRT WIC 常驻解码脚本（UTF-8 单行协议）：
     *   输入：DECODE|<maxDim>|<base64RawBytes>  或  QUIT
     *   输出：OK|<base64PngBytes>              或  ERR|<reason>
     */
    private static final String WINDOWS_WIC_SCRIPT = String.join("\n",
            "$OutputEncoding = [System.Text.Encoding]::UTF8",
            "[Console]::InputEncoding = [System.Text.Encoding]::UTF8",
            "[Console]::OutputEncoding = [System.Text.Encoding]::UTF8",
            "Add-Type -AssemblyName System.Runtime.WindowsRuntime | Out-Null",
            "$asTaskGeneric = ([System.WindowsRuntimeSystemExtensions].GetMethods() | Where-Object { $_.Name -eq 'AsTask' -and $_.GetParameters().Count -eq 1 -and $_.GetParameters()[0].ParameterType.Name -eq 'IAsyncOperation`1' })[0]",
            "$asTaskAction = ([System.WindowsRuntimeSystemExtensions].GetMethods() | Where-Object { $_.Name -eq 'AsTask' -and $_.GetParameters().Count -eq 1 -and $_.GetParameters()[0].ParameterType.Name -eq 'IAsyncAction' })[0]",
            "function Await-Op($op, $resType) {",
            "  $m = $asTaskGeneric.MakeGenericMethod($resType)",
            "  $t = $m.Invoke($null, @($op))",
            "  if (-not $t.Wait(6000)) { throw 'timeout' }",
            "  return $t.Result",
            "}",
            "function Await-Act($act) {",
            "  $t = $asTaskAction.Invoke($null, @($act))",
            "  if (-not $t.Wait(6000)) { throw 'timeout' }",
            "}",
            "[void][Windows.Graphics.Imaging.BitmapDecoder, Windows.Graphics.Imaging, ContentType=WindowsRuntime]",
            "[void][Windows.Graphics.Imaging.BitmapEncoder, Windows.Graphics.Imaging, ContentType=WindowsRuntime]",
            "[void][Windows.Graphics.Imaging.BitmapPixelFormat, Windows.Graphics.Imaging, ContentType=WindowsRuntime]",
            "[void][Windows.Graphics.Imaging.BitmapAlphaMode, Windows.Graphics.Imaging, ContentType=WindowsRuntime]",
            "[void][Windows.Graphics.Imaging.BitmapInterpolationMode, Windows.Graphics.Imaging, ContentType=WindowsRuntime]",
            "[void][Windows.Graphics.Imaging.SoftwareBitmap, Windows.Graphics.Imaging, ContentType=WindowsRuntime]",
            "[void][Windows.Storage.Streams.InMemoryRandomAccessStream, Windows.Storage.Streams, ContentType=WindowsRuntime]",
            "[void][Windows.Storage.Streams.DataWriter, Windows.Storage.Streams, ContentType=WindowsRuntime]",
            "[void][Windows.Storage.Streams.DataReader, Windows.Storage.Streams, ContentType=WindowsRuntime]",
            "[Console]::Out.WriteLine('READY')",
            "[Console]::Out.Flush()",
            "while (($line = [Console]::In.ReadLine()) -ne $null) {",
            "  if ($line -eq 'QUIT') { break }",
            "  if (-not $line.StartsWith('DECODE|')) { [Console]::Out.WriteLine('ERR|bad_cmd'); [Console]::Out.Flush(); continue }",
            "  $p1 = $line.IndexOf('|')",
            "  $p2 = $line.IndexOf('|', $p1 + 1)",
            "  if ($p2 -le $p1) { [Console]::Out.WriteLine('ERR|bad_fmt'); [Console]::Out.Flush(); continue }",
            "  $maxDim = 0",
            "  [void][int]::TryParse($line.Substring($p1 + 1, $p2 - $p1 - 1), [ref]$maxDim)",
            "  $b64 = $line.Substring($p2 + 1)",
            "  $inStream = $null; $outStream = $null; $sbm = $null; $convSbm = $null",
            "  try {",
            "    $raw = [Convert]::FromBase64String($b64)",
            "    $inStream = New-Object Windows.Storage.Streams.InMemoryRandomAccessStream",
            "    $dw = New-Object Windows.Storage.Streams.DataWriter($inStream)",
            "    $dw.WriteBytes($raw)",
            "    Await-Op ($dw.StoreAsync()) ([uint32]) | Out-Null",
            "    $dw.DetachStream() | Out-Null",
            "    $dw.Dispose()",
            "    $inStream.Seek(0)",
            "    $dec = Await-Op ([Windows.Graphics.Imaging.BitmapDecoder]::CreateAsync($inStream)) ([Windows.Graphics.Imaging.BitmapDecoder])",
            "    $w = [int]$dec.PixelWidth; $h = [int]$dec.PixelHeight",
            "    if ($w -le 0 -or $h -le 0 -or $w -gt 8192 -or $h -gt 8192 -or ([long]$w * [long]$h) -gt 32000000) {",
            "      [Console]::Out.WriteLine('ERR|dim')",
            "      [Console]::Out.Flush()",
            "      continue",
            "    }",
            "    try {",
            "      $sbm = Await-Op ($dec.GetSoftwareBitmapAsync([Windows.Graphics.Imaging.BitmapPixelFormat]::Bgra8, [Windows.Graphics.Imaging.BitmapAlphaMode]::Straight)) ([Windows.Graphics.Imaging.SoftwareBitmap])",
            "    } catch {",
            "      try {",
            "        $sbm = Await-Op ($dec.GetSoftwareBitmapAsync([Windows.Graphics.Imaging.BitmapPixelFormat]::Bgra8, [Windows.Graphics.Imaging.BitmapAlphaMode]::Ignore)) ([Windows.Graphics.Imaging.SoftwareBitmap])",
            "      } catch {",
            "        $sbm = Await-Op ($dec.GetSoftwareBitmapAsync()) ([Windows.Graphics.Imaging.SoftwareBitmap])",
            "        if ($sbm.BitmapPixelFormat -ne [Windows.Graphics.Imaging.BitmapPixelFormat]::Bgra8) {",
            "          $convSbm = [Windows.Graphics.Imaging.SoftwareBitmap]::Convert($sbm, [Windows.Graphics.Imaging.BitmapPixelFormat]::Bgra8, [Windows.Graphics.Imaging.BitmapAlphaMode]::Straight)",
            "          $sbm.Dispose(); $sbm = $convSbm; $convSbm = $null",
            "        }",
            "      }",
            "    }",
            "    $outStream = New-Object Windows.Storage.Streams.InMemoryRandomAccessStream",
            "    $enc = Await-Op ([Windows.Graphics.Imaging.BitmapEncoder]::CreateAsync([Windows.Graphics.Imaging.BitmapEncoder]::PngEncoderId, $outStream)) ([Windows.Graphics.Imaging.BitmapEncoder])",
            "    $enc.SetSoftwareBitmap($sbm)",
            "    if ($maxDim -gt 0 -and ($w -gt $maxDim -or $h -gt $maxDim)) {",
            "      $scale = [Math]::Min([double]$maxDim / [double]$w, [double]$maxDim / [double]$h)",
            "      $sw = [uint32][Math]::Max(1, [int][Math]::Round($w * $scale))",
            "      $sh = [uint32][Math]::Max(1, [int][Math]::Round($h * $scale))",
            "      $enc.BitmapTransform.ScaledWidth = $sw",
            "      $enc.BitmapTransform.ScaledHeight = $sh",
            "      $enc.BitmapTransform.InterpolationMode = [Windows.Graphics.Imaging.BitmapInterpolationMode]::Fant",
            "    }",
            "    Await-Act ($enc.FlushAsync())",
            "    $sz = [uint32]$outStream.Size",
            "    if ($sz -le 8 -or $sz -gt 33554432) { [Console]::Out.WriteLine('ERR|out_size'); [Console]::Out.Flush(); continue }",
            "    $dr = New-Object Windows.Storage.Streams.DataReader($outStream.GetInputStreamAt(0))",
            "    Await-Op ($dr.LoadAsync($sz)) ([uint32]) | Out-Null",
            "    $outBytes = New-Object byte[] $sz",
            "    $dr.ReadBytes($outBytes)",
            "    $dr.Dispose()",
            "    [Console]::Out.WriteLine('OK|' + [Convert]::ToBase64String($outBytes))",
            "  } catch {",
            "    [Console]::Out.WriteLine('ERR|decode')",
            "  } finally {",
            "    if ($convSbm) { $convSbm.Dispose() }",
            "    if ($sbm) { $sbm.Dispose() }",
            "    if ($outStream) { $outStream.Dispose() }",
            "    if ($inStream) { $inStream.Dispose() }",
            "  }",
            "  [Console]::Out.Flush()",
            "}"
    );

    private OsImageBridge() {}

    /**
     * 使用当前操作系统原生图片解码器将任意图片字节（如 HEIC/HEIF、WebP、AVIF、JXL）转为 PNG 字节。
     *
     * @param rawBytes     原始图片字节
     * @param maxDimension 可选最大边长限制（{@code <= 0} 表示保持原尺寸；仅缩小、不放大）
     * @return 标准 PNG 字节数组；若数据无效或系统不支持该格式则返回 {@code null}
     */
    public static byte[] decodeToPng(byte[] rawBytes, int maxDimension) {
        if (rawBytes == null || rawBytes.length < 8 || rawBytes.length > MAX_INPUT_BYTES) {
            return null;
        }
        if (looksLikeTextOrHtml(rawBytes)) {
            return null;
        }
        int clampedMax = maxDimension <= 0 ? 0 : Math.min(maxDimension, 8192);
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        if (os.contains("win")) {
            byte[] png = decodeWindows(rawBytes, clampedMax);
            if (isPng(png)) return png;
            return decodeWithCliTools(rawBytes, clampedMax, false);
        }
        if (os.contains("mac") || os.contains("darwin")) {
            byte[] png = decodeMacOs(rawBytes, clampedMax);
            if (isPng(png)) return png;
            return decodeWithCliTools(rawBytes, clampedMax, false);
        }
        if (os.contains("nix") || os.contains("nux")) {
            return decodeWithCliTools(rawBytes, clampedMax, true);
        }
        return null;
    }

    /** 关闭并释放常驻图片解码工作进程。 */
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

    // ===== Windows WinRT WIC 常驻解码 =====

    private static byte[] decodeWindows(byte[] rawBytes, int maxDimension) {
        String req = "DECODE|" + maxDimension + "|" + Base64.getEncoder().encodeToString(rawBytes);
        String resp = sendWindowsRaw(req);
        if (resp == null || !resp.startsWith("OK|")) {
            return null;
        }
        try {
            byte[] decoded = Base64.getDecoder().decode(resp.substring(3));
            return isPng(decoded) && decoded.length <= MAX_OUTPUT_BYTES ? decoded : null;
        } catch (IllegalArgumentException e) {
            return null;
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
                WINDOWS_WIC_SCRIPT.getBytes(StandardCharsets.UTF_16LE));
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
            throw new IOException("Windows WIC image worker failed to start: " + ready);
        }
        winWorker = p;
        winStdin = in;
        winStdout = out;
        if (!shutdownHookRegistered) {
            shutdownHookRegistered = true;
            Runtime.getRuntime().addShutdownHook(new Thread(OsImageBridge::shutdown, "lib325-image-shutdown"));
        }
    }

    // ===== macOS sips =====

    private static byte[] decodeMacOs(byte[] rawBytes, int maxDimension) {
        String ext = guessExtension(rawBytes);
        Path inFile = null;
        Path outFile = null;
        try {
            inFile = Files.createTempFile("lib325-img-in-", ext);
            outFile = Files.createTempFile("lib325-img-out-", ".png");
            Files.write(inFile, rawBytes);
            List<String> cmd = new ArrayList<>();
            cmd.add("/usr/bin/sips");
            cmd.add("-s");
            cmd.add("format");
            cmd.add("png");
            if (maxDimension > 0) {
                cmd.add("-Z");
                cmd.add(String.valueOf(maxDimension));
            }
            cmd.add(inFile.toAbsolutePath().toString());
            cmd.add("--out");
            cmd.add(outFile.toAbsolutePath().toString());
            if (runCli(cmd)) {
                byte[] out = readIfValidPng(outFile);
                if (out != null) return out;
            }
        } catch (IOException ignored) {
        } finally {
            deleteQuietly(inFile);
            deleteQuietly(outFile);
        }
        return null;
    }

    // ===== Linux / 通用 CLI 回退（heif-convert / dwebp / ffmpeg / magick / convert） =====

    private static byte[] decodeWithCliTools(byte[] rawBytes, int maxDimension, boolean includeLinuxTools) {
        String ext = guessExtension(rawBytes);
        Path inFile = null;
        Path outFile = null;
        try {
            inFile = Files.createTempFile("lib325-img-in-", ext);
            outFile = Files.createTempFile("lib325-img-out-", ".png");
            Files.write(inFile, rawBytes);
            String inPath = inFile.toAbsolutePath().toString();
            String outPath = outFile.toAbsolutePath().toString();

            if (includeLinuxTools) {
                if (isIsoBmff(rawBytes) && runCli(List.of("heif-convert", "-q", "95", inPath, outPath))) {
                    byte[] out = readIfValidPng(outFile);
                    if (out != null) return out;
                }
                if (isWebp(rawBytes) && runCli(List.of("dwebp", "-quiet", inPath, "-o", outPath))) {
                    byte[] out = readIfValidPng(outFile);
                    if (out != null) return out;
                }
            }

            List<String> ffmpegCmd = new ArrayList<>();
            ffmpegCmd.add("ffmpeg");
            ffmpegCmd.add("-y");
            ffmpegCmd.add("-loglevel");
            ffmpegCmd.add("error");
            ffmpegCmd.add("-i");
            ffmpegCmd.add(inPath);
            if (maxDimension > 0) {
                ffmpegCmd.add("-vf");
                ffmpegCmd.add("scale='min(" + maxDimension + ",iw)':'min(" + maxDimension
                        + ",ih)':force_original_aspect_ratio=decrease");
            }
            ffmpegCmd.add("-frames:v");
            ffmpegCmd.add("1");
            ffmpegCmd.add(outPath);
            if (runCli(ffmpegCmd)) {
                byte[] out = readIfValidPng(outFile);
                if (out != null) return out;
            }

            for (String bin : includeLinuxTools ? new String[]{"magick", "convert"} : new String[]{"magick"}) {
                List<String> imCmd = new ArrayList<>();
                imCmd.add(bin);
                imCmd.add(inPath + "[0]");
                if (maxDimension > 0) {
                    imCmd.add("-resize");
                    imCmd.add(maxDimension + "x" + maxDimension + ">");
                }
                imCmd.add("PNG:" + outPath);
                if (runCli(imCmd)) {
                    byte[] out = readIfValidPng(outFile);
                    if (out != null) return out;
                }
            }
        } catch (IOException ignored) {
        } finally {
            deleteQuietly(inFile);
            deleteQuietly(outFile);
        }
        return null;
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

    private static byte[] readIfValidPng(Path file) {
        if (file == null) return null;
        try {
            if (!Files.isRegularFile(file)) return null;
            long size = Files.size(file);
            if (size <= 8 || size > MAX_OUTPUT_BYTES) return null;
            byte[] bytes = Files.readAllBytes(file);
            return isPng(bytes) ? bytes : null;
        } catch (IOException ignored) {
            return null;
        }
    }

    private static void deleteQuietly(Path p) {
        if (p == null) return;
        try {
            Files.deleteIfExists(p);
        } catch (IOException ignored) {}
    }

    // ===== 格式魔数探测（供单测和扩展名提示使用） =====

    /** 判断字节是否为 ISO BMFF（HEIC / HEIF / AVIF 等，偏移 4 字节为 {@code ftyp}）。 */
    public static boolean isIsoBmff(byte[] b) {
        return b != null && b.length >= 12
                && b[4] == 'f' && b[5] == 't' && b[6] == 'y' && b[7] == 'p';
    }

    /** 判断字节是否为 WebP（{@code RIFF....WEBP}）。 */
    public static boolean isWebp(byte[] b) {
        return b != null && b.length >= 12
                && b[0] == 'R' && b[1] == 'I' && b[2] == 'F' && b[3] == 'F'
                && b[8] == 'W' && b[9] == 'E' && b[10] == 'B' && b[11] == 'P';
    }

    /** 判断字节是否以合法 PNG 文件头开头。 */
    public static boolean isPng(byte[] b) {
        return b != null && b.length >= 8
                && (b[0] & 0xFF) == 0x89 && b[1] == 0x50 && b[2] == 0x4E && b[3] == 0x47
                && b[4] == 0x0D && b[5] == 0x0A && b[6] == 0x1A && b[7] == 0x0A;
    }

    /** 快速排除 HTML 错误页或 JSON 响应，避免无谓的跨进程编解码开销。 */
    public static boolean looksLikeTextOrHtml(byte[] b) {
        if (b == null || b.length == 0) return true;
        int i = 0;
        if (b.length >= 3 && (b[0] & 0xFF) == 0xEF && (b[1] & 0xFF) == 0xBB && (b[2] & 0xFF) == 0xBF) {
            i = 3;
        }
        while (i < b.length && i < 32) {
            int c = b[i] & 0xFF;
            if (c == ' ' || c == '\t' || c == '\r' || c == '\n') {
                i++;
                continue;
            }
            return c == '<' || c == '{' || c == '[';
        }
        return false;
    }

    public static String guessExtension(byte[] b) {
        if (isIsoBmff(b)) {
            String brand = new String(b, 8, 4, StandardCharsets.US_ASCII).toLowerCase(Locale.ROOT);
            if (brand.startsWith("avi")) return ".avif";
            return ".heic";
        }
        if (isWebp(b)) return ".webp";
        if (isPng(b)) return ".png";
        if (b != null && b.length >= 3 && (b[0] & 0xFF) == 0xFF && (b[1] & 0xFF) == 0xD8 && (b[2] & 0xFF) == 0xFF) {
            return ".jpg";
        }
        return ".img";
    }
}
