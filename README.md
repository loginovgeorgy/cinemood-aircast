# aircast — stream your own video to a CINEMOOD cube over Wi-Fi

Play local video files on a **CINEMOOD Storyteller** projector from your PC,
wirelessly, **with no app installed on the cube and no jailbreak**.

The cube's maker has abandoned the product and its content servers are dead, so
this revives the one thing it still does well: it ships the **AirReceiver** app,
which exposes a legacy **AirPlay-video** endpoint. `aircast` drives that endpoint
directly from your computer.

> Tested on a CINEMOOD Storyteller (model **CNMD0016**, device **C1**, Allwinner
> A33, Android 6.0.1). It should work with any sink that speaks legacy
> AirPlay-video (AirReceiver, older Apple TV, etc.).

## How it works

AirPlay-video is **pull-based**: the sink downloads the media itself from a URL
you hand it. `aircast`:

1. serves the folder of your video over HTTP **with Range (206) support** — a
   plain static server makes the cube drop the stream after a second;
2. sends the cube `POST /play` then `POST /rate=1` using one AirPlay session id;
3. **holds the control connection open and polls `/playback-info` every second**
   so the session stays alive. Without this keep-alive the cube plays for ~1–2 s
   and stops (the classic "a second of picture, then black" symptom).

It also explains the common confusion: the cube *also* advertises a **fake
Chromecast** (DIAL on ports 8008/8009 with stubbed control URLs), which is why
phone apps like VLC "find" it, connect, and then show a frozen black screen —
there is no real Cast receiver behind it. AirPlay-video (port 7000) is the path
that actually works.

## Requirements

- **Python 3.8+** (no third-party packages).
- Windows: one-time firewall rule (see below). macOS/Linux usually need nothing.
- Optional: **ffmpeg**, only to re-encode heavy/incompatible files
  (`winget install Gyan.FFmpeg`).

## Quick start (Windows)

```powershell
# 1) one time, in an ELEVATED PowerShell — allow the cube to reach the server
./setup.ps1

# 2) make sure the cube is awake (see "Waking the receiver" below), then:
./cast.ps1 "C:\Users\me\Videos\movie.mp4"
```

Or call Python directly (any OS):

```sh
python aircast.py "/path/to/movie.mp4"
python aircast.py movie.mp4 --cube 192.168.1.183 --port 8900
```

`aircast` auto-detects your PC's LAN IP and auto-discovers the cube by SSDP; pass
`--cube <ip>` to skip discovery. Press **Ctrl-C** to stop.

### Quick launch (right-click / drag-drop)

So you don't have to open a terminal each time, run this **once** in a normal
PowerShell:

```powershell
./install-shortcuts.ps1
```

It adds two entries to your **Send To** menu and your **Desktop**:

- **Cast to CINEMOOD** — stream the video (PC stays on)
- **Save to CINEMOOD** — copy the video into the cube's memory (watch later, no PC)

Then just **right-click any video → Send to → Cast/Save to CINEMOOD**, or **drag
video files onto the Desktop icons**. (`./install-shortcuts.ps1 -Remove` undoes it.)

## Bonus: copy into the cube's memory (watch with no PC)

The cube also plays files from its **own internal memory** (~12 GB), shown under
**"Мои истории → usb"**. You can copy straight into it over the USB cable — no
flash drive, and once copied the cube plays them on its own (no PC needed):

```powershell
./push-to-cube.ps1 "C:\Videos\movie.mp4"      # one file
./push-to-cube.ps1 "C:\Videos\cartoons"       # a whole folder of videos
./push-to-cube.ps1 -List                       # what is on the cube now
./push-to-cube.ps1 -Remove "movie.mp4"         # delete from the cube
```

It finds the cube's MTP storage, creates the `usb` folder if missing, copies,
and waits until each file is fully written. If a new file does not show on the
cube at once, unplug the cable — the cube re-scans its memory on disconnect.
(The cube has a single micro-USB port, so the cable and a flash can't be in at
the same time; it runs on battery, so unplug and watch.)

## Heavy or incompatible files

The A33 is weak and the display is 480p. Ordinary **H.264 (Main) + AAC** MP4s
play as-is. **H.265/HEVC, 10-bit, very high profiles, or high bitrates** will not
play — transcode first:

```powershell
./prepare.ps1 "C:\in\big_movie.mkv"
# -> big_movie_cube.mp4  (H.264 Main, <=480p, faststart, AAC)
```

## Waking the receiver

The cube's AirReceiver may only listen while it is awake/active. If `aircast`
reports *"cube not found"* or *"no open AirPlay port"*, wake it: on the cube make
sure it is on and, if needed, start a screen-cast to it from a phone/tablet once,
then re-run `aircast`. (Confirming whether it stays awake on its own is a TODO.)

## Status / TODO

- [x] Cast a local H.264/AAC video, full length, stable.
- [x] Auto-detect PC IP and auto-discover the cube.
- [ ] Verify long (1.5–2 h) films and seeking over a full session.
- [ ] `prepare.ps1` presets validated against more source formats.
- [ ] Photo (`/photo`) and audio streaming — AirReceiver uses separate
      protocols; not implemented yet.
- [x] Copying files into the cube's own storage ("Мои истории → usb") over MTP
      — works, see `push-to-cube.ps1`.

## Android App (`android/`)

A standalone native Android app (**CINEMOOD AirCast**, Android 7.0–16 / Pixel
8a, Pixel 9a, Xiaomi phones & Pad SE) lets you cast directly from an Android
phone or tablet **without a PC**:

- **Local videos** (Gallery, Downloads, Telegram, Google Photos) streamed via an
  embedded HTTP 206 Range server.
- **Hardware 480p auto-optimization & HDR→SDR tone-mapping** (Jetpack Media3
  Transformer): automatically converts heavy 1080p/4K/HEVC/10-bit HDR camera
  videos into smooth 480p H.264/AAC for the Allwinner A33 cube.
- **Rotation (`0° / 90° / 180° / 270°`)** for both photos (instant) and videos
  (baked into pixels via Media3).
- **Offline prep & resilient downloads**: pre-transcode long movies into
  `Movies/CINEMOOD` or download YouTube / direct MP4 / HLS `.m3u8` / web
  streams with automatic retry/resume for offline viewing over phone Hotspot
  (2.4 GHz).
- **Built-in WebView video sniffer** for streaming sites with login/cookies
  (e.g., `ororo.tv`) — captures `.m3u8`/`.mp4` streams with `Cookie`/`Referer`
  and proxies them over plain LAN HTTP to the cube.
- **Photos & slideshows** via native AirPlay `PUT /photo` (with EXIF rotation
  and 1280px scaling), configurable interval (`3/5/10/30s`), shuffle, and
  multi-photo Share from Google Photos.
- **Built-in offline Ambient & Nightlight scenes** (procedurally encoded on
  device at `768×432` H.264 & cached): Synthwave Flying DeLorean, Fighter Jet
  around Earth (full night/sunrise/noon/sunset cycle), Disco Ball, Snowy Alps
  window, Christmas tree, Fireworks, Moonlit lake from a tent, Starry sky,
  Aquarium, Fractals, Fireplace, and an ultra-low-power ceiling Night Clock.
- **Projector remote controls**: Volume slider & Mute (plus phone hardware
  volume keys), Sleep timer (`15/30/45/60m`), Loop, auto-Resume for long
  videos, `±15s` / `±1m` seek, and `0°/90°/180°/270°` rotation.
- **Interactive Drawing / Doodle board (`DrawCastActivity`)**: 16:9 neon or
  whiteboard canvas that projects live onto the wall via `PUT /photo` as you
  draw, plus one-tap stroke-by-stroke cartoon video replay!
- **Wall Party Games (`DrawCastActivity` & `GamesActivity`)**: **Crocodile /
  Pictionary** (secret word on phone only, 60s timer, 2-team scoreboard, 110+
  Russian words across 3 difficulty levels), **Connect Four** (7×6 board for 2
  players or vs smart AI), and **Word Guess / Hangman** (45+ categorized words
  or custom secret word, Russian keyboard, live wall board).
- **Smart discovery**: SSDP + mDNS + fast unicast TCP/7000 subnet scan across
  Wi-Fi and Hotspot interfaces (works across 5 GHz ↔ 2.4 GHz routers and
  Hotspot + 4G/5G).
- **Background playback**: runs as a `mediaPlayback` Foreground Service with
  WakeLock/WifiLock and playback controls (Play/Pause, `±15s`, seek bar,
  rotate, Stop).

Build the APK locally (JDK 17 + Android SDK 34):

```sh
cd android
gradle assembleDebug
# -> android/app/build/outputs/apk/debug/app-debug.apk
```

## Files

| file             | purpose                                                        |
|------------------|----------------------------------------------------------------|
| `aircast.py`     | the tool: Range HTTP server + AirPlay controller               |
| `cast.ps1`       | thin Windows wrapper (`./cast.ps1 movie.mp4`)                  |
| `setup.ps1`      | one-time inbound firewall rule (run as admin)                  |
| `prepare.ps1`    | transcode a heavy file to a cube-friendly MP4 (needs ffmpeg)   |
| `push-to-cube.ps1` | copy videos into the cube's memory over USB (no PC to watch) |
| `android/`       | native Android app (Kotlin, local video, URL/HLS, YouTube, photos) |

## License

MIT — do what you like. No warranty; this talks to abandoned hardware.
