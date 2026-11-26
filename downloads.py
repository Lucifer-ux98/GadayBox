"""
Download manager for GadayBox (Windows app and the server used by browsers).

- A queue that runs a few downloads at the same time and keeps the rest waiting.
- History saved to disk, so downloads survive closing the app.
- Pause, resume, retry and cancel.
- Multi-connection downloading: a file is split into pieces that are fetched at the same time.
  The same engine is plugged into yt-dlp (for YouTube and other sites) and used for plain files.
- A speed limit shared by all downloads.
- Finished files are moved into the library folder (Video / Music / Other).
"""

from __future__ import annotations

import json
import mimetypes
import os
import re
import shutil
import subprocess
import threading
import time
import uuid
from pathlib import Path
from urllib.parse import unquote, urlparse

import requests
import yt_dlp
from yt_dlp.downloader import external as yt_external
from yt_dlp.downloader.common import FileDownloader
from yt_dlp.postprocessor.common import PostProcessor
from yt_dlp.utils import DownloadCancelled


VIDEO_EXT = {".mp4", ".mkv", ".webm", ".mov", ".avi", ".m4v", ".flv", ".3gp", ".ts", ".wmv"}
AUDIO_EXT = {".mp3", ".m4a", ".opus", ".ogg", ".wav", ".flac", ".aac", ".wma"}
MEDIA_EXT = VIDEO_EXT | AUDIO_EXT
ACTIVE = ("queued", "downloading", "processing")
MIN_PART = 1024 * 1024                   # parts are never split below 2 x this
REQUEST_SIZE = 8 * 1024 * 1024           # one request covers at most this much (YouTube slows long requests down)
UA = ("Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
      "(KHTML, like Gecko) Chrome/131.0 Safari/537.36")

DEFAULT_SETTINGS = {
    "connections": 8,        # pieces fetched at the same time per file (1 = plain single connection)
    "speed_limit": 0,        # bytes per second for all downloads together, 0 = no limit
    "max_parallel": 3,       # downloads running at the same time
    "sponsor_cut": False,    # remove SponsorBlock segments by default
    "library_dir": "",       # empty = default folder
}


def category_of(path: Path | str) -> str:
    ext = Path(path).suffix.lower()
    if ext in VIDEO_EXT:
        return "video"
    if ext in AUDIO_EXT:
        return "audio"
    return "other"


def folder_name(cat: str) -> str:
    return {"video": "Video", "audio": "Music"}.get(cat, "Other")


def safe_name(name: str, limit: int = 150) -> str:
    name = re.sub(r'[<>:"/\\|?*\x00-\x1f]', "", name or "").strip(" .")
    return name[:limit] or "download"


def unique_path(path: Path) -> Path:
    if not path.exists():
        return path
    stem, suffix = path.stem, path.suffix
    for i in range(2, 1000):
        candidate = path.with_name(f"{stem} ({i}){suffix}")
        if not candidate.exists():
            return candidate
    return path.with_name(f"{stem} {uuid.uuid4().hex[:6]}{suffix}")


# Public trackers and a DHT starting point, so magnet links that list few or no trackers still find people
# sharing the torrent. aria2c adds these to the torrent's own trackers.
PUBLIC_TRACKERS = ",".join([
    "udp://tracker.opentrackr.org:1337/announce",
    "udp://open.demonii.com:1337/announce",
    "udp://open.stealth.si:80/announce",
    "udp://tracker.torrent.eu.org:451/announce",
    "udp://exodus.desync.com:6969/announce",
    "udp://explodie.org:6969/announce",
    "udp://tracker.dler.org:6969/announce",
    "udp://tracker.openbittorrent.com:6969/announce",
    "https://tracker.tamersunion.org:443/announce",
])
DHT_ENTRY = "dht.transmissionbt.com:6881"


def aria2c_path() -> str | None:
    return shutil.which("aria2c")


def _bytes(num: str, unit: str) -> int:
    mult = {"B": 1, "KIB": 1024, "KB": 1024, "MIB": 1024 ** 2, "MB": 1024 ** 2, "GIB": 1024 ** 3, "GB": 1024 ** 3,
            "TIB": 1024 ** 4, "TB": 1024 ** 4}.get((unit or "B").upper(), 1)
    try:
        return int(float(num) * mult)
    except ValueError:
        return 0


def _eta(text: str) -> int:
    return sum(int(v) * {"h": 3600, "m": 60, "s": 1}[u] for v, u in re.findall(r"(\d+)([hms])", text or ""))


def _torrent_items(work: Path) -> list[Path]:
    """What a torrent download produced: everything in its folder except aria2c's own files."""
    if not work.is_dir():
        return []
    return sorted(p for p in work.iterdir()
                  if not p.name.endswith((".aria2", ".torrent", ".gaday")) and p.name != "dht.dat")


def magnet_info(link: str) -> dict:
    from urllib.parse import parse_qs
    q = parse_qs(link.split("?", 1)[1] if "?" in link else "")
    name = (q.get("dn") or [""])[0]
    xt = next((x for x in q.get("xt", []) if x.lower().startswith("urn:btih:")), "")
    return {"name": name, "hash": xt[9:].lower() if xt else ""}


# ----------------------------------------------------------------- what is inside a torrent

def bdecode(data: bytes):
    """Reads a .torrent file (bencode). Returns Python dicts (bytes keys), lists, ints and bytes."""
    def parse(i: int):
        c = data[i:i + 1]
        if c == b"i":
            j = data.index(b"e", i)
            return int(data[i + 1:j]), j + 1
        if c == b"l":
            i += 1
            out = []
            while data[i:i + 1] != b"e":
                v, i = parse(i)
                out.append(v)
            return out, i + 1
        if c == b"d":
            i += 1
            out = {}
            while data[i:i + 1] != b"e":
                k, i = parse(i)
                v, i = parse(i)
                out[k] = v
            return out, i + 1
        j = data.index(b":", i)
        n = int(data[i:j])
        return data[j + 1:j + 1 + n], j + 1 + n
    value, _ = parse(0)
    return value


def torrent_contents(raw: bytes) -> dict:
    """{"name", "files": [{"index", "path", "size"}], "total"}; index is the number aria2c's --select-file uses."""
    meta = bdecode(raw)
    info = meta[b"info"]

    def text(v) -> str:
        return v.decode("utf-8", "replace") if isinstance(v, bytes) else str(v)

    name = text(info.get(b"name.utf-8") or info.get(b"name") or b"")
    files = []
    if b"files" in info:
        for i, f in enumerate(info[b"files"], start=1):
            if f.get(b"attr", b"") and b"p" in f.get(b"attr", b""):      # padding files are not real files
                continue
            parts = f.get(b"path.utf-8") or f.get(b"path") or []
            files.append({"index": i, "path": "/".join(text(p) for p in parts), "size": int(f.get(b"length", 0))})
    else:
        files.append({"index": 1, "path": name, "size": int(info.get(b"length", 0))})
    return {"name": name, "files": files, "total": sum(f["size"] for f in files)}


_torrent_cache: dict[str, dict] = {}


def torrent_files(url: str, data_dir: Path, timeout: int = 75) -> dict:
    """Lists the files in a magnet link (aria2c fetches just the torrent's details from other people) or a .torrent link."""
    key = url.strip()
    if key in _torrent_cache:
        return _torrent_cache[key]
    if key.lower().startswith("magnet:"):
        exe = aria2c_path()
        if not exe:
            raise RuntimeError("Torrents need aria2c, which isn't installed here.")
        tag = uuid.uuid4().hex[:8]
        tmp = data_dir / "torrent-lookup" / tag
        tmp.mkdir(parents=True, exist_ok=True)
        cmd = [exe, f"--dir={tmp}", "--bt-metadata-only=true", "--bt-save-metadata=true", "--seed-time=0",
               "--enable-dht=true", f"--dht-file-path={data_dir / 'dht.dat'}", f"--dht-entry-point={DHT_ENTRY}",
               f"--bt-tracker={PUBLIC_TRACKERS}", "--enable-peer-exchange=true", "--bt-enable-lpd=true",
               "--bt-tracker-connect-timeout=10", "--bt-tracker-timeout=20", "--console-log-level=error",
               "--enable-color=false", "--", key]
        proc = subprocess.Popen(cmd, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, cwd=str(tmp))
        deadline = time.monotonic() + timeout
        found = None
        try:
            while time.monotonic() < deadline:
                found = next(iter(tmp.glob("*.torrent")), None)
                if found and proc.poll() is not None:
                    break
                if found:                      # aria2c exits by itself right after saving; don't wait long
                    time.sleep(0.5)
                    break
                if proc.poll() is not None:
                    break
                time.sleep(0.5)
        finally:
            if proc.poll() is None:
                proc.terminate()
                try:
                    proc.wait(timeout=5)
                except subprocess.TimeoutExpired:
                    proc.kill()
        if not found:
            shutil.rmtree(tmp, ignore_errors=True)
            raise RuntimeError("Couldn't get the file list: few people are sharing this torrent right now.")
        raw = found.read_bytes()
        shutil.rmtree(tmp, ignore_errors=True)
    else:
        r = requests.get(key, headers={"User-Agent": UA}, timeout=30, stream=True)
        r.raise_for_status()
        raw = r.raw.read(8 * 1024 * 1024 + 1, decode_content=True)
        if len(raw) > 8 * 1024 * 1024:
            raise RuntimeError("That torrent file is too big.")
    try:
        result = torrent_contents(raw)
    except Exception as e:  # noqa: BLE001
        raise RuntimeError("That isn't a valid torrent.") from e
    _torrent_cache[key] = result
    return result


# ----------------------------------------------------------------- child processes (ffmpeg)
# Pausing or cancelling must also stop ffmpeg, which yt-dlp starts for merging and converting.

_procs: list[tuple[subprocess.Popen, str]] = []
_procs_lock = threading.Lock()
_orig_popen_init = subprocess.Popen.__init__


def _tracking_popen_init(self, *args, **kwargs):
    _orig_popen_init(self, *args, **kwargs)
    try:
        cmd = args[0] if args else kwargs.get("args")
        text = " ".join(map(str, cmd)) if isinstance(cmd, (list, tuple)) else str(cmd)
        with _procs_lock:
            _procs[:] = [(p, t) for p, t in _procs if p.poll() is None]
            _procs.append((self, text))
    except Exception:  # noqa: BLE001
        pass


subprocess.Popen.__init__ = _tracking_popen_init


def kill_processes_for(marker: str) -> None:
    with _procs_lock:
        targets = [p for p, t in _procs if marker in t and p.poll() is None]
    for p in targets:
        try:
            p.terminate()
        except Exception:  # noqa: BLE001
            pass


# ----------------------------------------------------------------- shared speed limit

class RateLimiter:
    def __init__(self):
        self.rate = 0
        self.allowance = 0.0
        self.last = time.monotonic()
        self.lock = threading.Lock()

    def take(self, n: int) -> None:
        while True:
            with self.lock:
                rate = self.rate
                if rate <= 0:
                    return
                now = time.monotonic()
                self.allowance = min(rate, self.allowance + (now - self.last) * rate)
                self.last = now
                if self.allowance >= n or self.allowance >= rate * 0.9:
                    self.allowance -= n
                    return
                wait = (n - self.allowance) / rate
            time.sleep(min(max(wait, 0.01), 0.5))


limiter = RateLimiter()


# ----------------------------------------------------------------- multi-connection downloader

class Stopped(Exception):
    pass


def probe(url: str, headers: dict) -> dict:
    """Size, range support, file name and type of a URL, from a request for its first byte."""
    h = {"User-Agent": UA} | headers | {"Range": "bytes=0-0"}
    with requests.get(url, headers=h, stream=True, timeout=(10, 20), allow_redirects=True) as r:
        info = {"final_url": r.url, "status": r.status_code, "mime": (r.headers.get("Content-Type") or "").split(";")[0].strip().lower(),
                "ranges": False, "size": None, "name": None}
        cr = r.headers.get("Content-Range", "")
        if r.status_code == 206 and "/" in cr:
            total = cr.rsplit("/", 1)[1]
            info["size"] = int(total) if total.isdigit() else None
            info["ranges"] = info["size"] is not None
        elif r.status_code == 200 and (r.headers.get("Content-Length") or "").isdigit():
            info["size"] = int(r.headers["Content-Length"])
        cd = r.headers.get("Content-Disposition", "")
        m = re.search(r"filename\*\s*=\s*(?:UTF-8'')?([^;]+)", cd, re.I) or re.search(r'filename\s*=\s*"?([^";]+)"?', cd, re.I)
        if m:
            info["name"] = unquote(m.group(1).strip().strip('"'))
        if r.status_code >= 400:
            raise requests.HTTPError(f"HTTP Error {r.status_code}")
        return info


def _initial_parts(size: int, connections: int) -> list[list[int]]:
    """Split a file into equal parts spread over its whole length, one per connection (like 1DM / IDM).
    Small files get fewer parts so no part is tiny."""
    n = max(1, min(connections, size // (2 * MIN_PART) or 1))
    step = -(-size // n)
    return [[i * step, min(size, (i + 1) * step) - 1, i * step] for i in range(n) if i * step < size]


def _parts_from_old_state(state: dict) -> list[list[int]]:
    """Paused downloads from the previous version stored finished 4 MB chunks; turn them into parts."""
    size, chunk, done = state["size"], state["chunk"], set(state.get("done", []))
    parts: list[list[int]] = []
    count = -(-size // chunk)
    i = 0
    while i < count:
        finished = i in done
        j = i
        while j + 1 < count and ((j + 1) in done) == finished:
            j += 1
        start, end = i * chunk, min(size, (j + 1) * chunk) - 1
        parts.append([start, end, end + 1 if finished else start])
        i = j + 1
    return parts


def fetch(url: str, headers: dict, dest: Path, connections: int, on_progress, total_hint: int | None = None) -> int:
    """Download url into dest the way 1DM / IDM do.

    The file is split into parts spread over its whole length and each connection downloads its own part.
    When a connection finishes, it takes over the second half of the biggest part still downloading, so all
    connections stay busy until the end. Every part is written straight into its place in one file, so there
    is no joining step afterwards. Progress of each part is remembered in dest + '.gaday', so a paused download
    continues where it stopped. on_progress(done, total, speed, eta, extra) is called a few times a second
    (extra holds the part map and the number of open connections) and may raise to stop the download."""
    headers = {"User-Agent": UA} | {k: v for k, v in (headers or {}).items() if k.lower() != "accept-encoding"}
    state_path = Path(str(dest) + ".gaday")
    parts: list[list[int]] | None = None
    size = 0
    if state_path.is_file() and dest.is_file():
        try:
            state = json.loads(state_path.read_text())
            size = int(state["size"])
            parts = [list(map(int, p)) for p in state["parts"]] if "parts" in state else _parts_from_old_state(state)
        except Exception:  # noqa: BLE001
            parts = None

    if parts is None:
        meta = probe(url, headers)
        url = meta["final_url"] or url
        size = meta["size"] or total_hint or 0
        if not (meta["ranges"] and size):
            return _fetch_single(url, headers, dest, size or None, on_progress)
        parts = _initial_parts(size, max(1, connections))
        with open(dest, "wb") as f:
            f.truncate(size)

    lock = threading.Lock()
    stop = threading.Event()
    errors: list[BaseException] = []
    claimed: set[int] = set()          # id() of parts a connection is working on
    open_requests = [0]

    def remaining(p):
        return p[1] - p[2] + 1

    def done_bytes():
        return sum(min(p[2], p[1] + 1) - p[0] for p in parts)

    def save_state():
        with lock:
            data = {"v": 2, "size": size, "parts": [list(p) for p in parts]}
        tmp = Path(str(state_path) + ".tmp")
        tmp.write_text(json.dumps(data))
        os.replace(tmp, state_path)

    def claim():
        """Next part for a connection: an unclaimed unfinished part, or half of the biggest busy part."""
        with lock:
            for p in parts:
                if id(p) not in claimed and remaining(p) > 0:
                    claimed.add(id(p))
                    return p
            busy = [p for p in parts if id(p) in claimed and remaining(p) > 2 * MIN_PART]
            if not busy:
                return None
            victim = max(busy, key=remaining)
            mid = victim[2] + remaining(victim) // 2
            new = [mid, victim[1], mid]
            victim[1] = mid - 1
            parts.insert(parts.index(victim) + 1, new)
            claimed.add(id(new))
            return new

    def download_part(p, session, f):
        while not stop.is_set():
            with lock:
                if p[2] > p[1]:
                    return
                start, end = p[2], min(p[1], p[2] + REQUEST_SIZE - 1)
            for attempt in range(6):
                if stop.is_set():
                    return
                try:
                    with lock:
                        open_requests[0] += 1
                    try:
                        with session.get(url, headers=headers | {"Range": f"bytes={start}-{end}"},
                                         stream=True, timeout=(10, 30)) as r:
                            if r.status_code != 206:
                                raise requests.HTTPError(f"HTTP Error {r.status_code}")
                            for data in r.iter_content(64 * 1024):
                                if stop.is_set():
                                    return
                                with lock:
                                    allowed = min(p[1], end) - p[2] + 1   # the part may have been split meanwhile
                                    pos = p[2]
                                if allowed <= 0:
                                    break
                                data = data[:allowed]
                                limiter.take(len(data))
                                f.seek(pos)
                                f.write(data)
                                with lock:
                                    p[2] = pos + len(data)
                    finally:
                        with lock:
                            open_requests[0] -= 1
                    break
                except Exception:  # noqa: BLE001
                    if attempt == 5:
                        raise
                    time.sleep(1.5 * (attempt + 1))
                    with lock:
                        start, end = p[2], min(p[1], p[2] + REQUEST_SIZE - 1)
                        if start > end:
                            return

    def worker():
        session = requests.Session()
        try:
            with open(dest, "r+b") as f:
                while not stop.is_set():
                    p = claim()
                    if p is None:
                        return
                    try:
                        download_part(p, session, f)
                    finally:
                        with lock:
                            claimed.discard(id(p))
        except BaseException as e:  # noqa: BLE001
            with lock:
                errors.append(e)
            stop.set()

    def part_map():
        with lock:
            return [[round(p[0] / size, 5), round(min(p[2], p[1] + 1) / size, 5), round((p[1] + 1) / size, 5),
                     id(p) in claimed] for p in parts[:64]]

    threads = [threading.Thread(target=worker, daemon=True) for _ in range(max(1, connections))]
    for t in threads:
        t.start()

    started = time.monotonic()
    base = done_bytes()
    samples: list[tuple[float, int]] = []
    last_save = time.monotonic()
    try:
        while any(t.is_alive() for t in threads):
            time.sleep(0.4)
            with lock:
                now_bytes = done_bytes()
                conns = open_requests[0]
            now = time.monotonic()
            samples.append((now, now_bytes))
            samples[:] = [x for x in samples if now - x[0] <= 4]
            speed = (samples[-1][1] - samples[0][1]) / max(0.4, samples[-1][0] - samples[0][0]) if len(samples) > 1 else \
                (now_bytes - base) / max(0.4, now - started)
            eta = int((size - now_bytes) / speed) if speed > 0 else None
            on_progress(now_bytes, size, speed, eta, {"parts": part_map(), "connections": conns})
            if now - last_save > 2:
                save_state()
                last_save = now
    except BaseException:
        stop.set()
        for t in threads:
            t.join(timeout=10)
        save_state()
        raise
    for t in threads:
        t.join()
    save_state()
    if errors:
        raise errors[0]
    if any(remaining(p) > 0 for p in parts):
        raise RuntimeError("The download stopped before it finished.")
    on_progress(size, size, 0, 0, {"parts": part_map(), "connections": 0})
    state_path.unlink(missing_ok=True)
    return size


def _fetch_single(url, headers, dest, size, on_progress) -> int:
    """For servers that don't allow pieces: one connection, starting over each time."""
    got = 0
    started = time.monotonic()
    last = 0.0
    with requests.get(url, headers=headers, stream=True, timeout=(10, 30)) as r:
        r.raise_for_status()
        size = size or (int(r.headers["Content-Length"]) if (r.headers.get("Content-Length") or "").isdigit() else None)
        with open(dest, "wb") as f:
            for data in r.iter_content(64 * 1024):
                limiter.take(len(data))
                f.write(data)
                got += len(data)
                now = time.monotonic()
                if now - last > 0.4:
                    last = now
                    speed = got / max(0.4, now - started)
                    eta = int((size - got) / speed) if size and speed > 0 else None
                    on_progress(got, size, speed, eta)
    on_progress(got, size or got, 0, 0)
    return got


class GadayFD(FileDownloader):
    """Plugs the multi-connection downloader into yt-dlp (chosen with external_downloader={'http': 'gaday'})."""

    @classmethod
    def get_basename(cls):
        return "gaday"

    @classmethod
    def can_download(cls, info_dict, path=None):
        return (info_dict.get("protocol") in ("http", "https") and not info_dict.get("to_stdout")
                and not info_dict.get("is_live") and bool(info_dict.get("url")))

    def real_download(self, filename, info_dict):
        url = info_dict["url"]
        headers = dict(info_dict.get("http_headers") or {})
        try:
            cookie = self.ydl.cookiejar.get_cookie_header(url)
            if cookie:
                headers["Cookie"] = cookie
        except Exception:  # noqa: BLE001
            pass
        tmp = Path(self.temp_name(filename))
        self.report_destination(filename)
        connections = int(self.params.get("concurrent_fragment_downloads") or 4)
        total_hint = info_dict.get("filesize") or None
        started = time.monotonic()

        def progress(done, total, speed, eta, extra=None):
            self._hook_progress({
                "status": "downloading", "downloaded_bytes": done, "total_bytes": total,
                "filename": filename, "tmpfilename": str(tmp), "speed": speed, "eta": eta,
                "elapsed": time.monotonic() - started, "gaday": extra,
            }, info_dict)

        size = fetch(url, headers, tmp, connections, progress, total_hint)
        self.try_rename(str(tmp), filename)
        self._hook_progress({"status": "finished", "downloaded_bytes": size, "total_bytes": size,
                             "filename": filename, "elapsed": time.monotonic() - started}, info_dict)
        return True


GadayFD.EXE_NAME = "gaday"
yt_external._BY_NAME["gaday"] = GadayFD


# ----------------------------------------------------------------- yt-dlp progress for one job

class _Watch(PostProcessor):
    """Runs just before each file of a job is downloaded: notices pause/cancel and the playlist position."""

    def __init__(self, tracker):
        super().__init__(None)
        self.tracker = tracker

    def run(self, info):
        self.tracker.before_item(info)
        return [], info


class Tracker:
    def __init__(self, manager: "Manager", job: dict):
        self.m = manager
        self.job = job
        self.streams = 2 if job["format"] == "mp4" else 1
        self.position = 1
        self.stream_index = 0
        self.last_file = None

    def check_stop(self):
        if self.job.get("_stop"):
            raise DownloadCancelled("stopped")

    def before_item(self, info):
        self.check_stop()
        idx = info.get("playlist_index")
        items = self.job.get("items")
        if idx:
            self.position = items.index(idx) + 1 if items and idx in items else int(idx)
        self.stream_index = 0
        self.streams = len(info.get("requested_formats") or []) or 1
        if self.job["is_playlist"]:
            self.m.update(self.job, message=f"Starting {self.position} of {self.job['total']}")

    def progress(self, d):
        self.check_stop()
        if d["status"] == "downloading":
            fname = d.get("filename")
            if fname != self.last_file:
                self.last_file = fname
                self.stream_index += 1
            total = d.get("total_bytes") or d.get("total_bytes_estimate")
            done = d.get("downloaded_bytes") or 0
            frac = done / total if total else 0
            item = min((max(self.stream_index - 1, 0) + frac) / max(self.streams, 1), 0.99)
            overall = ((self.position - 1) + item) / max(self.job["total"], 1)
            total_job = self.job["total"]
            extra = d.get("gaday") or {}
            self.m.update(
                self.job, status="downloading", progress=round(min(overall, 0.99), 4),
                speed=d.get("speed") or 0, eta=d.get("eta"), downloaded=done, size=total,
                parts=extra.get("parts"), connections=extra.get("connections") or (1 if d.get("speed") else 0),
                message=f"Downloading {self.position} of {total_job}" if total_job > 1 else "Downloading",
            )

    def post(self, d):
        self.check_stop()
        if d["status"] == "started" and d.get("postprocessor") in ("Merger", "NativeMerger", "ExtractAudio", "ModifyChapters", "FFmpegConcat"):
            label = {"Merger": "Merging video and audio", "NativeMerger": "Merging video and audio",
                     "ExtractAudio": "Converting to MP3",
                     "ModifyChapters": "Cutting sponsor segments"}.get(d["postprocessor"], "Finishing")
            if self.job["total"] > 1:
                label += f" ({self.position} of {self.job['total']})"
            self.m.update(self.job, status="processing", speed=0, eta=None, parts=None, connections=0, message=label)


# ----------------------------------------------------------------- the manager

PUBLIC = ("id", "url", "title", "thumbnail", "format", "quality", "kind", "total", "status", "progress",
          "downloaded", "size", "speed", "eta", "message", "name", "category", "created_at", "finished_at",
          "cleared", "is_playlist", "parts", "connections", "peers", "seeds", "spotify", "skipped")


class Manager:
    def __init__(self, data_dir: Path, work_dir: Path, default_library: Path, base_opts, clean_error,
                 sponsor_pps, desktop: bool):
        self.data_dir = data_dir
        self.work_dir = work_dir
        self.default_library = default_library
        self.base_opts = base_opts
        self.clean_error = clean_error
        self.sponsor_pps = sponsor_pps
        self.desktop = desktop
        self.history_file = data_dir / "history.json"
        self.settings_file = data_dir / "download-settings.json"
        self.lock = threading.RLock()
        self.cond = threading.Condition(self.lock)
        self.jobs: dict[str, dict] = {}
        self.running: set[str] = set()
        self.dirty = False
        self.settings = dict(DEFAULT_SETTINGS)
        self._load()
        limiter.rate = int(self.settings.get("speed_limit") or 0)
        threading.Thread(target=self._scheduler, daemon=True).start()
        threading.Thread(target=self._saver, daemon=True).start()

    # ---------------- storage
    def _load(self):
        try:
            self.settings.update(json.loads(self.settings_file.read_text(encoding="utf-8")))
        except Exception:  # noqa: BLE001
            pass
        try:
            items = json.loads(self.history_file.read_text(encoding="utf-8"))
        except Exception:  # noqa: BLE001
            items = []
        for j in items if isinstance(items, list) else []:
            if not isinstance(j, dict) or "id" not in j:
                continue
            if j.get("status") in ACTIVE:
                j.update(status="paused", speed=0, eta=None, message="Paused when the app closed")
            if j.get("status") == "done" and not (j.get("path") and Path(j["path"]).exists()):
                continue            # the file was deleted outside the app
            self.jobs[j["id"]] = j
        keep = {jid for jid, j in self.jobs.items() if j.get("status") != "done"} | {"zips"}
        self.work_dir.mkdir(parents=True, exist_ok=True)
        for child in self.work_dir.iterdir():
            if child.is_dir() and child.name not in keep:
                shutil.rmtree(child, ignore_errors=True)

    def _save_now(self):
        with self.lock:
            data = [{k: v for k, v in j.items() if not k.startswith("_")} for j in self.jobs.values()]
            self.dirty = False
        tmp = self.history_file.with_suffix(".tmp")
        try:
            tmp.write_text(json.dumps(data, ensure_ascii=False), encoding="utf-8")
            os.replace(tmp, self.history_file)
        except Exception:  # noqa: BLE001
            pass

    def _saver(self):
        while True:
            time.sleep(1.5)
            if self.dirty:
                self._save_now()

    def library_root(self) -> Path:
        configured = (self.settings.get("library_dir") or "").strip()
        root = Path(configured) if configured else self.default_library
        try:
            root.mkdir(parents=True, exist_ok=True)
        except Exception:  # noqa: BLE001
            root = self.default_library
            root.mkdir(parents=True, exist_ok=True)
        return root

    def get_settings(self) -> dict:
        with self.lock:
            s = dict(self.settings)
        s["library_dir"] = str(self.library_root())
        s["desktop"] = self.desktop
        return s

    def update_settings(self, data: dict) -> dict:
        with self.lock:
            if "connections" in data:
                self.settings["connections"] = max(1, min(16, int(data["connections"])))
            if "speed_limit" in data:
                self.settings["speed_limit"] = max(0, int(data["speed_limit"]))
                limiter.rate = self.settings["speed_limit"]
            if "max_parallel" in data:
                self.settings["max_parallel"] = max(1, min(6, int(data["max_parallel"])))
            if "sponsor_cut" in data:
                self.settings["sponsor_cut"] = bool(data["sponsor_cut"])
            if "library_dir" in data and self.desktop:
                path = str(data["library_dir"] or "").strip()
                if path and not Path(path).is_absolute():
                    raise ValueError("Choose a full folder path.")
                if path:
                    Path(path).mkdir(parents=True, exist_ok=True)
                self.settings["library_dir"] = path
            self.settings_file.write_text(json.dumps(self.settings), encoding="utf-8")
            self.cond.notify_all()
        return self.get_settings()

    # ---------------- public view
    def public(self, job: dict) -> dict:
        out = {k: job.get(k) for k in PUBLIC}
        if self.desktop and job.get("path"):
            out["path"] = job["path"]
        return out

    def list(self) -> list[dict]:
        with self.lock:
            return [self.public(j) for j in sorted(self.jobs.values(), key=lambda j: j["created_at"], reverse=True)]

    def get(self, job_id: str) -> dict | None:
        with self.lock:
            return self.jobs.get(job_id)

    def update(self, job: dict, **fields):
        with self.lock:
            job.update(fields)
            self.dirty = True

    # ---------------- actions
    def add(self, **fields) -> dict:
        job_id = uuid.uuid4().hex[:12]
        job = {
            "id": job_id, "url": fields["url"], "title": fields.get("title") or "Download",
            "thumbnail": fields.get("thumbnail"), "format": fields["format"], "quality": fields.get("quality") or "",
            "kind": {"mp3": "audio", "file": "file", "torrent": "torrent"}.get(fields["format"], "video"),
            "is_playlist": bool(fields.get("is_playlist")), "items": fields.get("items"),
            "total": fields.get("total") or 1, "sponsorblock": bool(fields.get("sponsorblock")),
            "headers": fields.get("headers") or {}, "mime": fields.get("mime"), "status": "queued", "progress": 0.0, "downloaded": 0,
            "size": fields.get("size"), "speed": 0, "eta": None, "message": "Waiting", "name": fields.get("name"),
            "category": None, "path": None, "created_at": time.time(), "finished_at": None, "cleared": False,
            "spotify": bool(fields.get("spotify")),
        }
        with self.lock:
            self.jobs[job_id] = job
            self.dirty = True
            self.cond.notify_all()
        self._save_now()
        return job

    def pause(self, job_id: str) -> bool:
        with self.lock:
            job = self.jobs.get(job_id)
            if not job or job["status"] not in ACTIVE:
                return False
            if job["status"] == "queued":
                job.update(status="paused", message="Paused")
            else:
                job["_stop"] = "pause"
                job["message"] = "Pausing…"
            self.dirty = True
        kill_processes_for(str(self.work_dir / job_id))
        return True

    def resume(self, job_id: str) -> bool:
        with self.lock:
            job = self.jobs.get(job_id)
            if not job or job["status"] not in ("paused", "error"):
                return False
            job.update(status="queued", message="Waiting", speed=0, eta=None)
            job.pop("_stop", None)
            self.dirty = True
            self.cond.notify_all()
        return True

    def cancel(self, job_id: str) -> bool:
        with self.lock:
            job = self.jobs.get(job_id)
            if not job:
                return False
            if job_id in self.running:
                job["_stop"] = "cancel"
            else:
                self.jobs.pop(job_id, None)
                shutil.rmtree(self.work_dir / job_id, ignore_errors=True)
            self.dirty = True
        kill_processes_for(str(self.work_dir / job_id))
        return True

    def remove(self, job_id: str, delete_file: bool) -> bool:
        with self.lock:
            job = self.jobs.get(job_id)
            if not job:
                return False
            if job["status"] in ACTIVE:
                return self.cancel(job_id)
            self.jobs.pop(job_id, None)
            self.dirty = True
        shutil.rmtree(self.work_dir / job_id, ignore_errors=True)
        if delete_file and job.get("path"):
            p = Path(job["path"])
            try:
                shutil.rmtree(p) if p.is_dir() else p.unlink(missing_ok=True)
            except Exception:  # noqa: BLE001
                pass
        zip_path = self.work_dir / "zips" / f"{job_id}.zip"
        zip_path.unlink(missing_ok=True)
        return True

    def pause_all(self):
        for jid in [j["id"] for j in self.list() if j["status"] in ACTIVE]:
            self.pause(jid)

    def resume_all(self):
        for jid in [j["id"] for j in self.list() if j["status"] == "paused"]:
            self.resume(jid)

    def clear_finished(self):
        with self.lock:
            for j in self.jobs.values():
                if j["status"] == "done":
                    j["cleared"] = True
            for jid in [jid for jid, j in self.jobs.items() if j["status"] == "error"]:
                self.jobs.pop(jid, None)
                shutil.rmtree(self.work_dir / jid, ignore_errors=True)
            self.dirty = True

    # ---------------- running
    def _scheduler(self):
        while True:
            with self.cond:
                while True:
                    limit = int(self.settings.get("max_parallel") or 3)
                    waiting = sorted((j for j in self.jobs.values() if j["status"] == "queued" and j["id"] not in self.running),
                                     key=lambda j: j["created_at"])
                    if waiting and len(self.running) < limit:
                        job = waiting[0]
                        self.running.add(job["id"])
                        job.update(status="downloading", message="Starting")
                        self.dirty = True
                        break
                    self.cond.wait(timeout=2)
            threading.Thread(target=self._run, args=(job,), daemon=True).start()

    def _run(self, job: dict):
        work = self.work_dir / job["id"]
        work.mkdir(parents=True, exist_ok=True)
        try:
            if job["format"] == "file":
                files = self._run_file(job, work)
            elif job["format"] == "torrent":
                files = self._run_torrent(job, work)
            elif job.get("spotify"):
                files = self._run_spotify(job, work)
            else:
                files = self._run_ytdlp(job, work)
            stop = job.get("_stop")
            if stop:
                raise DownloadCancelled(stop)
            self.update(job, status="processing", message="Saving to your library", speed=0, eta=None, parts=None, connections=0)
            self._to_library(job, work, files)
            skipped = job.get("skipped") or []
            job.pop("songs", None)
            self.update(job, status="done", progress=1.0, speed=0, eta=None, finished_at=time.time(),
                        message=f"Done, {len(skipped)} not found" if skipped else "Done")
            shutil.rmtree(work, ignore_errors=True)
        except BaseException as e:  # noqa: BLE001
            stop = job.get("_stop")
            if stop == "cancel":
                with self.lock:
                    self.jobs.pop(job["id"], None)
                    self.dirty = True
                shutil.rmtree(work, ignore_errors=True)
            elif stop == "pause":
                self.update(job, status="paused", speed=0, eta=None, connections=0, peers=None, seeds=None, message="Paused")
            else:
                self.update(job, status="error", speed=0, eta=None, message=self.clean_error(e), finished_at=time.time())
        finally:
            with self.lock:
                job.pop("_stop", None)
                self.running.discard(job["id"])
                self.dirty = True
                self.cond.notify_all()
            self._save_now()

    def _run_file(self, job: dict, work: Path) -> list[Path]:
        name = safe_name(job.get("name") or Path(unquote(urlparse(job["url"]).path)).name or "download")
        if not Path(name).suffix:
            guess = mimetypes.guess_extension(job.get("mime") or "") or ""
            name += guess
        dest = work / name
        self.update(job, name=name, message="Downloading")

        def progress(done, total, speed, eta, extra=None):
            if job.get("_stop"):
                raise Stopped()
            extra = extra or {}
            self.update(job, status="downloading", downloaded=done, size=total, speed=speed, eta=eta,
                        parts=extra.get("parts"), connections=extra.get("connections", 1),
                        progress=round(min(done / total, 0.99), 4) if total else 0, message="Downloading")

        try:
            fetch(job["url"], job.get("headers") or {}, dest, int(self.settings.get("connections") or 1), progress, job.get("size"))
        except Stopped:
            raise DownloadCancelled(job.get("_stop") or "stopped")
        return [dest]

    def _run_torrent(self, job: dict, work: Path) -> list[Path]:
        """Magnet links and .torrent files, downloaded by aria2c. Pausing stops aria2c; its progress file
        (.aria2) and the saved torrent stay in the work folder, so resuming continues where it stopped."""
        exe = aria2c_path()
        if not exe:
            raise RuntimeError("Torrent downloads need aria2c. Reinstall the app, or install aria2 on the server.")
        saved = sorted(work.glob("*.torrent"))
        source = str(saved[0]) if saved else job["url"]           # skip the slow magnet lookup when resuming
        limit = int(self.settings.get("speed_limit") or 0)
        cmd = [exe, f"--dir={work}", "--continue=true", "--seed-time=0", "--bt-save-metadata=true",
               "--follow-torrent=true", "--summary-interval=1", "--console-log-level=warn", "--enable-color=false",
               "--show-console-readout=true", "--auto-save-interval=5", "--file-allocation=none", "--bt-max-peers=80",
               "--enable-dht=true", f"--dht-file-path={self.data_dir / 'dht.dat'}", "--bt-enable-lpd=true",
               f"--dht-entry-point={DHT_ENTRY}", f"--bt-tracker={PUBLIC_TRACKERS}", "--enable-peer-exchange=true",
               "--bt-tracker-connect-timeout=10", "--bt-tracker-timeout=20",
               "--check-certificate=false", "--max-overall-download-limit=" + (str(limit) if limit else "0"),
               "--max-connection-per-server=" + str(max(1, min(16, int(self.settings.get("connections") or 8)))),
               "--split=" + str(max(1, min(16, int(self.settings.get("connections") or 8)))), "--", source]
        if job.get("items"):                                      # only the files the user ticked
            cmd.insert(len(cmd) - 2, "--select-file=" + ",".join(str(i) for i in job["items"]))
        self.update(job, status="downloading", message="Finding peers" if job["url"].startswith("magnet:") else "Starting")
        proc = subprocess.Popen(cmd, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, cwd=str(work))
        lines: list[str] = []
        readout = re.compile(r"\[#(\w+)\s+([\d.]+)([KMGT]?i?B)/([\d.]+)([KMGT]?i?B)(?:\((\d+)%\))?"
                             r"(?:.*?CN:(\d+))?(?:.*?SD:(\d+))?(?:.*?DL:([\d.]+)([KMGT]?i?B))?(?:.*?ETA:(\w+))?")

        # A magnet link first downloads the torrent's details ("[MEMORY][METADATA]"), then the files under a new id.
        # Only progress of an id whose FILE line names a real file counts.
        real_gids: set[str] = set()
        last_gid = [""]
        searching_since = time.monotonic()

        def finding_message():
            waited = time.monotonic() - searching_since
            if waited > 90:
                return "Still finding peers: few people may be sharing this torrent"
            return "Finding peers"

        def reader():
            buf = b""
            while True:
                chunk = proc.stdout.read1(4096) if hasattr(proc.stdout, "read1") else proc.stdout.read(4096)
                if not chunk:
                    break
                buf += chunk
                *done, buf = re.split(rb"[\r\n]", buf)
                for raw in done:
                    line = raw.decode("utf-8", "replace").strip()
                    if not line:
                        continue
                    lines.append(line)
                    del lines[:-40]
                    if line.startswith("FILE:"):
                        if "[MEMORY]" not in line and last_gid[0]:
                            real_gids.add(last_gid[0])
                        continue
                    m = readout.search(line)
                    if not m:
                        continue
                    last_gid[0] = m.group(1)
                    seeds = int(m.group(8)) if m.group(8) else None
                    if m.group(1) not in real_gids:
                        self.update(job, status="downloading", progress=0, speed=0, eta=None, seeds=seeds,
                                    connections=int(m.group(7) or 0), message=finding_message())
                        continue
                    got = _bytes(m.group(2), m.group(3))
                    total = _bytes(m.group(4), m.group(5))
                    speed = _bytes(m.group(9), m.group(10)) if m.group(9) else 0
                    eta = _eta(m.group(11)) if m.group(11) else None
                    self.update(job, status="downloading", downloaded=got, size=total or None, speed=speed, eta=eta,
                                connections=int(m.group(7) or 0), seeds=seeds,
                                progress=round(min(got / total, 0.99), 4) if total else 0, message="Downloading")

        t = threading.Thread(target=reader, daemon=True)
        t.start()
        named = False
        while proc.poll() is None:
            if job.get("_stop"):
                proc.terminate()
                try:
                    proc.wait(timeout=10)
                except subprocess.TimeoutExpired:
                    proc.kill()
                raise DownloadCancelled(job["_stop"])
            if not named:
                top = _torrent_items(work)
                if top:
                    named = True
                    if not job.get("title") or job["title"] in ("Torrent", "Magnet link"):
                        self.update(job, title=top[0].name if len(top) == 1 else job["title"])
            time.sleep(0.5)
        t.join(timeout=5)
        if proc.returncode != 0:
            detail = next((l for l in reversed(lines) if "error" in l.lower() or "exception" in l.lower()), "")
            raise RuntimeError(f"The torrent download stopped (aria2c code {proc.returncode}). {detail}".strip())
        items = _torrent_items(work)
        if not items:
            raise RuntimeError("The torrent finished but no files were found.")
        return items

    def _run_ytdlp(self, job: dict, work: Path) -> list[Path]:
        tracker = Tracker(self, job)
        is_playlist = job["is_playlist"]
        template = "%(playlist_index)03d - %(title).150B.%(ext)s" if is_playlist else "%(title).150B.%(ext)s"
        connections = int(self.settings.get("connections") or 1)
        opts = self.base_opts() | {
            "outtmpl": str(work / template),
            "noplaylist": not is_playlist,
            "windowsfilenames": True,
            "continuedl": True,
            "progress_hooks": [tracker.progress],
            "postprocessor_hooks": [tracker.post],
            "ignoreerrors": bool(is_playlist),
            "concurrent_fragment_downloads": connections,
        }
        if connections > 1:
            opts["external_downloader"] = {"http": "gaday"}
        if job.get("items"):
            opts["playlist_items"] = ",".join(str(i) for i in job["items"])
        if job["format"] == "mp3":
            opts |= {"format": "bestaudio/best",
                     "postprocessors": [{"key": "FFmpegExtractAudio", "preferredcodec": "mp3", "preferredquality": job["quality"] or "320"},
                                        {"key": "FFmpegMetadata", "add_metadata": True}]}
        else:
            quality = job.get("quality") or "best"
            sort = ["res" if quality == "best" else f"res:{quality}", "vcodec:h264", "ext:mp4:m4a"]
            opts |= {"format": "bv*+ba/b", "format_sort": sort, "merge_output_format": "mp4"}
        if job.get("sponsorblock"):
            opts["postprocessors"] = self.sponsor_pps(job["format"], job.get("quality") or "320")

        want = {".mp3"} if job["format"] == "mp3" else {".mp4"}

        def produced() -> list[Path]:
            ok = [p for p in work.iterdir() if p.is_file() and p.suffix.lower() in want
                  and not re.search(r"\.f\d+\.", p.name)]
            if not ok:
                ok = [p for p in work.iterdir() if p.is_file() and p.suffix.lower() in MEDIA_EXT
                      and not re.search(r"\.f\d+\.", p.name)]
            return sorted(ok)

        with yt_dlp.YoutubeDL(dict(opts)) as ydl:
            ydl.add_post_processor(_Watch(tracker), when="before_dl")
            ydl.download([job["url"]])
        files = produced()
        if not files:
            raise RuntimeError("Nothing was downloaded. The video may be restricted or unavailable.")
        return files

    def _run_spotify(self, job: dict, work: Path) -> list[Path]:
        """Spotify links. spotDL reads the song details and finds each song on YouTube Music; the audio is then
        downloaded the same way as any other job (so pause, resume, progress and the speed limit all work) and
        the Spotify title, artists, album and cover are written into each MP3."""
        import spotifylink as sp
        songs = job.get("songs")
        if not songs:
            self.update(job, status="processing", message="Reading the Spotify link", speed=0)
            try:
                songs = sp.resolve(job["url"])["tracks"]
            except sp.SpotifyError as e:
                raise RuntimeError(str(e)) from e
            if job.get("items"):
                songs = [songs[i - 1] for i in job["items"] if 0 < i <= len(songs)]
            if not songs:
                raise RuntimeError("Nothing to download from that Spotify link.")
            job["songs"] = songs
            self.update(job, total=len(songs), is_playlist=len(songs) > 1)

        total = len(songs)
        tracker = Tracker(self, job)
        connections = int(self.settings.get("connections") or 1)
        skipped: list[str] = []
        first_error = ""
        for n, d in enumerate(songs, start=1):
            tracker.check_stop()
            label = f"{d.get('artist') or ''} - {d.get('name') or 'Song'}".strip(" -")
            if (work / f"{n:03d}.mp3").exists():
                continue                                   # finished before a pause or restart
            tracker.position, tracker.stream_index, tracker.streams = n, 0, 1
            self.update(job, status="downloading", speed=0, eta=None, parts=None, connections=0,
                        progress=round((n - 1) / total, 4),
                        message=f"Finding {n} of {total}" if total > 1 else "Finding the song")
            try:
                song = sp.full_song(d)
                source = d.get("download_url") or sp.find(song)
                d["download_url"] = source
            except DownloadCancelled:
                raise
            except Exception as e:  # noqa: BLE001
                tracker.check_stop()
                skipped.append(label)
                first_error = first_error or self.clean_error(e)
                continue

            opts = self.base_opts() | {
                "outtmpl": str(work / f"{n:03d}.%(ext)s"),
                "noplaylist": True,
                "windowsfilenames": True,
                "continuedl": True,
                "progress_hooks": [tracker.progress],
                "postprocessor_hooks": [tracker.post],
                "concurrent_fragment_downloads": connections,
                "format": "bestaudio/best",
                "postprocessors": [{"key": "FFmpegExtractAudio", "preferredcodec": "mp3",
                                    "preferredquality": job["quality"] or "320"}],
            }
            if connections > 1:
                opts["external_downloader"] = {"http": "gaday"}
            try:
                with yt_dlp.YoutubeDL(opts) as ydl:
                    ydl.download([source])
            except DownloadCancelled:
                raise
            except Exception as e:  # noqa: BLE001
                tracker.check_stop()
                skipped.append(label)
                first_error = first_error or self.clean_error(e)
                continue
            mp3 = work / f"{n:03d}.mp3"
            if not mp3.exists():
                skipped.append(label)
                continue
            self.update(job, status="processing", speed=0, eta=None, parts=None, connections=0,
                        message=f"Adding song details ({n} of {total})" if total > 1 else "Adding song details")
            try:
                sp.tag(mp3, song)
            except Exception:  # noqa: BLE001
                pass                                       # a file without tags is still a good file

        job["skipped"] = skipped
        files: list[Path] = []
        for n, d in enumerate(songs, start=1):
            mp3 = work / f"{n:03d}.mp3"
            if not mp3.exists():
                continue
            name = safe_name(f"{d.get('artist') or ''} - {d.get('name') or 'Song'}".strip(" -"), 150) + ".mp3"
            final = unique_path(work / name)
            mp3.rename(final)
            files.append(final)
        if not files:
            raise RuntimeError(("None of the songs could be downloaded. " + first_error).strip())
        return files

    def _to_library(self, job: dict, work: Path, files: list[Path]):
        root = self.library_root()
        if job["format"] == "torrent":
            return self._torrent_to_library(job, root, files)
        cat = category_of(files[0])
        target_dir = root / folder_name(cat)
        if len(files) > 1:
            target_dir = unique_path(target_dir / safe_name(job["title"], 100))
        target_dir.mkdir(parents=True, exist_ok=True)
        moved = []
        for f in files:
            dest = unique_path(target_dir / f.name)
            shutil.move(str(f), dest)
            moved.append(dest)
        if len(moved) == 1:
            path = moved[0]
            size = path.stat().st_size
            name = path.name
        else:
            path = target_dir
            size = sum(p.stat().st_size for p in moved)
            name = target_dir.name
        self.update(job, path=str(path), name=name, size=size, downloaded=size, category=cat)

    def _torrent_to_library(self, job: dict, root: Path, items: list[Path]):
        biggest = max((f for item in items for f in ([item] if item.is_file() else item.rglob("*")) if f.is_file()),
                      key=lambda f: f.stat().st_size, default=items[0])
        cat = category_of(biggest)
        target_dir = root / folder_name(cat)
        target_dir.mkdir(parents=True, exist_ok=True)
        if len(items) == 1:
            dest = unique_path(target_dir / items[0].name)
            shutil.move(str(items[0]), dest)
        else:
            dest = unique_path(target_dir / safe_name(job["title"], 100))
            dest.mkdir(parents=True)
            for item in items:
                shutil.move(str(item), dest / item.name)
        size = dest.stat().st_size if dest.is_file() else sum(f.stat().st_size for f in dest.rglob("*") if f.is_file())
        self.update(job, path=str(dest), name=dest.name, size=size, downloaded=size, category=cat, seeds=None, connections=0)

    # ---------------- files
    def file_for(self, job_id: str) -> Path | None:
        job = self.get(job_id)
        if not job or job["status"] != "done" or not job.get("path"):
            return None
        p = Path(job["path"])
        return p if p.exists() else None

    def zip_for(self, job_id: str) -> Path | None:
        import zipfile
        folder = self.file_for(job_id)
        if not folder or not folder.is_dir():
            return None
        out = self.work_dir / "zips" / f"{job_id}.zip"
        out.parent.mkdir(parents=True, exist_ok=True)
        if not out.exists():
            tmp = out.with_suffix(".tmp")
            with zipfile.ZipFile(tmp, "w", zipfile.ZIP_STORED) as zf:
                for f in sorted(folder.iterdir()):
                    if f.is_file():
                        zf.write(f, f.name)
            os.replace(tmp, out)
        return out
