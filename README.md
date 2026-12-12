# 325的神秘妙妙库 (`lib325`)

Optional universal client-side OS desktop integration library for Minecraft mods (MCphone ecosystem & any other compatible mods).

## What it provides

- **Public Java API (`com.lib325.api.Lib325Api`)**:
  - `Lib325Api.currentOsTheme()` / `refreshOsTheme()` / `detectOsTheme()` — read-only OS accent color & dark/light theme detection:
    - **Windows**: `reg query` on `HKCU\Software\Microsoft\Windows\DWM` (`AccentColor` / `ColorizationColor`), `Explorer\Accent` (`AccentColorMenu`), and `Themes\Personalize` (`AppsUseLightTheme`).
    - **macOS**: `defaults read -g` (`AppleInterfaceStyle`, `AppleAccentColor`).
    - **Linux (GNOME)**: `gsettings get org.gnome.desktop.interface` (`color-scheme`, `accent-color`).
- **Built-in Soft Adapters**:
  - Automatically registers `SystemAccentProvider` for `MCphone Modern UI` (`mcphonemodernui`) when installed, with zero hard dependency.

No network calls, no writing to OS registry/settings, no executable downloads, and zero `net.minecraft.*` internals required.

## Compatibility

A single universal JAR (`Java 17+`) supports **Fabric**, **NeoForge**, and **Forge** across **Minecraft 1.20.1 – 26.4+**.

## Build & Self-Test

```bash
./gradlew check build
```

Output JAR: `build/libs/lib325-<version>-universal.jar`.
