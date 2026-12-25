# Handover — how `aircast` was figured out

A record of the problem and what actually made wireless playback work on an
abandoned **CINEMOOD Storyteller** cube, so the next person (or future me) does
not have to rediscover it.

## Goal

Watch my own video on the cube over Wi-Fi. The maker abandoned the product and
its content servers are dead. Ideally "cast" to it (the user first asked for
Miracast).

## The device

- CINEMOOD Storyteller, model **CNMD0016**, internal device **C1**.
- **Allwinner A33**, ARMv7 (32-bit), **Android 6.0.1**, 480p DLP, weak CPU/GPU.
- Locked "kids" launcher: only streaming apps (Синемуд ТВ, YouTube, Кинопоиск,
  Amazon). No Settings, no file manager, no screen-mirroring button.
- Over USB it enumerates as **MTP only** (name `CINEMOOD`, VID 1F3A = Allwinner).
  **ADB is off** (`ro.adb.secure=1`); no FEL mode offered.

## What did NOT work (and why)

| Attempt | Result | Why |
|---|---|---|
| **Miracast** from Windows (`Win+K`) | cube never appears | no real Miracast sink |
| **DLNA "Cast to device"** from PC | nothing to cast to | no UPnP AVTransport renderer on the LAN |
| **VLC "Cast" from the tablet** | connects, then **black frozen screen** | the cube advertises a **fake Chromecast** (DIAL on 8008/8009 with stubbed control URLs) — VLC thinks it found a Chromecast, but there is no real Cast receiver behind it |
| **Modifying the firmware** (USB `special_flag` OTA) | rejected | the OTA is signed with Cinemood's private key; stock recovery verifies it, so a re-signed/modified package is refused. No stock root. The only no-teardown bypass is Allwinner FEL (risky, no backup) — declined |

Key realization: the cube's wireless receiver (**AirReceiver**, package
`com.softmedia.receiver`) is **ephemeral** — it only listens while a cast session
is active. When idle, SSDP finds nothing and all its ports are closed. It must be
"woken" (start a cast to it from a phone/tablet once), then the PC can drive it.

## The breakthrough: AirPlay-video

While a cast session was alive, a port scan of the cube showed:

```
7000, 7100  -> AirPlay        <-- the working path
3600, 8008  -> DIAL (fake Chromecast, stubbed)
8009        -> Cast (fake/partial)
```

`GET http://CUBE:7000/server-info` returns an AirPlay plist (it impersonates
`AppleTV3,2` / "AirReceiver 3.1", protocol 1.0) with the **video feature bit
set**. AirPlay-video is *pull-based*: you POST the media URL and the sink
downloads and decodes it itself — **no Apple device required**, a script can do
it. A33 easily decodes ordinary H.264 Main/AAC MP4s.

## The two fixes that actually made it play

Getting a clean 200 from `/play` was not enough. Two things were needed:

1. **A Range-capable HTTP server.** A plain `python -m http.server` made the cube
   fetch the file, read a bit, then **reset the connection** — black screen. The
   sink issues HTTP **Range** requests and expects **206 Partial Content**; it
   also opens/closes/seeks a lot. The fix is a small server that answers 206 with
   `Content-Range` and swallows `ConnectionReset` quietly (`aircast.py`,
   `make_handler`).

2. **Hold the AirPlay session alive.** Even with Range, the cube played **~1–2 s
   then stopped** ("a second of sound and picture, then black"). Cause: the
   control request was closed immediately after `/play`. AirPlay needs a session:

   - `POST /play` with body `Content-Location: <url>` + `Start-Position: 0` and
     header **`X-Apple-Session-ID: <UUID>`** (without the session id, `/play`
     just hangs);
   - then `POST /rate?value=1` to start playback;
   - then **keep the HTTP keep-alive connection open and poll `/playback-info`
     once a second**. This is what keeps the cube playing to the end.

   With both in place, `/playback-info` position advances `0 → duration` and the
   video plays cleanly.

## How to use it

```powershell
./setup.ps1                                   # once, elevated: inbound firewall
# wake the cube's receiver (start a cast to it from a phone once), then:
./cast.ps1 "C:\Users\me\Videos\movie.mp4"
```

`aircast.py` auto-detects the PC's LAN IP, auto-discovers the cube by SSDP, serves
the movie's folder with Range, drives AirPlay, and holds the session. Heavy or
H.265 files: run `./prepare.ps1 movie.mkv` first (ffmpeg → H.264 Main ≤480p).

## Still open

- Full-length (1.5–2 h) films and seeking over a whole session — not yet verified.
- Photo (`/photo`) and audio — AirReceiver uses separate protocols; not done.
- Writing files into the cube's own storage over MTP so they appear in its
  "Мои истории" section (autonomous playback, no PC) — under test; MTP via
  Windows Explorer `CopyHere` is slow/flaky on this cube.

## Addresses / facts (as seen 2026-12-25, DHCP — may change)

- PC (Wi-Fi): `192.168.1.82` · cube: `192.168.1.183`
- cube AirPlay: TCP `7000`/`7100`; serving port used: `8900`
- AirPlay device id `94:e0:d6:f1:e6:d7`, friendly name `CINEMOOD-076943`
- Repo: https://github.com/loginovgeorgy/cinemood-aircast
