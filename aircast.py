#!/usr/bin/env python3
"""
aircast - play a local video on a CINEMOOD cube (or any AirReceiver / legacy
AirPlay-video sink) from your PC over Wi-Fi. No app on the cube, no jailbreak.

How it works
------------
The CINEMOOD Storyteller runs the "AirReceiver" app, which exposes a legacy
AirPlay-video endpoint on TCP 7000. AirPlay-video is *pull* based: you POST
``/play`` with the HTTP URL of the media and the sink downloads and decodes it
itself. This tool:

  1. serves the folder holding your video over HTTP, with Range (HTTP 206)
     support (a plain static server makes the cube drop the stream);
  2. POSTs ``/play`` then ``/rate=1`` to the cube using one AirPlay session id;
  3. keeps the control connection open and polls ``/playback-info`` once a second
     so the session stays alive - without this the cube plays ~1-2 s and stops.

Requirements
------------
Python 3.8+. No third-party packages. (ffmpeg only if you ever need to
re-encode an exotic file; most H.264/AAC MP4s play as-is.)

Firewall (Windows)
------------------
The cube connects *in* to this PC to fetch the file, so inbound TCP on the
serving port must be allowed. Your Wi-Fi is often a "Public" network where
Windows blocks inbound by default. Run ``setup.ps1`` once (it adds a narrow
rule), or see the README.

Usage
-----
    python aircast.py "C:\\Users\\me\\Videos\\movie.mp4"
    python aircast.py movie.mp4 --cube 192.168.1.183
    python aircast.py movie.mp4 --port 8900 --pc-ip 192.168.1.82
"""

import argparse
import datetime
import mimetypes
import os
import re
import socket
import sys
import threading
import time
import uuid
import http.client
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import quote, unquote

AIRPLAY_PORT = 7000
UA = "AirPlay/211.3"


def log(*a):
    sys.stderr.write("[%s] %s\n" % (datetime.datetime.now().strftime("%H:%M:%S"),
                                    " ".join(str(x) for x in a)))
    sys.stderr.flush()


# --------------------------------------------------------------------------- #
#  Range-capable HTTP file server (serves one directory)
# --------------------------------------------------------------------------- #
def make_handler(directory, verbose=False):
    root = os.path.abspath(directory)

    class RangeHandler(BaseHTTPRequestHandler):
        protocol_version = "HTTP/1.1"

        def _resolve(self):
            p = unquote(self.path.split("?", 1)[0].split("#", 1)[0]).lstrip("/")
            full = os.path.normpath(os.path.join(root, p))
            return full if full.startswith(root) else None

        def do_HEAD(self):
            self._serve(head=True)

        def do_GET(self):
            self._serve(head=False)

        def _serve(self, head):
            full = self._resolve()
            if not full or not os.path.isfile(full):
                self.send_response(404)
                self.send_header("Content-Length", "0")
                self.end_headers()
                return
            size = os.path.getsize(full)
            ctype = mimetypes.guess_type(full)[0] or "application/octet-stream"
            rng = self.headers.get("Range")
            start, end, partial = 0, size - 1, False
            if rng:
                m = re.match(r"bytes=(\d*)-(\d*)", rng.strip())
                if m:
                    s, e = m.group(1), m.group(2)
                    if s == "" and e != "":
                        start, end = max(0, size - int(e)), size - 1
                    else:
                        start = int(s) if s else 0
                        end = int(e) if e else size - 1
                    start = max(0, min(start, size - 1))
                    end = max(start, min(end, size - 1))
                    partial = True
            length = end - start + 1
            try:
                self.send_response(206 if partial else 200)
                if partial:
                    self.send_header("Content-Range", "bytes %d-%d/%d" % (start, end, size))
                self.send_header("Content-Type", ctype)
                self.send_header("Accept-Ranges", "bytes")
                self.send_header("Content-Length", str(length))
                self.end_headers()
                if verbose:
                    log("http", self.client_address[0], "HEAD" if head else "GET",
                        "%d-%d/%d" % (start, end, size), "206" if partial else "200")
                if head:
                    return
                with open(full, "rb") as f:
                    f.seek(start)
                    remaining = length
                    while remaining > 0:
                        buf = f.read(min(65536, remaining))
                        if not buf:
                            break
                        self.wfile.write(buf)
                        remaining -= len(buf)
            except (ConnectionResetError, ConnectionAbortedError, BrokenPipeError):
                pass  # the sink re-opens / seeks constantly; this is normal

        def log_message(self, *a):
            pass

    return RangeHandler


# --------------------------------------------------------------------------- #
#  Network helpers
# --------------------------------------------------------------------------- #
def detect_pc_ip(peer):
    """Local IP on the route toward `peer` (the cube) - picks the Wi-Fi NIC."""
    s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    try:
        s.connect((peer, 9))
        return s.getsockname()[0]
    finally:
        s.close()


def discover_cube(timeout=4):
    """Find an AirReceiver sink via SSDP; return its IP or None."""
    msg = ("M-SEARCH * HTTP/1.1\r\n"
           "HOST: 239.255.255.250:1900\r\n"
           'MAN: "ssdp:discover"\r\n'
           "MX: 2\r\n"
           "ST: ssdp:all\r\n\r\n").encode()
    s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    s.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    s.settimeout(timeout)
    try:
        s.sendto(msg, ("239.255.255.250", 1900))
        s.sendto(msg, ("239.255.255.250", 1900))
        deadline = time.time() + timeout
        while time.time() < deadline:
            try:
                data, addr = s.recvfrom(2048)
            except socket.timeout:
                break
            text = data.decode("ascii", "ignore").lower()
            if "airreceiver" in text or "cinemood" in text:
                if port_open(addr[0], AIRPLAY_PORT, 0.5):
                    return addr[0]
    finally:
        s.close()
    return None


def port_open(ip, port, timeout=0.6):
    s = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    s.settimeout(timeout)
    try:
        s.connect((ip, port))
        return True
    except OSError:
        return False
    finally:
        s.close()


# --------------------------------------------------------------------------- #
#  AirPlay control
# --------------------------------------------------------------------------- #
class AirPlay:
    def __init__(self, cube_ip):
        self.cube = cube_ip
        self.sid = str(uuid.uuid4()).upper()
        self.conn = http.client.HTTPConnection(cube_ip, AIRPLAY_PORT, timeout=10)

    def _req(self, method, path, body=None, ctype=None):
        headers = {"User-Agent": UA, "X-Apple-Session-ID": self.sid,
                   "Connection": "keep-alive"}
        if ctype:
            headers["Content-Type"] = ctype
        self.conn.request(method, path, body=body, headers=headers)
        r = self.conn.getresponse()
        return r.status, r.read()

    def play(self, media_url, start=0.0):
        body = "Content-Location: %s\r\nStart-Position: %f\r\n" % (media_url, start)
        return self._req("POST", "/play", body, "text/parameters")[0]

    def rate(self, value):
        return self._req("POST", "/rate?value=%f" % value)[0]

    def stop(self):
        try:
            self._req("POST", "/stop")
        except Exception:
            pass
        try:
            self.conn.close()
        except Exception:
            pass

    def playback_info(self):
        st, data = self._req("GET", "/playback-info")
        txt = data.decode("utf-8", "ignore")
        pos = dur = None
        mp = re.search(r"<key>position</key>\s*<real>([\d.]+)</real>", txt)
        md = re.search(r"<key>duration</key>\s*<real>([\d.]+)</real>", txt)
        if mp:
            pos = float(mp.group(1))
        if md:
            dur = float(md.group(1))
        return st, pos, dur


# --------------------------------------------------------------------------- #
#  Main
# --------------------------------------------------------------------------- #
def main():
    ap = argparse.ArgumentParser(description="Play a local video on a CINEMOOD cube over AirPlay.")
    ap.add_argument("video", help="path to the video file")
    ap.add_argument("--cube", help="cube IP (default: auto-discover)")
    ap.add_argument("--pc-ip", help="this PC's LAN IP (default: auto-detect)")
    ap.add_argument("--port", type=int, default=8900, help="HTTP serving port (default 8900)")
    ap.add_argument("--start", type=float, default=0.0, help="start position, seconds")
    ap.add_argument("-v", "--verbose", action="store_true", help="log HTTP requests")
    args = ap.parse_args()

    video = os.path.abspath(args.video)
    if not os.path.isfile(video):
        log("file not found:", video)
        return 2

    cube = args.cube
    if not cube:
        log("discovering cube (AirReceiver) ...")
        cube = discover_cube()
    if not cube:
        log("cube not found. Make sure it is awake; if its receiver is asleep,")
        log("start a screen-cast from a phone/tablet to the cube once to wake it,")
        log("then re-run. Or pass --cube <ip>.")
        return 3
    if not port_open(cube, AIRPLAY_PORT):
        log("cube %s has no open AirPlay port %d (receiver asleep?)." % (cube, AIRPLAY_PORT))
        return 3
    log("cube:", cube)

    pc_ip = args.pc_ip or detect_pc_ip(cube)
    log("this PC:", pc_ip)

    directory = os.path.dirname(video)
    fname = os.path.basename(video)
    handler = make_handler(directory, verbose=args.verbose)
    httpd = ThreadingHTTPServer(("0.0.0.0", args.port), handler)
    threading.Thread(target=httpd.serve_forever, daemon=True).start()
    media_url = "http://%s:%d/%s" % (pc_ip, args.port, quote(fname))
    log("serving:", media_url)

    ap_ = AirPlay(cube)
    try:
        if ap_.play(media_url, args.start) != 200:
            log("the cube refused /play")
            return 4
        time.sleep(1.0)
        ap_.rate(1.0)
        log("playing - Ctrl-C to stop")
        last, stalls = -1.0, 0
        while True:
            try:
                st, pos, dur = ap_.playback_info()
            except Exception as ex:
                log("session dropped:", ex)
                break
            if dur and pos is not None and dur > 0 and pos >= dur - 0.6:
                log("finished")
                break
            if pos is not None:
                stalls = stalls + 1 if abs(pos - last) < 0.01 else 0
                last = pos
                if dur:
                    sys.stderr.write("\r  %6.1f / %6.1f s   " % (pos, dur))
                    sys.stderr.flush()
            time.sleep(1.0)
    except KeyboardInterrupt:
        log("\nstopping")
    finally:
        ap_.stop()
        httpd.shutdown()
    return 0


if __name__ == "__main__":
    sys.exit(main())
