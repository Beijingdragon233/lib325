# 325的神秘妙妙库 (`lib325`)

Optional universal client-side OS desktop integration library for Minecraft mods (MCphone ecosystem & any other compatible mods).

## What it provides

- **Public Java API (`com.lib325.api.Lib325Api`)**:
  - `Lib325Api.currentOsTheme()` / `refreshOsTheme()` / `detectOsTheme()` — read-only OS accent color & dark/light theme detection:
    - **Windows**: `reg query` on `HKCU\Software\Microsoft\Windows\DWM` (`AccentColor` / `ColorizationColor`), `Explorer\Accent` (`AccentColorMenu`), and `Themes\Personalize` (`AppsUseLightTheme`).
    - **macOS**: `defaults read -g` (`AppleInterfaceStyle`, `AppleAccentColor`).
    - **Linux (GNOME)**: `gsettings get org.gnome.desktop.interface` (`color-scheme`, `accent-color`).
  - `Lib325Api.currentMediaSession()` / `refreshMediaSession()` / `sendMediaAction()` / `seekMediaSession()` — cross-platform System Media Session Bridge:
    - **Windows 10/11**: persistent hidden WinRT SMTC (`GlobalSystemMediaTransportControlsSessionManager`) worker for Spotify, Apple Music, NetEase Cloud Music, QQ Music, browsers, etc.
    - **macOS**: AppleScript (`Music` / `Spotify`).
    - **Linux**: MPRIS (`playerctl`).
  - `Lib325Api.decodeImageToPng(byte[] rawBytes[, int maxDimension])` — OS-native image decoding (HEIC/HEIF, WebP, AVIF, JXL, etc. → PNG):
    - **Windows 10/11**: persistent hidden WinRT WIC (`Windows.Graphics.Imaging.BitmapDecoder` → `PngEncoderId`) worker with fallback to `ffmpeg` / `magick`.
    - **macOS**: built-in `/usr/bin/sips` with fallback to `ffmpeg` / `magick`.
    - **Linux**: `heif-convert`, `dwebp`, `ffmpeg`, `magick` / `convert`.
  - `Lib325Api.decodeAudioToWav(byte[] rawBytes, String hintExt)` / `decodeAudioFileToWav(Path)` — OS-native audio & video audio-track transcoding to 16-bit PCM WAV (MPEG-2 MP3, ALAC, WMA, AAC-HE, MP4 audio tracks, etc.):
    - **Windows 10/11**: persistent hidden WinRT `MediaTranscoder` worker with `ffmpeg` fallback.
    - **macOS**: built-in `/usr/bin/afconvert` with `ffmpeg` fallback.
    - **Linux**: `ffmpeg` / `sox`.
  - `Lib325Api.probeVideo(...)` / `extractVideoFramePng(...)` / `openVideoRgbaPipe(...)` — OS-native video probing, frame extraction, and optional `ffmpeg` real-time RGBA32 frame streaming:
    - **Windows 10/11**: persistent hidden WinRT `MediaComposition` worker (no external tools required for MP4/H.264/HEVC/VP9/AV1 probing & seeking) + optional `ffmpeg` high-FPS streaming.
    - **macOS / Linux**: `ffprobe` / `ffmpeg`.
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
