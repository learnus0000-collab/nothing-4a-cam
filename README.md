# Nothing ProCam (`nothing-4a-cam`)

A native Android video camera app built with **Kotlin + Jetpack Compose + low-level Camera2 API + OpenGL ES 3.0 (EGL) + MediaCodec**, engineered specifically for the **Nothing Phone (4a)** (Snapdragon 7s Gen 4, `0.6x` ultrawide, `1x` 50MP main, `3.5x` 50MP periscope telephoto).

---

## How to Download & Install the APK (No PC Needed)

1. Open this repository on GitHub in your phone browser (or the GitHub Mobile app).
2. Tap **Actions**.
3. Open the latest **Build Debug APK** workflow run (green checkmark ✅).
4. Scroll down to **Artifacts** and tap **`app-debug`**.
5. Unzip the downloaded file to get **`app-debug.apk`**, tap it to install (allow "Install unknown apps" if prompted).
6. Launch **Nothing ProCam** and allow **Camera** and **Microphone** permissions.

Videos are saved directly to **`Movies/NothingProCam/`** and show up in your Gallery right away.

---

## Key Features

### 1. Mid-Recording Lens Switching (`0.6x` / `1x` / `3.5x`)
- Built on low-level **Camera2 API** feeding a **persistent OpenGL ES 3.0 (EGL) pipeline** -> single persistent **`MediaCodec`** (`H.265/HEVC` or `H.264`) muxed with **`AudioRecord`** (`AAC 48kHz`) via **`MediaMuxer`**.
- **Mode A (Default — Persistent EGL Physical Swap):** Holds the last sharp EGL frame while closing the current physical `CameraDevice`, opening the target lens ID, resetting autofocus cleanly, and resuming with smooth monotonic timestamps — recording & audio never stop.
- **Mode B (Concurrent / Logical Multi-Camera):** Uses logical multi-camera zoom ratio switching (`CONTROL_ZOOM_RATIO`) when supported, falling back transparently to Mode A if unavailable.

### 2. Bulletproof Autofocus & Manual Focus System
- **Smart Tap-to-Focus with 2s Timeout Recovery:** Computes accurate `MeteringRectangle` regions accounting for sensor orientation & crop, triggers AF, and automatically recovers so it never gets stuck in `PASSIVE_UNFOCUSED`.
- **1-Tap `AF RESET` Button (Always Visible During Recording):** Cancels stuck AF triggers, clears custom regions back to full-frame center, unlocks AE/AF, and pulses `AUTO -> CONTINUOUS_VIDEO` without stopping recording.
- **Manual Focus (`MF`) + `∞` (Infinity) Shortcut:** Toggle `AF / MF`, slide smoothly from `0.0` (Infinity) to `LENS_INFO_MINIMUM_FOCUS_DISTANCE`, or tap **`∞ INF`** for crisp distant shots on the 3.5x telephoto lens.
- **Live AF State Badge & Reticle:** Color-coded `AF LOCKED` (green), `SCANNING` (amber), `UNFOCUSED` (yellow), and `MF` (red).

### 3. 4K 60fps Attempt + Real Live FPS HUD
- Presets: `4K 60fps`, `4K 30fps`, `2K 60fps` (if supported by device), `1080p 60fps`, `1080p 30fps`.
- Displays **real measured live FPS** from incoming camera frames. If the Snapdragon 7s Gen 4 ISP caps 4K at 30fps, the app never crashes — it displays a non-blocking banner and falls back smoothly.

### 4. Built-in Device Probe Diagnostic Screen
- Tap the **chip/board icon** in the top-right bar to see every logical & physical Camera ID, focal length, minimum focus distance, OIS/EIS support, concurrent camera pairs, and max FPS at 4K/2K/1080p.
- Tap **`COPY DIAGNOSTICS`** to copy the full report and paste it back into chat to fine-tune lens IDs or HAL behavior.
- Manual Camera ID overrides for `0.6x`, `1x`, and `3.5x` are available inside **Settings**.
