<div align="center">

<img src="docs/banner.png" alt="HDR Studio" width="100%">

# HDR Studio

**Turn SDR video and photos into HDR10 — or roll HDR back down to SDR — entirely on your phone.**

**[Download the APK](https://github.com/HyperNfs/hdr-studio/releases/latest)** · **[Use it in the browser](https://hypernfs.github.io/hdr-studio/)** — same shader, nothing to install

[![Release](https://img.shields.io/github/v/release/HyperNfs/hdr-studio?style=flat-square&color=d2bcff)](https://github.com/HyperNfs/hdr-studio/releases/latest)
[![Downloads](https://img.shields.io/github/downloads/HyperNfs/hdr-studio/total?style=flat-square&color=8fd6a8)](https://github.com/HyperNfs/hdr-studio/releases)
![Platform](https://img.shields.io/badge/Android-10%2B%20%C2%B7%20arm64-d2bcff?style=flat-square)
![Size](https://img.shields.io/badge/APK-85%20KB-8fd6a8?style=flat-square)
![Dependencies](https://img.shields.io/badge/dependencies-none-ffb4ab?style=flat-square)

No ffmpeg. No server. No upload. One 89 KB APK, hardware codecs, GPU shaders.

</div>

---

## What it does

Pick a video or a photo. HDR Studio reads the color metadata, decides the direction itself, and converts it in the background while you do something else.

| Source | Output |
| --- | --- |
| SDR video · BT.709 · 8-bit | HDR10 · HEVC **Main10** · BT.2020 · **PQ / ST.2084** |
| same, on a phone with no 10-bit encoder | **8-bit PQ** · BT.2020 · peak up to the slider |
| HDR10 video · PQ check → roll off | SDR · H.264 · BT.709 · filmic tone map |
| SDR photo (JPEG, PNG, WebP, HEIC) | **10-bit PQ HEIF** · BT.2020 · `Pictures/HDR Studio` |
| same, if the phone's HEIF encoder refuses a surface | 16-bit **PNG + `cICP`** · BT.2020 + PQ |

- **Direction is automatic** — `KEY_COLOR_TRANSFER` of ST.2084 or HLG, or unlabelled BT.2020, means the file is already HDR and gets rolled back to SDR (PQ and HLG are decoded differently, so an iPhone HLG clip is not mistaken for PQ). Everything else goes the other way.
- **GPU tone mapping** — every frame goes decoder → `SurfaceTexture` → GLSL → encoder input surface. Nothing touches a CPU pixel buffer.
- **Brightness is only the highlight peak** — 10 nits per percent, 400 nits at the bottom of the slider up to 4000 at the top, default 2000. SDR white never moves: it stays pinned at 450 nits, which is how bright an SDR video sits on a phone screen, so every pixel below 90 % of the signal keeps exactly the brightness, colour and contrast it had in the source. The last tenth of the range is what stretches into the peak. Turning the dial up cannot wash the picture out, because it cannot touch the midtones.
- **Photos too** — the picker takes stills as well as video. A photo goes through the same shader and comes out as a 10-bit PQ HEIF from the device image encoder (`image/vnd.android.heic`); if that encoder refuses a surface, the pixels are converted on the CPU and written as a 16-bit PNG carrying a `cICP` chunk that says BT.2020 + PQ. Photos are saved to `Pictures/HDR Studio`.
- **Audio is never re-encoded** — the AAC track is copied sample for sample, so it sounds exactly like the original.
- **Survives backgrounding** — conversion runs in a foreground service with a live progress notification.
- **Material 3 Expressive, hand-drawn** — dynamic system colors on Android 12+, oversized type, rounded containers, spring-press feedback. Zero libraries; it is all framework views.

## Install

Grab `HDRStudio.apk` from [Releases](https://github.com/HyperNfs/hdr-studio/releases/latest) — currently **v1.3** — and open it. Android 10 (API 29) or newer, arm64. Video output lands in `Movies/HDR Studio/`, photos in `Pictures/HDR Studio/`, and one diagnostic line per run in `Download/HDR Studio/hdrstudio-last.txt`.

## Use it in the browser

**<https://hypernfs.github.io/hdr-studio/>** — the same shader, running on GitHub Pages, nothing to install and nothing uploaded. It drives WebCodecs + HEVC Main10 and muxes a PQ/BT.2020 MP4 when the browser exposes a 10-bit encoder; otherwise it falls back to a tone-mapped SDR export through `MediaRecorder`. Both directions, live preview, brightness slider, source code in [`docs/`](docs/).

Video only: browsers cannot encode HEIF or HDR AVIF, so the photo path stays in the app.

## The signal chain

```mermaid
flowchart LR
    A[MediaExtractor] --> B[MediaCodec decoder]
    B -->|SurfaceTexture| C[GLSL<br/>tone map + matrix]
    C -->|EGL window surface| D[MediaCodec encoder<br/>HEVC Main10 / AVC]
    B -. audio track .-> E[MediaMuxer]
    D --> E
    E --> F[(MP4 · Movies/HDR Studio)]
```

**SDR → HDR**

```
BT.709 inverse OETF → linear → BT.709→BT.2020 matrix
  → peak  = max(400 + 3600·s, 472.5)   (400 … 4000 nits, s = slider)
  → g     = 1 + (peak/450 − 1)·smoothstep(0.9, 1, Y)
  → nits  = linear·450·g               → PQ OETF → dithered code
```

The slider is a percentage of the peak, and the peak is 10 nits per percent. Diffuse
white is fixed at 450 nits — the point where an SDR video sits on a phone screen, measured
by eye against SDR and HDR copies of the same frame on a 490-nit panel — and it is why the
slider cannot wash the picture out:

| slider | SDR white | highlight peak | headroom |
| --- | --- | --- | --- |
| 40 % | 450 nits | 472 nits | 1.05× |
| 100 % | 450 nits | 1 000 nits | 2.2× |
| 200 % (default) | 450 nits | 2 000 nits | 4.4× |
| 400 % | 450 nits | 4 000 nits | 8.9× |

Everything below 90 % of the source signal is `y · 450`, i.e. exactly the SDR
relationship, so contrast and saturation pass through untouched. Above that a smoothstep
knee stretches the last tenth of the range up to the peak, which is where genuine
highlights live. The gain tops out at peak/450, so nothing clips in the maths.

**HDR → SDR**

```
PQ EOTF → nits → BT.2020→BT.709 matrix → ÷ 203 (reference white)
  → ACES-style curve (x(2.51x+0.03))/(x(2.43x+0.59)+0.14) → BT.709 OETF
```

The constants are checked against reference values in `tools/CheckMath.java` (`java tools/CheckMath.java`):

| Check | Value |
| --- | --- |
| PQ(100 nits) | 0.50808 |
| PQ(1000 nits) | 0.75183 |
| PQ⁻¹(0.7518) | 999.75 nits |
| BT.709 OETF round trip | exact |
| SDR white @ 400 % | 4000.0 nits (450 white × 8.9) |
| 18 % grey | 81 nits at every slider position |
| midtone gain | 1.000 below Y = 0.9 (no lift, ever) |
| mid grey vs slider | identical at 40 % and 400 % |
| 1000-nit white → SDR linear | 0.9846 (no clip) |
| BT.2020 white → BT.709 | 1.000 / 1.000 / 1.000 |

## Rotation, without stretching

Phone footage is usually `1920x1080` in the bitstream with a display matrix of 90°/270°. Sizing the output portrait is easy; drawing into it is where converters go wrong. Rotating the *quad* in clip space is not a rotation once the viewport is non-square — it shears and stretches the picture.

HDR Studio rotates the *sampled coordinates* instead, composed into the `SurfaceTexture` transform, so a `1080x1920` viewport maps 1:1 onto the rotated frame:

| Transform | Mean abs error vs. correct upright frame |
| --- | --- |
| **uv rotate +90 (this app)** | **2.09** |
| uv rotate −90 | 61.49 |
| no rotation | 94.91 |
| geometry rotation in clip space | 83.40 |

`KEY_ROTATION` is also stripped from the format given to the decoder, because some MediaTek decoders rotate in surface mode on their own and would otherwise double up with the shader.

## Codec fallbacks

Not every SoC can encode 10-bit HEVC. The encoder ladder tries, in order:

Any encoder that does not *advertise* a Main10 profile is skipped entirely: this phone's
HEVC encoder accepts Main10 in `configure()` and then writes an 8-bit stream, which is how
every conversion here used to end up as 8-bit PQ.

1. Main10 + `bit-depth=10` + BT.2020 + PQ
2. Main10 without the bit-depth key
3. Main10 profile only
4. 8-bit HEVC tagged BT.2020 / PQ, with dither — see below

The 8-bit path stays in PQ on purpose. HLG was tried first, because an HLG file holds its
colour in a player that ignores the transfer function, but HLG is display-referred: its
curve scales with the peak of the screen, so on a 490-nit phone the whole grade renders at
about half brightness and the picture comes out dark and flat. PQ is absolute — 450 nits of
white is 450 nits on any display — so the same file looks right on the phone that made it.
The cost is that a player which ignores the transfer function shows PQ codes as a pale
image; the dither in the shader keeps the banding out of the 256 levels.

HDR→SDR uses H.264 High, falling back to 8-bit HEVC if the device has no hardware AVC encoder. Each run writes one diagnostic line to `Download/HDR Studio/hdrstudio-last.txt` (`source WxH rot=… -> output …, encoder=…`), and crashes are captured to `hdrstudio-crash.txt` in the same folder.

## Build from source

No Gradle, no Android Studio — just the SDK command-line tools. This is built entirely from Termux on a phone.

```bash
# 1. platform stub jar (26 MB, not committed)
mkdir -p libs/android-34
curl -LO https://dl.google.com/android/repository/platform-34_r03.zip
unzip -p platform-34_r03.zip android-14/android.jar > libs/android-34/android.jar

# 2. tools on PATH: javac 11+, d8, aapt2, apksigner, python3
# 3. build
./build.sh          # -> HDRStudio.apk
```

`build.sh` runs `MakeIcon` (Java2D launcher icon) → `javac --release 8` → `d8` → `aapt2 compile/link` → zip in `classes.dex` → `apksigner`. It generates a self-signed keystore on first run; replace `debug.keystore` with your own for real distribution.

## Layout

```
src/com/termux/hdrstudio/
  MainActivity.java   Material 3 UI, file picker, progress polling
  ConvertService.java foreground service, MediaStore output, notifications
  Transcoder.java     extractor → codec → muxer, mode auto-detect, encoder ladder
  GlRenderer.java     EGL, GLSL tone mapping, rotation, dither, bitmap (photo) input
  PhotoConverter.java stills → HEIF encoder, 16-bit PNG + cICP fallback
  App.java            crash + diagnostic reporter
tools/
  CheckMath.java      assert-based PQ / OETF / matrix verification
  MakeIcon.java       generates every launcher density
```

## Known limits

- Output has no HDR10 static metadata (mastering display), so players fall back to their default peak (often 1000 nits) and can roll a 4000-nit peak down a little; the signal itself is correct.
- HLG→SDR decodes with the BT.2100 HLG OETF inverse and the 1.2 system gamma, but it
  has no per-frame HLG *scene* metadata, so it is close rather than exact.
- The browser build cannot read the transfer function of a file, so HDR→SDR on the site
  always assumes PQ: an HLG source (most iPhone screen recordings) comes out flat there.
- Files with no color metadata at all are assumed SDR.
- 8-bit fallback devices get **HLG**, not PQ: the phone's HEVC encoder advertises no
  10-bit profile, and HLG is what keeps the colour intact in 8 bits (see the fallback
  section). The app says so under the result. The peak is capped at 1000 nits there.
- Subtitle and chapter tracks are not copied.
- Photos are capped at 4096 px on the long side and only go SDR → HDR.
- A photo only comes out as HEIF if the phone's `image/vnd.android.heic` encoder accepts
  a surface. Otherwise you get the 16-bit PNG, which is a correct HDR signal but most
  viewers still ignore `cICP` and show it washed out — the diagnostic file says which
  way it went.

## License

MIT
