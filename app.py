"""
GadayBox: a small local app around yt-dlp + ffmpeg.

Browser mode:  python app.py   then open  http://127.0.0.1:5000
Desktop mode:  python desktop.py   (this is what the Windows installer ships)
"""

import atexit
import hashlib
import hmac
import os
import re
import shutil
import sys
import tempfile
import threading
import time
import uuid
import zipfile
from pathlib import Path

import requests
import yt_dlp

import downloads
import spotifylink
from flask import Flask, Response, abort, jsonify, redirect, request, send_file, stream_with_context
from yt_dlp.utils import DownloadCancelled, DownloadError

FROZEN = getattr(sys, "frozen", False)  # True inside the packaged Windows app
BASE_DIR = Path(__file__).resolve().parent
RES_DIR = Path(getattr(sys, "_MEIPASS", BASE_DIR))                 # bundled static files
APP_DIR = Path(sys.executable).parent if FROZEN else BASE_DIR      # folder with the .exe
if os.environ.get("GADAY_DATA"):                                    # a chosen data folder (servers, tests)
    DATA_DIR = Path(os.environ["GADAY_DATA"])
elif FROZEN:
    DATA_DIR = Path(os.environ.get("LOCALAPPDATA") or Path.home()) / "Gaday downloader"
else:
    DATA_DIR = BASE_DIR
DATA_DIR.mkdir(parents=True, exist_ok=True)
DOWNLOAD_DIR = DATA_DIR / "downloads"
DOWNLOAD_DIR.mkdir(parents=True, exist_ok=True)

# ffmpeg / ffprobe / deno shipped next to the app (installer) or in ./bin (dev)
BIN_DIR = next((d for d in (APP_DIR / "bin", RES_DIR / "bin", BASE_DIR / "bin") if d.is_dir()), None)
if BIN_DIR:
    os.environ["PATH"] = str(BIN_DIR) + os.pathsep + os.environ.get("PATH", "")

HOST = os.environ.get("HOST", "127.0.0.1")  # keep local unless you know what you're doing
PORT = int(os.environ.get("PORT", "5000"))
DESKTOP = os.environ.get("GADAY_DESKTOP") == "1"         # set by desktop.py (the Windows app)
ACCESS_PASSWORD = os.environ.get("GADAY_PASSWORD")      # set this when other devices (phone, tablet) connect
COOKIES_FROM_BROWSER = os.environ.get("COOKIES_FROM_BROWSER")  # e.g. "chrome", "firefox"

app = Flask(__name__, static_folder=str(RES_DIR / "static"), static_url_path="")

URL_RE = re.compile(r"^https?://", re.I)
MAGNET_RE = re.compile(r"^magnet:\?.*xt=urn:btih:[0-9a-z]{32,40}", re.I)
ANSI_RE = re.compile(r"\x1b\[[0-9;]*[A-Za-z]")

# SponsorBlock categories that are cut out of downloads
SPONSOR_CATEGORIES = "sponsor,selfpromo,interaction"

MP4_HEIGHTS = {"best", "2160", "1440", "1080", "720", "480", "360"}
MP3_BITRATES = {"320", "256", "192", "128"}


# ----------------------------------------------------------------- optional password (for other devices)
# Running the app for a phone or a tablet means it listens on your network. Set GADAY_PASSWORD and every page,
# download and stream asks for it once (a sign-in page, then a cookie that lasts 30 days).

def _session_value() -> str:
    return hmac.new((ACCESS_PASSWORD or "").encode(), b"gaday-session", hashlib.sha256).hexdigest()


LOGIN_PAGE = """<!doctype html><html lang="en"><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1, viewport-fit=cover">
<meta name="color-scheme" content="dark"><title>GadayBox</title>
<style>
  html{background:#101216}body{margin:0;min-height:100vh;display:grid;place-items:center;font:16px system-ui,sans-serif;color:#e9ebef}
  form{width:min(340px,86vw);display:grid;gap:14px}h1{margin:0 0 6px;font-weight:500;font-size:28px;letter-spacing:-.03em}
  input,button{height:50px;border-radius:14px;border:1px solid #2a2f38;background:#171a21;color:inherit;padding:0 16px;font:inherit}
  button{background:#bcc7ff;color:#10121a;border:0;font-weight:600}p{margin:0;color:#f08c85;min-height:1.2em;font-size:14px}
</style></head><body><form method="post" action="/login"><h1>GadayBox</h1>
<input type="password" name="password" placeholder="Password" autofocus autocomplete="current-password">
<button type="submit">Open</button><p>__MSG__</p></form></body></html>"""


@app.before_request
def require_password():
    if not ACCESS_PASSWORD:
        return None
    # the web-app files must load without signing in, so "Add to Home Screen" can read them
    if request.path in ("/login", "/manifest.webmanifest") or request.path.startswith("/icons/"):
        return None
    cookie = request.cookies.get("gaday_session", "")
    if hmac.compare_digest(cookie, _session_value()):
        return None
    if request.path.startswith("/api/"):
        return jsonify(error="Please sign in again."), 401
    return redirect("/login")


@app.route("/login", methods=["GET", "POST"])
def login():
    if not ACCESS_PASSWORD:
        return redirect("/")
    if request.method == "POST":
        if hmac.compare_digest(request.form.get("password", ""), ACCESS_PASSWORD):
            resp = redirect("/")
            resp.set_cookie("gaday_session", _session_value(), max_age=30 * 24 * 3600, httponly=True, samesite="Lax")
            return resp
        return Response(LOGIN_PAGE.replace("__MSG__", "That password isn\u2019t right."), status=401, content_type="text/html")
    return Response(LOGIN_PAGE.replace("__MSG__", ""), content_type="text/html")


# ----------------------------------------------------------------- helpers

def clean_error(err: Exception) -> str:
    msg = ANSI_RE.sub("", str(err)).strip()
    msg = re.sub(r"^ERROR:\s*", "", msg)
    msg = re.sub(r"^\[[^\]]+\]\s*[\w-]*:\s*", "", msg)  # "[youtube] abc123: "
    low = msg.lower()
    if "ffmpeg" in low and ("not found" in low or "not installed" in low):
        return "ffmpeg was not found. Install it and make sure it is on your PATH."
    if "sign in to confirm" in low or "not a bot" in low:
        return ("YouTube is asking for a sign-in. Start the app with "
                "COOKIES_FROM_BROWSER=chrome (or firefox) so yt-dlp can use your browser session.")
    if "private video" in low:
        return "This video is private."
    if "video unavailable" in low or "this video is not available" in low:
        return "This video is unavailable."
    if ("unable to download webpage" in low or "unable to connect" in low or "name resolution" in low
            or "getaddrinfo" in low or "connection refused" in low or "timed out" in low):
        return "Couldn't reach that site. Check the link and your internet connection."
    if "http error 403" in low:
        return "The site refused the download (HTTP 403). Try again, or update the app."
    if "http error 404" in low:
        return "That file no longer exists (HTTP 404)."
    if "unsupported url" in low:
        return "That link isn't supported. Paste a video or playlist link."
    return msg.splitlines()[0][:300] if msg else "Something went wrong."


def base_opts() -> dict:
    opts = {
        "quiet": True,
        "no_warnings": True,
        "noprogress": True,
        "socket_timeout": 20,
        "retries": 5,
        "fragment_retries": 5,
    }
    if BIN_DIR:
        opts["ffmpeg_location"] = str(BIN_DIR)
    if COOKIES_FROM_BROWSER:
        opts["cookiesfrombrowser"] = (COOKIES_FROM_BROWSER,)
    # Recent YouTube needs an external JS runtime. yt-dlp uses Deno by default;
    # fall back to Node when Deno isn't installed.
    if not shutil.which("deno") and shutil.which("node"):
        opts["js_runtimes"] = {"node": {}}
    return opts


def human_duration(seconds) -> str:
    if not seconds:
        return ""
    seconds = int(seconds)
    h, rem = divmod(seconds, 3600)
    m, s = divmod(rem, 60)
    return f"{h}:{m:02d}:{s:02d}" if h else f"{m}:{s:02d}"


def safe_name(name: str) -> str:
    name = re.sub(r'[<>:"/\\|?*\x00-\x1f]', "", name).strip(" .")
    return name[:120] or "download"


def pick_thumbnail(meta: dict) -> str | None:
    if meta.get("thumbnail"):
        return meta["thumbnail"]
    thumbs = meta.get("thumbnails") or []
    if thumbs:
        return thumbs[-1].get("url")
    return None


def spotify_info(url: str) -> dict:
    """A Spotify track, album, playlist or artist, read by spotDL. Everything is downloaded as MP3."""
    if spotifylink.is_short(url):
        url = spotifylink.expand_short(url)
    if not spotifylink.available():
        raise spotifylink.SpotifyError("Spotify links need spotDL, which isn't installed here.")
    info = spotifylink.resolve(url)
    tracks = info["tracks"]
    entries = [{"index": i, "title": f"{t['artist']} - {t['name']}" if t.get("artist") else t["name"],
                "duration": human_duration(t.get("duration"))} for i, t in enumerate(tracks, start=1)]
    base = {"spotify": True, "audio_only": True, "url": spotifylink.canonical(url), "title": info["title"],
            "uploader": info["owner"], "thumbnail": info["cover"], "heights": [], "video_and_list": False}
    if info["kind"] == "track":
        return base | {"kind": "video", "duration": human_duration(tracks[0].get("duration"))}
    return base | {"kind": "playlist", "count": len(entries), "entries": entries}


def torrent_info(url: str) -> dict:
    """What we can tell about a magnet link or .torrent link before aria2c fetches it."""
    if url.lower().startswith("magnet:"):
        m = downloads.magnet_info(url)
        title = m["name"] or "Magnet link"
    else:
        from urllib.parse import unquote, urlparse
        title = Path(unquote(urlparse(url).path)).stem or "Torrent"
    return {"kind": "torrent", "title": title, "name": title, "url": url, "size": None, "thumbnail": None,
            "uploader": "", "heights": [], "video_and_list": False, "available": bool(downloads.aria2c_path())}


def direct_file_info(url: str) -> dict | None:
    """A link to a plain file (zip, pdf, installer, image...) that no site extractor understands."""
    try:
        meta = downloads.probe(url, {})
    except Exception:  # noqa: BLE001
        return None
    if not meta["mime"] or meta["mime"].startswith("text/html") or meta["mime"].startswith("application/xhtml"):
        return None
    if meta["mime"] == "application/x-bittorrent":
        return torrent_info(meta["final_url"] or url)
    from urllib.parse import unquote, urlparse
    name = meta["name"] or Path(unquote(urlparse(meta["final_url"] or url).path)).name or "download"
    if not Path(name).suffix:
        import mimetypes
        name += mimetypes.guess_extension(meta["mime"]) or ""
    return {"kind": "file", "title": name, "name": name, "size": meta["size"], "mime": meta["mime"],
            "url": meta["final_url"] or url, "resumable": meta["ranges"], "thumbnail": None, "uploader": "",
            "heights": [], "video_and_list": False, "category": downloads.category_of(name)}


# ----------------------------------------------------------------- info

@app.post("/api/torrent/files")
def api_torrent_files():
    url = ((request.get_json(silent=True) or {}).get("url") or "").strip()
    if not (MAGNET_RE.match(url) or URL_RE.match(url)):
        return jsonify(error="Invalid magnet or torrent link."), 400
    try:
        return jsonify(downloads.torrent_files(url, DATA_DIR))
    except Exception as e:  # noqa: BLE001
        return jsonify(error=str(e) or "Couldn't read the file list."), 502


@app.post("/api/info")
def api_info():
    data = request.get_json(silent=True) or {}
    url = (data.get("url") or "").strip()
    only_video = bool(data.get("only_video"))

    if spotifylink.is_spotify(url) or spotifylink.is_short(url):
        try:
            return jsonify(spotify_info(url))
        except spotifylink.SpotifyError as e:
            return jsonify(error=str(e)), 422
    if MAGNET_RE.match(url):
        return jsonify(torrent_info(url))
    if url.lower().startswith("magnet:"):
        return jsonify(error="That magnet link is incomplete. Copy the whole link and try again."), 400
    if not URL_RE.match(url):
        return jsonify(error="Paste a full link that starts with http://, https:// or magnet:"), 400
    if re.search(r"\.torrent(\?|#|$)", url, re.I):
        return jsonify(torrent_info(url))

    opts = base_opts() | {
        "skip_download": True,
        "noplaylist": only_video,
        "extract_flat": "in_playlist",
    }
    try:
        with yt_dlp.YoutubeDL(opts) as ydl:
            meta = ydl.extract_info(url, download=False)
    except Exception as e:  # noqa: BLE001
        direct = direct_file_info(url)
        if direct:
            return jsonify(direct)
        return jsonify(error=clean_error(e)), 422 if isinstance(e, DownloadError) else 500

    if not meta:
        return jsonify(error="Couldn't read anything from that link."), 422

    # yt-dlp reports any link that isn't a web page as a "direct" video; plain files go the file way
    if meta.get("direct") and f".{(meta.get('ext') or '').lower()}" not in downloads.MEDIA_EXT:
        direct = direct_file_info(url)
        if direct:
            return jsonify(direct)

    # a link like watch?v=...&list=... carries both a video and a playlist
    video_and_list = bool(re.search(r"[?&]v=|youtu\.be/", url)) and "list=" in url

    if meta.get("_type") == "playlist":
        entries = []
        for i, e in enumerate(meta.get("entries") or [], start=1):
            if not e:
                continue
            entries.append({
                "index": i,
                "title": e.get("title") or f"Video {i}",
                "duration": human_duration(e.get("duration")),
            })
        thumb = pick_thumbnail(meta)
        if not thumb:
            first = next(iter(meta.get("entries") or []), None)
            thumb = pick_thumbnail(first) if first else None
        return jsonify(
            kind="playlist",
            title=meta.get("title") or "Playlist",
            uploader=meta.get("uploader") or meta.get("channel") or "",
            thumbnail=thumb,
            count=len(entries),
            entries=entries,
            video_and_list=video_and_list,
            heights=[],
        )

    heights = sorted(
        {f["height"] for f in meta.get("formats", [])
         if f.get("height") and f.get("vcodec") not in (None, "none")},
        reverse=True,
    )
    return jsonify(
        kind="video",
        title=meta.get("title") or "Untitled",
        uploader=meta.get("uploader") or meta.get("channel") or "",
        thumbnail=pick_thumbnail(meta),
        duration=human_duration(meta.get("duration")),
        heights=heights,
        video_and_list=False,
    )


# ----------------------------------------------------------------- search

def human_views(n) -> str:
    if not n:
        return ""
    for limit, suffix in ((1e9, "B"), (1e6, "M"), (1e3, "K")):
        if n >= limit:
            return f"{n / limit:.1f}".rstrip("0").rstrip(".") + f"{suffix} views"
    return f"{int(n)} views"


@app.post("/api/search")
def api_search():
    data = request.get_json(silent=True) or {}
    query = (data.get("query") or "").strip()
    try:
        count = max(1, min(int(data.get("count") or 12), 120))
    except (TypeError, ValueError):
        count = 12
    if not query:
        return jsonify(error="Type something to search for."), 400

    opts = base_opts() | {"skip_download": True, "extract_flat": True}
    try:
        with yt_dlp.YoutubeDL(opts) as ydl:
            meta = ydl.extract_info(f"ytsearch{count}:{query}", download=False)
    except DownloadError as e:
        return jsonify(error=clean_error(e)), 422
    except Exception as e:  # noqa: BLE001
        return jsonify(error=clean_error(e)), 500

    results = []
    for e in (meta or {}).get("entries") or []:
        if not e:
            continue
        vid = e.get("id")
        url = e.get("url") or e.get("webpage_url") or ""
        if not url.startswith("http"):
            if not vid:
                continue
            url = f"https://www.youtube.com/watch?v={vid}"
        thumb = pick_thumbnail(e) or (f"https://i.ytimg.com/vi/{vid}/mqdefault.jpg" if vid else None)
        results.append({
            "url": url,
            "title": e.get("title") or "Untitled",
            "channel": e.get("channel") or e.get("uploader") or "",
            "duration": human_duration(e.get("duration")),
            "views": human_views(e.get("view_count")),
            "thumbnail": thumb,
        })
    if not results:
        return jsonify(error="No videos found. Try different words."), 404
    return jsonify(query=query, results=results)


# ----------------------------------------------------------------- downloads (see downloads.py)

def sponsorblock_postprocessors(fmt: str, quality: str) -> list:
    """Let yt-dlp itself build the right post-processor chain (same as the command line)."""
    args = ["--sponsorblock-remove", SPONSOR_CATEGORIES]
    if fmt == "mp3":
        args = ["-x", "--audio-format", "mp3", "--audio-quality", f"{quality}K", "--embed-metadata"] + args
    return yt_dlp.parse_options(args)[3]["postprocessors"]


DEFAULT_LIBRARY = (Path.home() / "Downloads" / "Gaday downloader") if DESKTOP else (DATA_DIR / "library")
manager = downloads.Manager(DATA_DIR, DOWNLOAD_DIR, DEFAULT_LIBRARY, base_opts, clean_error,
                            sponsorblock_postprocessors, DESKTOP)


@app.post("/api/download")
def api_download():
    data = request.get_json(silent=True) or {}
    url = (data.get("url") or "").strip()
    fmt = data.get("format", "mp4")
    quality = str(data.get("quality", "best"))
    is_playlist = bool(data.get("playlist"))
    items = data.get("items") or None
    count = int(data.get("count") or 1)
    title = (data.get("title") or "Download")[:200]
    thumb = data.get("thumbnail") if isinstance(data.get("thumbnail"), str) and URL_RE.match(data.get("thumbnail") or "") else None

    is_spotify = spotifylink.is_spotify(url)
    if is_spotify:
        if not spotifylink.available():
            return jsonify(error="Spotify links need spotDL, which isn't installed here."), 503
        url, fmt = spotifylink.canonical(url), "mp3"          # Spotify songs always come as MP3

    if fmt == "torrent":
        if not (MAGNET_RE.match(url) or URL_RE.match(url)):
            return jsonify(error="Invalid magnet or torrent link."), 400
        if not downloads.aria2c_path():
            return jsonify(error="Torrent downloads need aria2c, which isn't installed here."), 503
    elif not URL_RE.match(url):
        return jsonify(error="Invalid link."), 400
    if fmt not in ("mp4", "mp3", "file", "torrent"):
        return jsonify(error="Unknown format."), 400
    if fmt == "mp4" and quality not in MP4_HEIGHTS:
        return jsonify(error="Unknown video quality."), 400
    if fmt == "mp3" and quality not in MP3_BITRATES:
        return jsonify(error="Unknown audio quality."), 400
    if fmt in ("mp4", "mp3") and not shutil.which("ffmpeg"):
        return jsonify(error="ffmpeg was not found. Install it and make sure it is on your PATH."), 503

    total = count if is_playlist else 1
    if items:
        try:
            items = sorted({int(i) for i in items if int(i) > 0})
        except (TypeError, ValueError):
            return jsonify(error="Invalid playlist selection."), 400
        if not items:
            return jsonify(error="Select at least one video."), 400
        if count and len(items) >= count:
            items = None
        else:
            total = len(items)

    sponsor = data.get("sponsorblock")
    if sponsor is None:
        sponsor = manager.settings.get("sponsor_cut", False)
    size = data.get("size") if isinstance(data.get("size"), int) else None
    name = (data.get("name") or "")[:200] or None
    job = manager.add(url=url, title=title, thumbnail=thumb, format=fmt, quality=quality if fmt in ("mp4", "mp3") else "",
                      is_playlist=is_playlist, items=items, total=total, sponsorblock=bool(sponsor) and fmt in ("mp4", "mp3") and not is_spotify,
                      size=size, name=name, mime=data.get("mime"), spotify=is_spotify)
    return jsonify(id=job["id"])


# ----------------------------------------------------------------- the app's own player
# Used only when YouTube's own player refuses a video. It finds YouTube's picture and sound streams (these
# have no ads in them) and passes them to the page, which plays and syncs them and offers a quality menu.

PREVIEW_CLIENTS = [None, ["default", "-android_sdkless"], ["android"], ["web_embedded"], ["visionos", "web_embedded", "mweb"]]
MAX_PREVIEW_HEIGHT = 1080
UPSTREAM_CHUNK = 8 * 1024 * 1024        # YouTube throttles open-ended downloads, so ask for pieces
streams: dict[str, dict] = {}


def _none(codec) -> bool:
    return codec in (None, "", "none")


def _upstream_headers(item: dict) -> dict:
    return {k: v for k, v in item["headers"].items() if k.lower() != "accept-encoding"}


def _stream_size(item: dict) -> int | None:
    """Total size of a stream, found by asking for its first two bytes. Also proves the stream opens."""
    if item.get("size"):
        return item["size"]
    try:
        with requests.get(item["url"], headers=_upstream_headers(item) | {"Range": "bytes=0-1"},
                          stream=True, timeout=(8, 12)) as r:
            total = None
            content_range = r.headers.get("Content-Range", "")
            if r.status_code == 206 and "/" in content_range:
                total = int(content_range.rsplit("/", 1)[1])
            elif r.status_code == 200 and r.headers.get("Content-Length"):
                total = int(r.headers["Content-Length"])
            item["size"] = total
            return total
    except (requests.RequestException, ValueError):
        return None


def _register(fmt: dict, headers: dict) -> str:
    token = uuid.uuid4().hex
    ext = fmt.get("ext") or "mp4"
    kind = "audio" if _none(fmt.get("vcodec")) else "video"
    streams[token] = {"url": fmt["url"], "headers": fmt.get("http_headers") or headers or {},
                      "mime": f"{kind}/{'mp4' if ext == 'm4a' else ext}", "size": None,
                      "expires": time.time() + 3600}
    return token


def build_qualities(meta: dict) -> list[dict]:
    headers = meta.get("http_headers") or {}
    usable = [f for f in meta.get("formats") or []
              if f.get("url") and f.get("protocol") in ("https", "http")]
    # one file with picture and sound; a site that doesn't say how tall it is gets height 0, shown as "Original"
    def _plain_file(f):         # a direct file link: the site doesn't say what is inside, so trust the extension
        return f.get("vcodec") is None and f.get("acodec") is None and f.get("ext") in ("mp4", "webm", "m4v", "mov")
    progressive = {f.get("height") or 0: f for f in usable
                   if (not _none(f.get("vcodec")) and not _none(f.get("acodec")) and f.get("height")) or _plain_file(f)}
    audio_only = [f for f in usable if _none(f.get("vcodec")) and not _none(f.get("acodec"))]
    best_audio = max(audio_only, key=lambda f: (f.get("ext") == "m4a", min(f.get("abr") or 0, 160)), default=None)

    def codec_rank(f):
        v = (f.get("vcodec") or "").lower()
        return 3 if v.startswith("avc1") else 2 if v.startswith("vp9") or v.startswith("vp09") else 1

    video_only: dict[int, dict] = {}
    for f in usable:
        h = f.get("height")
        if h and h <= MAX_PREVIEW_HEIGHT and not _none(f.get("vcodec")) and _none(f.get("acodec")):
            if h not in video_only or codec_rank(f) > codec_rank(video_only[h]):
                video_only[h] = f

    qualities = []
    for h in sorted({*progressive, *video_only}):
        if h > MAX_PREVIEW_HEIGHT:
            continue
        if h in progressive:                                  # one file with sound: nothing to sync
            qualities.append({"height": h, "label": f"{h}p" if h else "Original", "video": progressive[h], "audio": None})
        elif best_audio:
            qualities.append({"height": h, "label": f"{h}p", "video": video_only[h], "audio": best_audio})
    return [{"height": q["height"], "label": q["label"],
             "video": f"/api/stream/{_register(q['video'], headers)}",
             "audio": f"/api/stream/{_register(q['audio'], headers)}" if q["audio"] else None}
            for q in qualities]


def resolve_preview(url: str) -> dict:
    last = None
    for clients in PREVIEW_CLIENTS:
        opts = base_opts() | {"skip_download": True, "noplaylist": True}
        if clients:
            opts["extractor_args"] = {"youtube": {"player_client": clients}}
        try:
            with yt_dlp.YoutubeDL(opts) as ydl:
                meta = ydl.extract_info(url, download=False)
            qualities = build_qualities(meta)
            if not qualities:
                last = RuntimeError("No playable stream found.")
                continue
            # make sure YouTube really hands out the streams of the middle quality before offering them
            probe = qualities[min(len(qualities) - 1, 1)]
            toks = [probe["video"].rsplit("/", 1)[1]] + ([probe["audio"].rsplit("/", 1)[1]] if probe["audio"] else [])
            if not all(_stream_size(streams[t]) for t in toks):
                last = RuntimeError("The stream was refused (HTTP 403).")
                continue
            return {"id": meta.get("id"), "title": meta.get("title"), "duration": meta.get("duration"),
                    "qualities": qualities}
        except Exception as e:  # noqa: BLE001
            last = e
    raise last or RuntimeError("No playable stream found.")


@app.post("/api/preview")
def api_preview():
    data = request.get_json(silent=True) or {}
    url = (data.get("url") or "").strip()
    if not URL_RE.match(url):
        return jsonify(error="Invalid link."), 400
    try:
        return jsonify(resolve_preview(url))
    except Exception as e:  # noqa: BLE001
        return jsonify(error=clean_error(e)), 422


# ---- last-resort player: a temporary low-quality copy, deleted when the player closes, when the app closes and at the next start
PREVIEW_DIR = Path(tempfile.gettempdir()) / "GadayBox-preview"
_preview_gen = 0


def clear_preview_files() -> None:
    global _preview_gen
    _preview_gen += 1
    shutil.rmtree(PREVIEW_DIR, ignore_errors=True)


clear_preview_files()
atexit.register(clear_preview_files)


@app.post("/api/preview-file")
def api_preview_file():
    """For videos that neither YouTube's player nor streaming can play: download the lowest quality quietly and play that."""
    global _preview_gen
    data = request.get_json(silent=True) or {}
    url = (data.get("url") or "").strip()
    if not URL_RE.match(url):
        return jsonify(error="Invalid link."), 400
    _preview_gen += 1
    gen = _preview_gen
    shutil.rmtree(PREVIEW_DIR, ignore_errors=True)
    PREVIEW_DIR.mkdir(parents=True, exist_ok=True)

    def hook(_d):
        if gen != _preview_gen:
            raise DownloadCancelled("closed")

    last = None
    for clients in PREVIEW_CLIENTS:
        if gen != _preview_gen:
            return jsonify(error="Cancelled."), 499
        opts = base_opts() | {
            "noplaylist": True, "outtmpl": str(PREVIEW_DIR / "clip.%(ext)s"), "format": "bv*+ba/b",
            "format_sort": ["+res", "vcodec:h264", "ext:mp4:m4a"], "merge_output_format": "mp4",
            "progress_hooks": [hook], "overwrites": True,
        }
        if clients:
            opts["extractor_args"] = {"youtube": {"player_client": clients}}
        try:
            with yt_dlp.YoutubeDL(opts) as ydl:
                ydl.download([url])
        except Exception as e:  # noqa: BLE001
            last = e
            if gen != _preview_gen:
                return jsonify(error="Cancelled."), 499
            continue
        files = [f for f in PREVIEW_DIR.glob("clip.*") if f.suffix.lower() in (".mp4", ".webm", ".mkv", ".mov") and f.stat().st_size > 0]
        if gen != _preview_gen:
            return jsonify(error="Cancelled."), 499
        if files:
            q = {"height": 1, "label": "Low", "video": "/api/tempfile/" + files[0].name, "audio": None}
            return jsonify({"id": "", "title": "", "duration": 0, "qualities": [q]})
        last = RuntimeError("No playable stream found.")
    return jsonify(error=clean_error(last or RuntimeError("No playable stream found."))), 422


@app.post("/api/preview-file/clear")
def api_preview_file_clear():
    clear_preview_files()
    return jsonify(ok=True)


@app.get("/api/tempfile/<name>")
def api_tempfile(name: str):
    f = PREVIEW_DIR / Path(name).name
    if not f.is_file():
        abort(404)
    return send_file(f, conditional=True)           # handles Range requests, so seeking works


@app.get("/api/stream/<token>")
def api_stream(token: str):
    item = streams.get(token)
    if not item or item["expires"] < time.time():
        abort(404)
    size = _stream_size(item)
    if not size:
        abort(502)

    start, end, partial = 0, size - 1, False
    match = re.match(r"bytes=(\d*)-(\d*)$", request.headers.get("Range", "").strip())
    if match:
        a, b = match.groups()
        partial = True
        if a == "" and b:                                     # "the last N bytes"
            start = max(0, size - int(b))
        else:
            start = int(a or 0)
            end = min(int(b), size - 1) if b else size - 1
        if start > end or start >= size:
            return Response(status=416, headers={"Content-Range": f"bytes */{size}"})

    def body():
        pos = start
        try:
            while pos <= end:
                stop = min(pos + UPSTREAM_CHUNK - 1, end)
                with requests.get(item["url"], headers=_upstream_headers(item) | {"Range": f"bytes={pos}-{stop}"},
                                  stream=True, timeout=(10, 30)) as r:
                    if r.status_code not in (200, 206) or (r.status_code == 200 and pos > 0):
                        return
                    for chunk in r.iter_content(64 * 1024):
                        if not chunk:
                            continue
                        chunk = chunk[: end - pos + 1]
                        yield chunk
                        pos += len(chunk)
                        if pos > end:
                            return
        except requests.RequestException:
            return

    headers = {"Accept-Ranges": "bytes", "Content-Length": str(end - start + 1)}
    if partial:
        headers["Content-Range"] = f"bytes {start}-{end}/{size}"
    return Response(stream_with_context(body()), status=206 if partial else 200,
                    content_type=item["mime"], headers=headers)


# ----------------------------------------------------------------- jobs, library & settings

@app.get("/api/jobs")
def api_jobs():
    return jsonify(manager.list())


@app.post("/api/jobs/<job_id>/<action>")
def api_job_action(job_id: str, action: str):
    fn = {"pause": manager.pause, "resume": manager.resume, "retry": manager.resume, "cancel": manager.cancel}.get(action)
    if not fn:
        abort(404)
    return jsonify(ok=bool(fn(job_id)))


@app.post("/api/jobs-all/<action>")
def api_jobs_all(action: str):
    fn = {"pause": manager.pause_all, "resume": manager.resume_all, "clear": manager.clear_finished}.get(action)
    if not fn:
        abort(404)
    fn()
    return jsonify(ok=True)


@app.delete("/api/jobs/<job_id>")
def api_delete(job_id: str):
    delete_file = request.args.get("file") == "1"
    if not manager.remove(job_id, delete_file):
        abort(404)
    return jsonify(ok=True)


@app.get("/api/file/<job_id>")
def api_file(job_id: str):
    path = manager.file_for(job_id)
    if not path:
        abort(404)
    inline = request.args.get("inline") == "1"
    if path.is_dir():
        if inline:
            abort(404)
        z = manager.zip_for(job_id)
        return send_file(z, as_attachment=True, download_name=f"{path.name}.zip")
    return send_file(path, as_attachment=not inline, download_name=path.name, conditional=True)


@app.get("/api/settings")
def api_settings():
    return jsonify(manager.get_settings())


@app.post("/api/settings")
def api_settings_update():
    try:
        return jsonify(manager.update_settings(request.get_json(silent=True) or {}))
    except (ValueError, OSError) as e:
        return jsonify(error=str(e) or "That setting couldn't be saved."), 400


@app.get("/api/health")
def api_health():
    return jsonify(
        ytdlp=yt_dlp.version.__version__,
        ffmpeg=bool(shutil.which("ffmpeg")),
        js_runtime=bool(shutil.which("deno") or shutil.which("node")),
        platform="desktop" if DESKTOP else "server",
        torrents=bool(downloads.aria2c_path()),
        spotify=spotifylink.available(),
    )


@app.get("/")
def index():
    return app.send_static_file("index.html")


# ----------------------------------------------------------------- cleanup

def cleanup_loop() -> None:
    while True:
        time.sleep(600)
        for tok in [t for t, v in streams.items() if v["expires"] < time.time()]:
            streams.pop(tok, None)
        zips = DOWNLOAD_DIR / "zips"
        if zips.is_dir():
            for z in zips.iterdir():
                if z.stat().st_mtime < time.time() - 86400:
                    z.unlink(missing_ok=True)


def wipe_leftovers() -> None:
    """Kept for older launchers: leftover work folders are now tidied by the download manager."""


if __name__ == "__main__":
    threading.Thread(target=cleanup_loop, daemon=True).start()
    print(f"\n  GadayBox is running at http://{HOST}:{PORT}\n")
    if HOST not in ("127.0.0.1", "localhost", "::1") and not ACCESS_PASSWORD:
        print("  WARNING: this is open to your whole network. Set GADAY_PASSWORD to protect it.\n")
    app.run(host=HOST, port=PORT, debug=False, threaded=True)
