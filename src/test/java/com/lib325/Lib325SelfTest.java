package com.lib325;

import com.lib325.api.Lib325Api;
import com.lib325.api.OsThemeInfo;
import com.lib325.compat.modernui.ModernUiAccentProvider;
import com.lib325.os.OsThemeDetector;
import com.mcphone.modernui.api.compat.SystemAccentBridge;
import com.mcphone.modernui.api.compat.SystemAccentData;
import com.mcphone.modernui.api.compat.SystemAccentProvider;

import java.util.ServiceLoader;

public final class Lib325SelfTest {

    public static void main(String[] args) {
        testPublicApiAndParsers();
        testModernUiAdapterAndSpi();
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

    private static void assertTrue(boolean cond, String msg) {
        if (!cond) {
            throw new AssertionError(msg);
        }
    }
}
