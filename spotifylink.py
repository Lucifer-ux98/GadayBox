"""Spotify links, handled with spotDL.

spotDL never downloads from Spotify itself. It reads the song details (title, artists, album, cover) from a
Spotify link, finds the same song on YouTube Music, and Gaday downloads that audio as MP3 and writes the
Spotify details into the file's tags.

This module is the only place that imports spotDL, so the rest of the app still starts if it is missing.
"""
from __future__ import annotations

import re
import threading
import time
from pathlib import Path

LINK_RE = re.compile(
    r"(?:https?://open\.spotify\.com/(?:intl-[a-z-]+/)?|spotify:)(track|album|playlist|artist)[/:]([A-Za-z0-9]{10,32})",
    re.I,
)
SHORT_RE = re.compile(r"^https?://(?:spotify\.link|spotify\.app\.link)/\S+$", re.I)

SLIM_FIELDS = ("name", "artists", "artist", "album_name", "album_artist", "duration", "url", "song_id", "cover_url")


class SpotifyError(Exception):
    """A message that is safe to show to the user."""


def parse(text: str) -> tuple[str, str] | None:
    m = LINK_RE.search(text or "")
    return (m.group(1).lower(), m.group(2)) if m else None


def is_spotify(text: str) -> bool:
    return parse(text) is not None


def is_short(text: str) -> bool:
    return bool(SHORT_RE.match((text or "").strip()))


def canonical(text: str) -> str:
    kind, ident = parse(text)  # type: ignore[misc]
    return f"https://open.spotify.com/{kind}/{ident}"


def expand_short(url: str) -> str:
    """spotify.link/... is a redirect to the real open.spotify.com address."""
    import requests
    try:
        r = requests.get(url, allow_redirects=True, timeout=12, headers={"User-Agent": "Mozilla/5.0"})
        found = parse(r.url) or parse(r.text[:20000])
    except Exception:  # noqa: BLE001
        found = None
    if not found:
        raise SpotifyError("Couldn't open that Spotify short link. Open it in Spotify and copy the full link instead.")
    return f"https://open.spotify.com/{found[0]}/{found[1]}"


def available() -> bool:
    try:
        import spotdl  # noqa: F401
        return True
    except Exception:  # noqa: BLE001
        return False


# ----------------------------------------------------------------- spotDL plumbing

_lock = threading.Lock()
_ready = False
_search_lock = threading.Lock()
_providers: list = []
_cache: dict[str, tuple[float, dict]] = {}
CACHE_SECONDS = 600


def _init() -> None:
    """Start spotDL's Spotify reader once. spotDL 4.6 reads public Spotify data without any keys."""
    global _ready
    with _lock:
        if _ready:
            return
        try:
            from spotdl.utils.spotify import SpotifyClient
        except Exception as e:  # noqa: BLE001
            raise SpotifyError("Spotify links need spotDL, which isn't installed here.") from e
        try:
            SpotifyClient.init(client_id="", client_secret="", no_cache=True)
        except Exception as e:  # noqa: BLE001
            if "already been initialized" not in str(e):
                raise SpotifyError("spotDL could not start.") from e
        _ready = True


def _slim(song) -> dict:
    return {k: getattr(song, k, None) for k in SLIM_FIELDS}


def resolve(url: str) -> dict:
    """Read a Spotify link. Returns {kind, title, owner, cover, tracks: [slim song dicts]}."""
    url = canonical(url)
    hit = _cache.get(url)
    if hit and time.time() - hit[0] < CACHE_SECONDS:
        return hit[1]
    _init()
    kind = parse(url)[0]  # type: ignore[index]
    from spotdl.types.song import Song
    try:
        if kind == "track":
            song = Song.from_url(url)
            info = {"kind": kind, "title": song.name, "owner": ", ".join(song.artists), "cover": song.cover_url,
                    "tracks": [_slim(song)]}
        else:
            from spotdl.types.album import Album
            from spotdl.types.artist import Artist
            from spotdl.types.playlist import Playlist
            cls = {"album": Album, "playlist": Playlist, "artist": Artist}[kind]
            # fetch_songs=False lists the tracks quickly; each song's full details are read when its turn comes
            lst = cls.from_url(url, fetch_songs=False)
            tracks = [_slim(s) for s in lst.songs]
            if not tracks:
                raise SpotifyError("That Spotify link has no songs that can be downloaded.")
            if kind == "album":
                owner = (lst.artist or {}).get("name", "")
            elif kind == "playlist":
                owner = getattr(lst, "author_name", "") or "Spotify playlist"
            else:
                owner = "Artist"
            cover = getattr(lst, "cover_url", None) or next((t["cover_url"] for t in tracks if t.get("cover_url")), None)
            info = {"kind": kind, "title": lst.name, "owner": owner, "cover": cover or None, "tracks": tracks}
    except SpotifyError:
        raise
    except Exception as e:  # noqa: BLE001
        raise SpotifyError(
            "Couldn't read that Spotify link. Check that it is a public track, album, playlist or artist, "
            "and that you are online."
        ) from e
    _cache[url] = (time.time(), info)
    return info


def full_song(d: dict):
    """The complete spotDL Song (genre, ISRC, track number...). Falls back to what the list gave us."""
    from spotdl.types.song import Song
    _init()
    try:
        return Song.from_url(d["url"])
    except Exception:  # noqa: BLE001
        return Song.from_missing_data(**{k: v for k, v in d.items() if k in SLIM_FIELDS})


def find(song) -> str:
    """The YouTube Music (or YouTube) address of the best match for a song."""
    with _search_lock:
        if not _providers:
            from spotdl.providers.audio import YouTube, YouTubeMusic
            _providers.extend([YouTubeMusic(), YouTube()])
        last: Exception | None = None
        for provider in _providers:
            try:
                url = provider.search(song)
            except Exception as e:  # noqa: BLE001
                last = e
                continue
            if url:
                return url
    raise LookupError("No match found" if last is None else str(last)[:120])


def tag(path: Path, song) -> None:
    """Write the Spotify title, artists, album, track number, year and cover art into the MP3."""
    from spotdl.utils.metadata import embed_metadata
    embed_metadata(Path(path), song)
