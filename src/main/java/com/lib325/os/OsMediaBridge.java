package com.lib325.os;

import com.lib325.api.MediaControlAction;
import com.lib325.api.MediaSessionInfo;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

/**
 * 跨平台系统媒体会话桥接器：
 * <ul>
 *   <li><b>Windows 10/11</b>：使用标准 WinRT {@code GlobalSystemMediaTransportControlsSessionManager}（SMTC），
 *       常驻单个轻量守护 PowerShell 工作进程（按需懒启动、JVM 退出自动销毁），单次查询/控播延迟仅数十毫秒；
 *       自动兼容本机 Spotify、Apple Music、网易云音乐、QQ 音乐与浏览器媒体会话（含封面缩略图）。</li>
 *   <li><b>macOS</b>：通过 {@code osascript} 与 Apple Music ({@code Music}) / {@code Spotify} 通信。</li>
 *   <li><b>Linux</b>：通过标准 MPRIS ({@code playerctl}) 读取与控制媒体会话。</li>
 * </ul>
 */
public final class OsMediaBridge {

    private static final long CMD_TIMEOUT_MS = 2500L;
    private static final Object WIN_LOCK = new Object();
    private static volatile Process winWorker;
    private static volatile BufferedWriter winStdin;
    private static volatile BufferedReader winStdout;
    private static volatile boolean shutdownHookRegistered;

    /**
     * Windows SMTC 常驻脚本（UTF-8 行协议）：
     *   输入：QUERY | CMD PLAY/PAUSE/TOGGLE/STOP/NEXT/PREV | SEEK <ms> | QUIT
     *   输出：OK|<appId>|<status>|<titleB64>|<artistB64>|<albumB64>|<posMs>|<durMs>|<thumbB64> 或 NONE / ACT:1 / ACT:0
     */
    private static final String WINDOWS_SMTC_SCRIPT = String.join("\n",
            "$OutputEncoding = [System.Text.Encoding]::UTF8",
            "[Console]::InputEncoding = [System.Text.Encoding]::UTF8",
            "[Console]::OutputEncoding = [System.Text.Encoding]::UTF8",
            "Add-Type -AssemblyName System.Runtime.WindowsRuntime | Out-Null",
            "$asTaskGeneric = ([System.WindowsRuntimeSystemExtensions].GetMethods() | Where-Object { $_.Name -eq 'AsTask' -and $_.GetParameters().Count -eq 1 -and $_.GetParameters()[0].ParameterType.Name -eq 'IAsyncOperation`1' })[0]",
            "function Await-Op($op, $resType) {",
            "  $m = $asTaskGeneric.MakeGenericMethod($resType)",
            "  $t = $m.Invoke($null, @($op))",
            "  $t.Wait(1500) | Out-Null",
            "  return $t.Result",
            "}",
            "[void][Windows.Media.Control.GlobalSystemMediaTransportControlsSessionManager, Windows.Media.Control, ContentType=WindowsRuntime]",
            "[void][Windows.Storage.Streams.DataReader, Windows.Storage.Streams, ContentType=WindowsRuntime]",
            "$mgr = Await-Op ([Windows.Media.Control.GlobalSystemMediaTransportControlsSessionManager]::RequestAsync()) ([Windows.Media.Control.GlobalSystemMediaTransportControlsSessionManager])",
            "function B64([string]$s) { if ([string]::IsNullOrEmpty($s)) { return '' }; return [Convert]::ToBase64String([System.Text.Encoding]::UTF8.GetBytes($s)) }",
            "$lastThumbKey = ''",
            "$lastThumbB64 = ''",
            "[Console]::Out.WriteLine('READY')",
            "[Console]::Out.Flush()",
            "while (($line = [Console]::In.ReadLine()) -ne $null) {",
            "  $cmd = $line.Trim()",
            "  if ($cmd -eq 'QUIT') { break }",
            "  try {",
            "    $sess = $mgr.GetCurrentSession()",
            "    if ($null -eq $sess) { [Console]::Out.WriteLine('NONE'); [Console]::Out.Flush(); continue }",
            "    if ($cmd -eq 'QUERY') {",
            "      $props = Await-Op ($sess.TryGetMediaPropertiesAsync()) ([Windows.Media.Control.GlobalSystemMediaTransportControlsSessionMediaProperties])",
            "      $pb = $sess.GetPlaybackInfo()",
            "      $tl = $sess.GetTimelineProperties()",
            "      $appId = '' + $sess.SourceAppUserModelId",
            "      $st = '' + $pb.PlaybackStatus",
            "      $title = if ($props) { '' + $props.Title } else { '' }",
            "      $artist = if ($props) { '' + $props.Artist } else { '' }",
            "      $album = if ($props) { '' + $props.AlbumTitle } else { '' }",
            "      $posMs = if ($tl) { [long]$tl.Position.TotalMilliseconds } else { 0 }",
            "      $durMs = if ($tl) { [long]$tl.EndTime.TotalMilliseconds } else { 0 }",
            "      $tKey = $appId + '|' + $title + '|' + $artist",
            "      if ($tKey -ne $lastThumbKey) {",
            "        $lastThumbKey = $tKey",
            "        $lastThumbB64 = ''",
            "        if ($props -and $props.Thumbnail) {",
            "          try {",
            "            $stream = Await-Op ($props.Thumbnail.OpenReadAsync()) ([Windows.Storage.Streams.IRandomAccessStreamWithContentType])",
            "            if ($stream -and $stream.Size -gt 0 -and $stream.Size -le 1048576) {",
            "              $sz = [uint32]$stream.Size",
            "              $dr = New-Object Windows.Storage.Streams.DataReader($stream.GetInputStreamAt(0))",
            "              $loadTask = [System.WindowsRuntimeSystemExtensions]::AsTask($dr.LoadAsync($sz))",
            "              $loadTask.Wait(1000) | Out-Null",
            "              $buf = New-Object byte[] $sz",
            "              $dr.ReadBytes($buf)",
            "              $lastThumbB64 = [Convert]::ToBase64String($buf)",
            "              $dr.Dispose()",
            "            }",
            "            if ($stream) { $stream.Dispose() }",
            "          } catch {}",
            "        }",
            "      }",
            "      [Console]::Out.WriteLine(('OK|' + (B64 $appId) + '|' + $st + '|' + (B64 $title) + '|' + (B64 $artist) + '|' + (B64 $album) + '|' + $posMs + '|' + $durMs + '|' + $lastThumbB64))",
            "    } elseif ($cmd.StartsWith('CMD ')) {",
            "      $act = $cmd.Substring(4).Trim()",
            "      $op = switch ($act) {",
            "        'PLAY' { $sess.TryPlayAsync() }",
            "        'PAUSE' { $sess.TryPauseAsync() }",
            "        'TOGGLE_PLAY_PAUSE' { $sess.TryTogglePlayPauseAsync() }",
            "        'STOP' { $sess.TryStopAsync() }",
            "        'NEXT' { $sess.TrySkipNextAsync() }",
            "        'PREVIOUS' { $sess.TrySkipPreviousAsync() }",
            "        default { $null }",
            "      }",
            "      $ok = $false",
            "      if ($op) { $ok = Await-Op $op ([bool]) }",
            "      [Console]::Out.WriteLine($(if ($ok) { 'ACT:1' } else { 'ACT:0' }))",
            "    } elseif ($cmd.StartsWith('SEEK ')) {",
            "      $ms = [long]$cmd.Substring(5).Trim()",
            "      $ticks = $ms * 10000L",
            "      $ok = Await-Op ($sess.TryChangePlaybackPositionAsync($ticks)) ([bool])",
            "      [Console]::Out.WriteLine($(if ($ok) { 'ACT:1' } else { 'ACT:0' }))",
            "    } else {",
            "      [Console]::Out.WriteLine('ACT:0')",
            "    }",
            "  } catch {",
            "    [Console]::Out.WriteLine('NONE')",
            "  }",
            "  [Console]::Out.Flush()",
            "}"
    );

    private OsMediaBridge() {}

    public static MediaSessionInfo queryNow() {
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        if (os.contains("win")) return queryWindows();
        if (os.contains("mac") || os.contains("darwin")) return queryMacOs();
        if (os.contains("nix") || os.contains("nux")) return queryLinux();
        return MediaSessionInfo.UNAVAILABLE;
    }

    public static boolean sendAction(MediaControlAction action) {
        if (action == null) return false;
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        if (os.contains("win")) return sendWindowsCommand("CMD " + action.name());
        if (os.contains("mac") || os.contains("darwin")) return sendMacAction(action);
        if (os.contains("nix") || os.contains("nux")) return sendLinuxAction(action);
        return false;
    }

    public static boolean seekTo(long positionMs) {
        long clamped = Math.max(0L, positionMs);
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        if (os.contains("win")) return sendWindowsCommand("SEEK " + clamped);
        if (os.contains("nix") || os.contains("nux")) {
            String sec = String.format(Locale.ROOT, "%.3f", clamped / 1000.0);
            return runOneShot("playerctl", "position", sec) != null;
        }
        return false;
    }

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

    // ===== Windows SMTC 常驻桥 =====

    private static MediaSessionInfo queryWindows() {
        String resp = sendWindowsRaw("QUERY");
        if (resp == null || !resp.startsWith("OK|")) {
            return MediaSessionInfo.UNAVAILABLE;
        }
        return parseWindowsQueryLine(resp, System.currentTimeMillis());
    }

    private static boolean sendWindowsCommand(String line) {
        String resp = sendWindowsRaw(line);
        return "ACT:1".equals(resp);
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
                WINDOWS_SMTC_SCRIPT.getBytes(StandardCharsets.UTF_16LE));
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
            throw new IOException("Windows SMTC worker failed to start: " + ready);
        }
        winWorker = p;
        winStdin = in;
        winStdout = out;
        if (!shutdownHookRegistered) {
            shutdownHookRegistered = true;
            Runtime.getRuntime().addShutdownHook(new Thread(OsMediaBridge::shutdown, "lib325-media-shutdown"));
        }
    }

    /** 解析 Windows SMTC 协议返回行（供单元测试直接验证）。 */
    public static MediaSessionInfo parseWindowsQueryLine(String line, long capturedAtMs) {
        if (line == null || !line.startsWith("OK|")) return MediaSessionInfo.UNAVAILABLE;
        String[] parts = line.split("\\|", -1);
        if (parts.length < 9) return MediaSessionInfo.UNAVAILABLE;
        String appId = decodeB64Utf8(parts[1]);
        MediaSessionInfo.PlaybackStatus status = parseStatus(parts[2]);
        String title = decodeB64Utf8(parts[3]);
        String artist = decodeB64Utf8(parts[4]);
        String album = decodeB64Utf8(parts[5]);
        long posMs = parseLongSafe(parts[6]);
        long durMs = parseLongSafe(parts[7]);
        byte[] thumb = decodeB64Bytes(parts[8]);
        return new MediaSessionInfo(true, "windows", appId, status, title, artist, album,
                posMs, durMs, thumb, capturedAtMs);
    }

    // ===== Linux MPRIS (playerctl) =====

    private static MediaSessionInfo queryLinux() {
        String out = runOneShot("playerctl", "metadata", "--format",
                "{{playerName}}|{{status}}|{{title}}|{{artist}}|{{album}}|{{position}}|{{mpris:length}}");
        if (out == null || out.isBlank()) return MediaSessionInfo.UNAVAILABLE;
        return parseLinuxPlayerctlLine(out.trim(), System.currentTimeMillis());
    }

    public static MediaSessionInfo parseLinuxPlayerctlLine(String line, long capturedAtMs) {
        if (line == null || line.isBlank()) return MediaSessionInfo.UNAVAILABLE;
        String[] p = line.split("\\|", -1);
        if (p.length < 7) return MediaSessionInfo.UNAVAILABLE;
        long posUs = parseLongSafe(p[5]);
        long durUs = parseLongSafe(p[6]);
        return new MediaSessionInfo(true, "linux", p[0], parseStatus(p[1]), p[2], p[3], p[4],
                posUs / 1000L, durUs / 1000L, new byte[0], capturedAtMs);
    }

    private static boolean sendLinuxAction(MediaControlAction action) {
        String sub = switch (action) {
            case PLAY -> "play";
            case PAUSE -> "pause";
            case TOGGLE_PLAY_PAUSE -> "play-pause";
            case STOP -> "stop";
            case NEXT -> "next";
            case PREVIOUS -> "previous";
        };
        return runOneShot("playerctl", sub) != null;
    }

    // ===== macOS AppleScript (Music / Spotify) =====

    private static MediaSessionInfo queryMacOs() {
        String script = "if application \"Spotify\" is running then\n"
                + "  tell application \"Spotify\" to return \"Spotify|\" & (player state as string) & \"|\" & (name of current track) & \"|\" & (artist of current track) & \"|\" & (album of current track) & \"|\" & (round ((player position) * 1000)) & \"|\" & (duration of current track)\n"
                + "else if application \"Music\" is running then\n"
                + "  tell application \"Music\" to return \"Music|\" & (player state as string) & \"|\" & (name of current track) & \"|\" & (artist of current track) & \"|\" & (album of current track) & \"|\" & (round ((player position) * 1000)) & \"|\" & (round ((duration of current track) * 1000))\n"
                + "end if";
        String out = runOneShot("osascript", "-e", script);
        if (out == null || out.isBlank()) return MediaSessionInfo.UNAVAILABLE;
        String[] p = out.trim().split("\\|", -1);
        if (p.length < 7) return MediaSessionInfo.UNAVAILABLE;
        return new MediaSessionInfo(true, "macos", p[0], parseStatus(p[1]), p[2], p[3], p[4],
                parseLongSafe(p[5]), parseLongSafe(p[6]), new byte[0], System.currentTimeMillis());
    }

    private static boolean sendMacAction(MediaControlAction action) {
        String verb = switch (action) {
            case PLAY -> "play";
            case PAUSE -> "pause";
            case TOGGLE_PLAY_PAUSE -> "playpause";
            case STOP -> "stop";
            case NEXT -> "next track";
            case PREVIOUS -> "previous track";
        };
        String script = "if application \"Spotify\" is running then\n"
                + "  tell application \"Spotify\" to " + verb + "\n"
                + "else if application \"Music\" is running then\n"
                + "  tell application \"Music\" to " + verb + "\n"
                + "end if";
        return runOneShot("osascript", "-e", script) != null;
    }

    // ===== 工具方法 =====

    public static MediaSessionInfo.PlaybackStatus parseStatus(String raw) {
        if (raw == null || raw.isBlank()) return MediaSessionInfo.PlaybackStatus.UNKNOWN;
        String s = raw.trim().toUpperCase(Locale.ROOT);
        if (s.contains("PLAY")) return MediaSessionInfo.PlaybackStatus.PLAYING;
        if (s.contains("PAUS")) return MediaSessionInfo.PlaybackStatus.PAUSED;
        if (s.contains("STOP")) return MediaSessionInfo.PlaybackStatus.STOPPED;
        if (s.contains("CLOS")) return MediaSessionInfo.PlaybackStatus.CLOSED;
        if (s.contains("OPEN")) return MediaSessionInfo.PlaybackStatus.OPENED;
        if (s.contains("CHANG")) return MediaSessionInfo.PlaybackStatus.CHANGING;
        return MediaSessionInfo.PlaybackStatus.UNKNOWN;
    }

    private static String decodeB64Utf8(String b64) {
        if (b64 == null || b64.isEmpty()) return "";
        try {
            return new String(Base64.getDecoder().decode(b64), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            return "";
        }
    }

    private static byte[] decodeB64Bytes(String b64) {
        if (b64 == null || b64.isEmpty()) return new byte[0];
        try {
            return Base64.getDecoder().decode(b64);
        } catch (IllegalArgumentException e) {
            return new byte[0];
        }
    }

    private static long parseLongSafe(String raw) {
        if (raw == null || raw.isBlank()) return 0L;
        try {
            return Long.parseLong(raw.trim());
        } catch (NumberFormatException e) {
            return 0L;
        }
    }

    private static String runOneShot(String... cmd) {
        Process p = null;
        try {
            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.redirectErrorStream(true);
            p = pb.start();
            StringBuilder sb = new StringBuilder();
            try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = r.readLine()) != null) {
                    if (sb.length() > 0) sb.append('\n');
                    sb.append(line);
                }
            }
            if (!p.waitFor(CMD_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                p.destroyForcibly();
                return null;
            }
            return p.exitValue() == 0 ? sb.toString() : null;
        } catch (Exception e) {
            if (p != null) p.destroyForcibly();
            return null;
        }
    }
}
