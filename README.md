# Native Video, GIF & APNG Live Wallpaper

[![Android API](https://img.shields.io/badge/Android-API%2024--36-3DDC84?logo=android&logoColor=white)](https://developer.android.com/about/versions/nougat)
[![Dependencies](https://img.shields.io/badge/Dependencies-Zero%20(100%25%20Native)-blue)](#architecture--zero-dependency-design)
[![Permissions](https://img.shields.io/badge/Permissions-Zero-success)](#privacy--security)
[![License: MIT](https://img.shields.io/badge/License-MIT-yellow.svg)](LICENSE)

> **100% pure-native Android Live Wallpaper** (`com.onelayf.animatedwallpaper`) supporting **Video**, **GIF**, and **APNG** with ultra-low CPU usage, zero third-party dependencies, zero dangerous permissions, true edge-to-edge display cutout rendering, and interactive overflow repositioning.
>
> *Türkçe özet:* Tamamen native Android API'leri ile geliştirilmiş; harici bağımlılık ve izin gerektirmeyen, kamera çentiği ile sistem çubuklarının arkasına taşarak tam ekran oynatma ve taşan alanı kaydırarak konumlandırma sunan **Video, GIF ve APNG** canlı duvar kağıdı uygulamasıdır.

---

## Features

- **Zero Dependencies (`dependencies { }`)**: Built exclusively on Android framework APIs (`WallpaperService`, `MediaPlayer`, `MediaExtractor`, `MediaMuxer`, `MediaCodec`, `SurfaceTexture`, `EGL14`, `OpenGL ES 2.0`) and Java 11 — no AndroidX, no Material, no ExoPlayer/Media3, no Kotlin runtime.
- **Zero Dangerous Permissions**: Declares **0** `<uses-permission>` entries in `AndroidManifest.xml`. Uses Storage Access Framework (`ACTION_OPEN_DOCUMENT`) to import media into app-private storage (`getFilesDir()`), eliminating background URI permission expiration and scoped-storage violations.
- **Ultra-Low CPU & Battery Usage**:
  - **Lossless Audio Stripping**: `VideoImporter` remuxes video files with `MediaExtractor` + `MediaMuxer` keeping only the video stream (with automatic raw-stream copy fallback for non-MP4 containers), so `MediaPlayer` never starts an audio decoder or touches `AudioFlinger`/AudioFocus.
  - **Event-Driven Zero-Copy OpenGL ES 2.0**: Hardware-decoded frames flow directly into `GL_TEXTURE_EXTERNAL_OES` via `SurfaceTexture` and render onto a single quad on a dedicated `HandlerThread` only when `OnFrameAvailableListener` fires — no polling loops, no per-frame allocations.
  - **Instant Pause on Hide**: Calls `MediaPlayer.pause()` immediately in `onVisibilityChanged(false)` and disables unused touch/offset wallpaper IPC.
- **Native GIF & APNG Support**:
  - Pure-Java `GifDecoder` (GIF87a/89a LZW, interlacing, transparency, all disposal modes) and `ApngParser` + `ApngDecoder` (`acTL`/`fcTL`/`fdAT` parsing, CRC32 frame synthesis, `SOURCE`/`OVER` blend & disposal compositing).
  - Decoded frames are hardware-encoded once at import time via `MediaCodec` (`video/avc`) + `EGL14` + `EGLExt.eglPresentationTimeANDROID` into a silent `.mp4`, giving GIFs and APNGs the exact same hardware-decoded runtime efficiency as videos.
- **True Full-Screen Edge-to-Edge & Cutout Support**:
  - Renders across 100% of physical display bounds behind the status bar, navigation bar, and camera punch-hole/notch (`LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS` on API 30+, `SHORT_EDGES` on API 28–29).
  - Tap the preview surface anytime to hide/show the floating HUD and inspect the true full-screen output.
- **4 Scaling Modes + Overflow Drag-Panning**:
  - **Fill** *(default)*: Zooms in to cover every pixel behind bars and cutouts with zero black bars; GPU frustum clips overflow cleanly.
  - **Fit**: Fits the entire frame inside the screen while preserving aspect ratio.
  - **Stretch**: Stretches independently to touch all screen edges.
  - **Original**: Renders native 1:1 pixels centered on the display.
  - **Overflow Repositioning**: When `Fill` or `Original` overflows horizontally and/or vertically, drag the preview directly to reposition the crop along the overflowing axis/axes (`↔`, `↕`, `✥`). Offsets are mathematically clamped so black bars can never appear, synced live to the active wallpaper engine, and resettable with one tap (**Center / Ortala**).
- **Bilingual UI**: Built-in English (`values/strings.xml`) and Turkish (`values-tr/strings.xml`) localization.

---

## Architecture & Project Structure

```text
app/src/main/java/com/onelayf/animatedwallpaper/
├── MainActivity.java            # Edge-to-edge preview UI, SAF picker, drag-pan & HUD controls
├── VideoWallpaperService.java   # Pure WallpaperService.Engine synced live via WallpaperConfig
├── VideoPlaybackController.java # Dedicated HandlerThread orchestrating MediaPlayer + EGL/GL
├── VideoGlRenderer.java         # Zero-copy OES SurfaceTexture -> GLES 2.0 quad + uScale/uOffset
├── ScaleCalculator.java         # Pure-Java aspect math, clamped overflow pan & rotation fallback
├── ScaleMode.java               # FILL, FIT, STRETCH, ORIGINAL enum
├── WallpaperConfig.java         # SharedPreferences + in-process CopyOnWriteArrayList observer hub
├── VideoImporter.java           # Magic-header detection, video audio-strip remux & GIF/APNG pipeline
├── GifDecoder.java              # Pure-Java GIF87a/89a streaming decoder
├── ApngParser.java              # Pure-Java APNG 1.0 chunk parser & standalone PNG synthesizer
├── ApngDecoder.java             # Android Bitmap compositing wrapper for APNG frames
└── AnimatedToMp4Encoder.java    # One-time MediaCodec + EGL14 + MediaMuxer hardware H.264 encoder

app/src/test/java/com/onelayf/animatedwallpaper/
├── ScaleCalculatorTest.java     # Pure-JVM unit tests (scaling, panning bounds, drag deltas, rotation)
└── AnimatedDecodersTest.java    # Pure-JVM unit tests (synthetic GIF89a & APNG parsing/CRC32/decoding)
```

---

## Privacy & Security

| Guarantee | Details |
| :--- | :--- |
| **Permissions** | **None** (`aapt2 dump permissions` outputs only `package: com.onelayf.animatedwallpaper`) |
| **Network** | Zero `INTERNET` permission; completely offline |
| **File Access** | Storage Access Framework (`ACTION_OPEN_DOCUMENT`) copies media into private `filesDir` |
| **Audio Focus** | Never requested; video audio tracks are stripped at import and player volume is `0f` |

---

## Build & Install

### Option A: Zero-Dependency Direct SDK Build (PowerShell / Windows)

Requires only an Android SDK (`platforms/android-*` + `build-tools/*`) and JDK 11+:

```powershell
powershell -ExecutionPolicy Bypass -File ".\build-apk.ps1"
```

This runs both pure-JVM unit test suites (`ScaleCalculatorTest` + `AnimatedDecodersTest`), compiles resources with `aapt2`, compiles Java 11 sources with `-Xlint:all`, converts bytecode with `d8 --min-api 24`, aligns with `zipalign`, signs with `apksigner`, verifies zero permissions, and produces:

```text
build\NativeVideoWallpaper-debug.apk
```

Install on a connected device via ADB:

```powershell
adb install -r "build\NativeVideoWallpaper-debug.apk"
```

### Option B: Android Studio / Gradle

Open the project root in Android Studio (or run `./gradlew assembleDebug` if Gradle is installed locally). Note that `local.properties` is git-ignored so each environment configures its own `sdk.dir`.

---

## License

Released under the [MIT License](LICENSE).
