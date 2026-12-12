package com.lib325.os;

import com.lib325.api.OsThemeInfo;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 只读操作系统动态配色与深浅色模式探测器（支持 Windows / macOS / Linux GNOME）。
 *
 * <ul>
 *   <li>Windows：只读查询 {@code HKCU\Software\Microsoft\Windows\DWM\AccentColor}（ABGR 转 RGB，回退
 *       {@code AccentColorMenu} / {@code ColorizationColor}）与 {@code Themes\Personalize\AppsUseLightTheme}。</li>
 *   <li>macOS：只读查询 {@code AppleInterfaceStyle} 与 {@code AppleAccentColor}。</li>
 *   <li>Linux (GNOME)：只读查询 {@code gsettings} 的 {@code color-scheme} 与 {@code accent-color}。</li>
 * </ul>
 */
public final class OsThemeDetector {

    private static final Pattern REG_DWORD_PATTERN = Pattern.compile("REG_DWORD\\s+0x([0-9A-Fa-f]+)");
    private static final long CMD_TIMEOUT_MS = 1200L;

    private OsThemeDetector() {}

    public static OsThemeInfo detectNow() {
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        if (os.contains("win")) {
            return detectWindows();
        }
        if (os.contains("mac") || os.contains("darwin")) {
            return detectMacOs();
        }
        if (os.contains("nix") || os.contains("nux") || os.contains("aix")) {
            return detectLinux();
        }
        return OsThemeInfo.UNAVAILABLE;
    }

    // ===== Windows =====

    private static OsThemeInfo detectWindows() {
        String accentOut = runCommand("reg", "query",
                "HKCU\\Software\\Microsoft\\Windows\\DWM", "/v", "AccentColor");
        Integer accentRgb = parseWindowsDwmAccentAbgr(accentOut);
        if (isNullOrBlack(accentRgb)) {
            String menuOut = runCommand("reg", "query",
                    "HKCU\\Software\\Microsoft\\Windows\\CurrentVersion\\Explorer\\Accent", "/v", "AccentColorMenu");
            Integer menuRgb = parseWindowsDwmAccentAbgr(menuOut);
            if (!isNullOrBlack(menuRgb)) accentRgb = menuRgb;
        }
        if (isNullOrBlack(accentRgb)) {
            String colorOut = runCommand("reg", "query",
                    "HKCU\\Software\\Microsoft\\Windows\\DWM", "/v", "ColorizationColor");
            Integer colorRgb = parseWindowsDwmColorizationArgb(colorOut);
            if (!isNullOrBlack(colorRgb)) accentRgb = colorRgb;
        }

        String themeOut = runCommand("reg", "query",
                "HKCU\\Software\\Microsoft\\Windows\\CurrentVersion\\Themes\\Personalize",
                "/v", "AppsUseLightTheme");
        Boolean light = parseWindowsLightTheme(themeOut);

        if (isNullOrBlack(accentRgb) && light == null) {
            return OsThemeInfo.UNAVAILABLE;
        }
        int rgb = !isNullOrBlack(accentRgb) ? (0xFF000000 | (accentRgb & 0x00FFFFFF)) : 0xFF0078D4;
        boolean isLight = light != null && light;
        return new OsThemeInfo(true, "windows", rgb, isLight);
    }

    private static boolean isNullOrBlack(Integer argb) {
        return argb == null || (argb & 0x00FFFFFF) == 0;
    }

    /**
     * 解析 Windows {@code DWM\AccentColor} 输出（REG_DWORD 为 0xAABBGGRR 小端序，转换为 0xFFRRGGBB）。
     */
    public static Integer parseWindowsDwmAccentAbgr(String regOutput) {
        Long dword = parseFirstRegDword(regOutput);
        if (dword == null) return null;
        int abgr = (int) (dword & 0xFFFFFFFFL);
        int r = abgr & 0xFF;
        int g = (abgr >>> 8) & 0xFF;
        int b = (abgr >>> 16) & 0xFF;
        return 0xFF000000 | (r << 16) | (g << 8) | b;
    }

    /**
     * 解析 Windows {@code DWM\ColorizationColor} 输出（REG_DWORD 为 0xAARRGGBB）。
     */
    public static Integer parseWindowsDwmColorizationArgb(String regOutput) {
        Long dword = parseFirstRegDword(regOutput);
        if (dword == null) return null;
        return 0xFF000000 | (int) (dword & 0x00FFFFFFL);
    }

    /** 解析 Windows {@code AppsUseLightTheme}（0x1 = 浅色，0x0 = 深色）。 */
    public static Boolean parseWindowsLightTheme(String regOutput) {
        Long dword = parseFirstRegDword(regOutput);
        if (dword == null) return null;
        return dword != 0L;
    }

    private static Long parseFirstRegDword(String text) {
        if (text == null || text.isEmpty()) return null;
        Matcher m = REG_DWORD_PATTERN.matcher(text);
        if (!m.find()) return null;
        try {
            return Long.parseLong(m.group(1), 16);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    // ===== macOS =====

    private static OsThemeInfo detectMacOs() {
        String style = runCommand("defaults", "read", "-g", "AppleInterfaceStyle");
        boolean light = style == null || !style.toLowerCase(Locale.ROOT).contains("dark");
        String accentRaw = runCommand("defaults", "read", "-g", "AppleAccentColor");
        int rgb = parseMacOsAccent(accentRaw);
        return new OsThemeInfo(true, "macos", rgb, light);
    }

    public static int parseMacOsAccent(String accentRaw) {
        int rgb = 0xFF0A84FF;
        if (accentRaw == null) return rgb;
        return switch (accentRaw.trim()) {
            case "-1" -> 0xFF8E8E93;
            case "0" -> 0xFFFF3B30;
            case "1" -> 0xFFFF9500;
            case "2" -> 0xFFFFCC00;
            case "3" -> 0xFF34C759;
            case "4" -> 0xFF007AFF;
            case "5" -> 0xFFAF52DE;
            case "6" -> 0xFFFF2D55;
            default -> rgb;
        };
    }

    // ===== Linux (GNOME) =====

    private static OsThemeInfo detectLinux() {
        String scheme = runCommand("gsettings", "get", "org.gnome.desktop.interface", "color-scheme");
        String accent = runCommand("gsettings", "get", "org.gnome.desktop.interface", "accent-color");
        if (scheme == null && accent == null) {
            return OsThemeInfo.UNAVAILABLE;
        }
        boolean light = scheme == null || !scheme.toLowerCase(Locale.ROOT).contains("dark");
        int rgb = parseGnomeAccent(accent);
        return new OsThemeInfo(true, "linux", rgb, light);
    }

    public static int parseGnomeAccent(String accentRaw) {
        int rgb = 0xFF3584E4;
        if (accentRaw == null) return rgb;
        String clean = accentRaw.replace("'", "").trim().toLowerCase(Locale.ROOT);
        return switch (clean) {
            case "teal" -> 0xFF2190A4;
            case "green" -> 0xFF3A944A;
            case "yellow" -> 0xFFC88800;
            case "orange" -> 0xFFED5B00;
            case "red" -> 0xFFE62D42;
            case "pink" -> 0xFFD56199;
            case "purple" -> 0xFF9141AC;
            case "slate" -> 0xFF6F8396;
            default -> rgb;
        };
    }

    private static String runCommand(String... cmd) {
        Process process = null;
        try {
            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.redirectErrorStream(true);
            process = pb.start();
            boolean finished = process.waitFor(CMD_TIMEOUT_MS, TimeUnit.MILLISECONDS);
            if (!finished) {
                process.destroyForcibly();
                return null;
            }
            if (process.exitValue() != 0) {
                return null;
            }
            StringBuilder sb = new StringBuilder();
            try (BufferedReader br = new BufferedReader(
                    new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) {
                    sb.append(line).append('\n');
                }
            }
            return sb.toString();
        } catch (Throwable ignored) {
            return null;
        } finally {
            if (process != null && process.isAlive()) {
                process.destroyForcibly();
            }
        }
    }
}
