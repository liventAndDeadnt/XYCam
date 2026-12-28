<div align="center">

<img src="docs/assets/xycam-logo.png" alt="XYCam Logo" width="112" height="112" />

# XYCam

**Capture Landscape (16:9) and Portrait (9:16) photos and videos simultaneously from a single camera session.**

[![Android API 29+](https://img.shields.io/badge/Android-API%2029%2B-12D6A0?logo=android&logoColor=white)](https://developer.android.com)
[![Kotlin 2.0](https://img.shields.io/badge/Kotlin-2.0-7F52FF?logo=kotlin&logoColor=white)](https://kotlinlang.org)
[![OpenGL ES 3.0](https://img.shields.io/badge/OpenGL%20ES-3.0-5586A4?logo=opengl&logoColor=white)](https://www.khronos.org/opengles/)
[![APK Size](https://img.shields.io/badge/Release%20APK-~1.2%20MB-12D6A0)](https://github.com/liventAndDeadnt/XYCam/releases)
[![License: MIT](https://img.shields.io/badge/License-MIT-FFFFFF.svg)](LICENSE)

Ad-free, open-source, zero-bloat native Android camera built with **Kotlin**, **Camera2**, **OpenGL ES 3.0**, and **MediaCodec**.

</div>

---

## Screenshots

| Overlay (Both) | Split Preview | Video Quality Sheet | Pro Mode |
| :---: | :---: | :---: | :---: |
| ![Overlay Both](docs/screenshots/01-overlay-both.png) | ![Split Preview](docs/screenshots/02-split-preview.png) | ![Video Quality](docs/screenshots/03-video-quality.png) | ![Pro Mode](docs/screenshots/04-pro-mode.png) |

---

## Why XYCam?

Most dual-orientation camera apps lock basic recording behind paywalls, subscriptions, watermarks, or heavy cross-platform runtimes. XYCam is engineered from scratch in pure native Android:

- **100% Free & Open Source** — No ads, no subscriptions, no accounts, no internet or GPS permissions.
- **Ultra-Small Binary (~1.2 MB Release APK)** — Pure Android Views + ViewBinding + R8 full mode, no Jetpack Compose, no FFmpeg, no Material bloat.
- **Zero-Copy GPU Pipeline** — A single 4:3 *Open-Gate* `SurfaceTexture` fans out in one OpenGL ES 3.0 pass to preview and up to two hardware `MediaCodec` video encoders plus one shared 48 kHz AAC audio encoder.
- **Gravity-Aware Upright Output** — Hold vertically or horizontally; Landscape (`16:9`) and Portrait (`9:16`) outputs stay upright relative to gravity.

---

## Features

### Capture & Framing
- **3 Output Modes**: **Both** (`16:9` + `9:16` simultaneously), **Landscape** (`16:9`), and **Portrait** (`9:16`).
- **3 Preview Layouts**:
  - **Overlay** — Unified 4:3 Open-Gate preview with `Landscape 16:9` (Mint Teal) and `Portrait 9:16` (Pure White) framing guides.
  - **Portrait top** — Split live preview (`9:16` on top, `16:9` on bottom) rendered on a single `SurfaceView` via dual `glViewport`.
  - **Landscape top** — Split live preview (`16:9` on top, `9:16` on bottom).
- **Movable Landscape Frame (`↕`)**: Drag the vertical pan handle on the `16:9` frame up or down (even live while recording video, and reflected in dual photo crops); double-tap to re-center.

### Video & Photo Engine
- **Dynamic Video Quality Picker**: Bottom sheet showing `720p`, `1080p`, and `4K` at `30 fps` / `60 fps`, automatically validated against live Camera2 + `MediaCodec` capabilities (per camera and for concurrent Both mode), with real-time MB/min estimates and transparent actual sensor crop dimensions.
- **Zero-Blink Resolution Switching**: Keeps the 4:3 Open-Gate stream alive when changing video resolutions.
- **Hardware H.265 (HEVC) & H.264 (AVC)**: Configurable bitrate quality (`Standard` / `High` / `Max`), glitch-free **Pause / Resume** with normalized audio-video PTS sync, automatic portrait-encoder orientation-hint fallback, and `<0.5s` short-recording protection.
- **Fast Dual Photo Capture**: Uses `BitmapRegionDecoder` directly on full-resolution 4:3 JPEGs with EXIF orientation and front-camera mirror handling (GPS tags stripped).

### Pro Mode & Viewfinder Tools
- **Pro Mode**: Hardware-backed manual **ISO**, **Shutter Speed** (auto-capped to frame rate in Video mode), **Manual Focus**, **White Balance**, and **AE/AF Lock**.
- **Viewfinder Utilities**: Dynamic lens switcher (`0.6x`, `1x`, `2x+`), Tap-to-Focus + vertical EV slider, Pinch-to-Zoom, Flash/Torch, `3s`/`10s` countdown timer (Photo & Video), volume-key shutter/zoom, 6 Canvas composition guides (Rule of Thirds, Golden Ratio, Fibonacci Spiral, Crosshair, Diagonal, Safe Area), and flat-aware Horizon Level indicator.
- **Live Hardware Diagnostics**: Inspect detected HEVC/AVC encoders, concurrent dual-video limits, and physical/logical camera lenses in Settings.

---

## Architecture

```mermaid
flowchart LR
    Sensor["Camera2 Sensor\n(4:3 Open-Gate Stream)"] -->|"Zero-Copy SurfaceTexture"| OES["GPU Texture\n(GL_TEXTURE_EXTERNAL_OES)"]
    OES --> GL["OpenGL ES 3.0 Renderer\n(GLThread)"]

    GL -->|"Overlay or Dual Split Viewport"| Preview["SurfaceView\n+ CameraOverlayView"]
    GL -->|"Crop Matrix X (16:9 + Live Pan)"| EncX["MediaCodec Surface X\n(Landscape 16:9)"]
    GL -->|"Crop Matrix Y (9:16)"| EncY["MediaCodec Surface Y\n(Portrait 9:16)"]

    Mic["AudioRecord (48kHz)"] --> AAC["Single AAC Encoder"]

    EncX --> MuxX["MediaMuxer X\nVID_..._X.mp4"]
    AAC -->|"Share Encoded Buffer"| MuxX

    EncY --> MuxY["MediaMuxer Y\nVID_..._Y.mp4"]
    AAC -->|"Share Encoded Buffer"| MuxY

    Sensor -->|"Full-Res JPEG\n(ImageReader)"| PhotoProc["DualPhotoProcessor\n(BitmapRegionDecoder Crop)"]
    PhotoProc --> ImgX["IMG_..._X.jpg"]
    PhotoProc --> ImgY["IMG_..._Y.jpg"]
```

---

## Project Structure

```text
app/src/main/java/com/xycam/app/
├── camera/     # Camera2Controller, CameraCapabilityResolver, DeviceOrientationTracker, ProControlsState
├── gl/         # EglCore, WindowSurface, CropMatrixCalculator, DualCameraGlEngine
├── media/      # EncoderCapabilityChecker, VideoQualityEvaluator, VideoEncoder, AudioEncoder,
│               # DualRecordingSession, DualPhotoProcessor, MediaStorageHelper
├── settings/   # AppSettings, SettingsRepository (SharedPreferences + StateFlow)
└── ui/         # MainActivity, SettingsActivity, CameraOverlayView, VideoQualityBottomSheet,
                # HorizonSensorHelper
```

---

## Building from Source

### Prerequisites
- JDK 17+
- Android SDK Platform 35 & Build-Tools 35.0.0

### Commands
```bash
# Run unit tests
./gradlew testDebugUnitTest

# Build debug APK
./gradlew assembleDebug

# Build minified release APK (~1.2 MB)
./gradlew assembleRelease
```

### Release Signing
Create a `keystore.properties` file in the project root (ignored by Git) or provide environment variables (`XYCAM_KEYSTORE_PATH`, `XYCAM_KEYSTORE_PASSWORD`, `XYCAM_KEY_ALIAS`, `XYCAM_KEY_PASSWORD`):
```properties
storeFile=/path/to/release.keystore
storePassword=your_store_password
keyAlias=your_key_alias
keyPassword=your_key_password
```

---

## License

Licensed under the [MIT License](LICENSE).
