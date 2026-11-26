"""
Windows app for GadayBox.

Starts the local server on a free port and shows it in a native window (Microsoft Edge WebView2).
The window is edge-to-edge in Windows 11 style: no system title bar, the app draws its own, and dragging,
Snap, resizing and maximizing are handed to Windows itself so they behave like any other app.
This is the entry point the installer packages.
"""

import json
import os
import shutil
import socket
import subprocess
import sys
import threading
import webbrowser
from pathlib import Path

NAME = "GadayBox"
os.environ["GADAY_DESKTOP"] = "1"          # tells app.py it runs as the Windows app (library in Downloads)

# A windowed .exe has no console: give stdout/stderr somewhere harmless to write.
if sys.stdout is None:
    sys.stdout = open(os.devnull, "w")
if sys.stderr is None:
    sys.stderr = open(os.devnull, "w")

# Stop ffmpeg / deno from flashing black console windows on Windows.
if sys.platform == "win32":
    _orig_init = subprocess.Popen.__init__

    def _quiet_init(self, *args, **kwargs):
        kwargs["creationflags"] = kwargs.get("creationflags", 0) | 0x08000000  # CREATE_NO_WINDOW
        _orig_init(self, *args, **kwargs)

    subprocess.Popen.__init__ = _quiet_init

import webview  # noqa: E402
from werkzeug.serving import make_server  # noqa: E402

import app as server  # noqa: E402
import glass  # noqa: E402

SETTINGS_FILE = server.DATA_DIR / "settings.json"
OPACITY_NAMES = ("window", "panel", "blur", "window_emerald", "panel_emerald")


def load_settings() -> dict:
    try:
        return json.loads(SETTINGS_FILE.read_text(encoding="utf-8"))
    except Exception:  # noqa: BLE001
        return {}


def save_settings(data: dict) -> None:
    try:
        SETTINGS_FILE.parent.mkdir(parents=True, exist_ok=True)
        SETTINGS_FILE.write_text(json.dumps(data), encoding="utf-8")
    except Exception:  # noqa: BLE001
        pass


settings = load_settings()
GLASS_OK = glass.supported()
# Both of these are chosen when the window is created; changing them takes a restart.
FRAMELESS = sys.platform == "win32" and settings.get("frameless", True)
glass_state = {"window": GLASS_OK and settings.get("glass", True), "on": GLASS_OK and settings.get("glass", True)}


def main_window():
    return webview.windows[0]


def on_ui(fn, wait: bool = True) -> None:
    """Run fn on the window's UI thread."""
    from System import Action

    form = main_window().native
    if wait:
        form.Invoke(Action(fn))
    else:
        form.BeginInvoke(Action(fn))


def hwnd_of(win) -> int:
    return int(win.native.Handle.ToInt64())


# ----------------------------------------------------------------- window look

def apply_glass(on: bool) -> bool:
    """Switch the see-through look on or off for the open window. Returns the state that took effect."""
    try:
        from System.Drawing import Color, ColorTranslator

        form = main_window().native

        def paint():
            # Windows treats pure black as "show the backdrop here" once the frame is extended.
            form.BackColor = Color.Black if on else ColorTranslator.FromHtml("#101216")

        on_ui(paint)
        glass.set_backdrop(hwnd_of(main_window()), on, FRAMELESS)
        if not on and FRAMELESS:
            glass.shadow(hwnd_of(main_window()))
        return on
    except Exception:  # noqa: BLE001
        return False


def style_window() -> None:
    """Windows 11 touches for the edge-to-edge window: rounded corners, shadow, dark frame."""
    try:
        hwnd = hwnd_of(main_window())
        glass.dark_title(hwnd)
        if FRAMELESS:
            glass.round_corners(hwnd)
            if not glass_state["on"]:
                glass.shadow(hwnd)
            fit_maximized_bounds()
    except Exception:  # noqa: BLE001
        pass


def fit_maximized_bounds() -> None:
    """A window without a frame would cover the taskbar when maximized; keep it to the screen's work area."""
    try:
        form = main_window().native
        on_ui(lambda: fit_maximized_bounds_inline(form))
    except Exception:  # noqa: BLE001
        pass


def is_maximized() -> bool:
    try:
        from System.Windows.Forms import FormWindowState

        return main_window().native.WindowState == FormWindowState.Maximized
    except Exception:  # noqa: BLE001
        return False


HIT = {"caption": 2, "left": 10, "right": 11, "top": 12, "topleft": 13, "topright": 14,
       "bottom": 15, "bottomleft": 16, "bottomright": 17}


def native_drag(hit: int) -> None:
    """Hand a mouse press to Windows as if it were on the title bar or a border, so Windows itself moves or
    resizes the window (with Snap, Snap Layouts on Win+Z, shake and normal resize cursors)."""
    import ctypes

    form = main_window().native

    def work():
        if not ctypes.windll.user32.GetAsyncKeyState(0x01) & 0x8000:     # the mouse button was already let go
            return
        if hit == HIT["caption"]:
            fit_maximized_bounds_inline(form)
        ctypes.windll.user32.ReleaseCapture()
        ctypes.windll.user32.SendMessageW(int(form.Handle.ToInt64()), 0x00A1, hit, 0)   # WM_NCLBUTTONDOWN

    on_ui(work, wait=False)


def fit_maximized_bounds_inline(form) -> None:
    try:
        from System.Drawing import Rectangle
        from System.Windows.Forms import Screen

        screen = Screen.FromHandle(form.Handle)
        area, bounds = screen.WorkingArea, screen.Bounds
        # MaximizedBounds is measured from the monitor's own corner
        form.MaximizedBounds = Rectangle(area.X - bounds.X, area.Y - bounds.Y, area.Width, area.Height)
    except Exception:  # noqa: BLE001
        pass


# ----------------------------------------------------------------- ad blocking in YouTube's player

AD_HOSTS = ("doubleclick.net", "googlesyndication.com", "googleadservices.com", "adservice.google.", "pagead2.")
adblock_state = {"done": False}


def is_ad_url(url: str) -> bool:
    u = url.lower()
    host = u.split("/")[2] if "://" in u and u.count("/") >= 2 else ""
    return (any(h in host for h in AD_HOSTS) or "/pagead/" in u or "/api/stats/ads" in u
            or "/ptracking" in u or "/get_midroll_" in u)


def _on_web_request(sender, args) -> None:
    try:
        if is_ad_url(str(args.Request.Uri)):
            args.Response = sender.Environment.CreateWebResourceResponse(None, 204, "No Content", "")
    except Exception:  # noqa: BLE001
        pass


def inject_scripts(win, names: tuple[str, ...]) -> bool:
    """Run the given static/*.js files in every page this window opens, and drop ad network requests."""
    try:
        from System import Action

        form = win.native
        scripts = [(server.RES_DIR / "static" / n).read_text(encoding="utf-8") for n in names]

        def work():
            core = form.webview.CoreWebView2
            for js in scripts:
                core.AddScriptToExecuteOnDocumentCreatedAsync(js)
            core.WebResourceRequested += _on_web_request   # pywebview already asks WebView2 for all requests

        form.Invoke(Action(work))
        return True
    except Exception:  # noqa: BLE001
        return False


def setup_adblock() -> bool:
    if not adblock_state["done"]:
        adblock_state["done"] = inject_scripts(main_window(), ("adblock.js",))
    return adblock_state["done"]


# ----------------------------------------------------------------- what the page can call

def alert(text: str) -> None:
    if sys.platform == "win32":
        import ctypes
        ctypes.windll.user32.MessageBoxW(0, text, NAME, 0x10)
    else:
        print(text, file=sys.stderr)


def free_port() -> int:
    with socket.socket() as s:
        s.bind(("127.0.0.1", 0))
        return s.getsockname()[1]


class Api:
    """Called from the page (window.pywebview.api)."""

    # window
    def get_window(self) -> dict:
        return {"frameless": FRAMELESS, "frameless_setting": settings.get("frameless", True), "maximized": is_maximized()}

    def drag(self) -> bool:
        if FRAMELESS:
            native_drag(HIT["caption"])
        return True

    def resize_edge(self, edge: str) -> bool:
        if FRAMELESS and edge in HIT and edge != "caption" and not is_maximized():
            native_drag(HIT[edge])
        return True

    def minimize(self) -> bool:
        main_window().minimize()
        return True

    def toggle_maximize(self) -> dict:
        try:
            from System.Windows.Forms import FormWindowState

            form = main_window().native

            def work():
                if form.WindowState == FormWindowState.Maximized:
                    form.WindowState = FormWindowState.Normal
                else:
                    fit_maximized_bounds_inline(form)
                    form.WindowState = FormWindowState.Maximized

            on_ui(work)
        except Exception:  # noqa: BLE001
            pass
        return self.get_window()

    def close_window(self) -> bool:
        main_window().destroy()
        return True

    def set_fullscreen(self, on: bool) -> bool:
        """Called by the page when a video enters or leaves full screen."""
        try:
            win = main_window()
            if bool(getattr(win.native, "is_fullscreen", False)) != bool(on):
                win.toggle_fullscreen()
                if not on and glass_state["on"]:
                    apply_glass(True)       # the border change can drop the see-through effect
            return True
        except Exception:  # noqa: BLE001
            return False

    # preferences
    def get_prefs(self) -> dict:
        return {"player": settings.get("player"), "theme": settings.get("theme")}

    def set_pref(self, key: str, value) -> bool:
        if (key == "player" and value in ("youtube", "own")) or (key == "theme" and value in ("midnight", "emerald")):
            settings[key] = value
        elif key == "frameless":
            settings["frameless"] = bool(value)
        else:
            return False
        save_settings(settings)
        return True

    def get_opacity(self) -> dict:
        return {name: settings.get(f"opacity_{name}") for name in OPACITY_NAMES}

    def set_opacity(self, kind: str, value: float) -> bool:
        if kind in OPACITY_NAMES:
            settings[f"opacity_{kind}"] = float(value)
            save_settings(settings)
        return True

    def get_glass(self) -> dict:
        if glass_state["on"]:
            glass_state["on"] = apply_glass(True)
        return {"supported": GLASS_OK, "on": glass_state["on"], "restart": False}

    def set_glass(self, on: bool) -> dict:
        settings["glass"] = bool(on)
        save_settings(settings)
        if not GLASS_OK:
            return {"supported": False, "on": False, "restart": False}
        if on and not glass_state["window"]:
            return {"supported": True, "on": False, "restart": True}   # window was created opaque
        if on:
            glass_state["on"] = apply_glass(True)
        else:
            apply_glass(False)
            glass_state["on"] = False
        return {"supported": True, "on": glass_state["on"], "restart": False}

    def setup_adblock(self) -> bool:
        return setup_adblock()

    # links
    def open_external(self, url: str) -> bool:
        if isinstance(url, str) and url.startswith("https://"):
            webbrowser.open(url)
            return True
        return False

    # files in the library
    def open_file(self, job_id: str) -> bool:
        path = server.manager.file_for(str(job_id))
        if not path:
            return False
        try:
            os.startfile(str(path))          # noqa: S606 - opens with the app Windows uses for this file type
            return True
        except Exception:  # noqa: BLE001
            return False

    def reveal_file(self, job_id: str) -> bool:
        path = server.manager.file_for(str(job_id))
        if not path:
            return False
        try:
            subprocess.Popen(["explorer", "/select,", str(path)])
            return True
        except Exception:  # noqa: BLE001
            return False

    def pick_folder(self) -> str | None:
        kind = webview.FileDialog.FOLDER if hasattr(webview, "FileDialog") else webview.FOLDER_DIALOG
        start = server.manager.get_settings().get("library_dir") or str(Path.home())
        result = main_window().create_file_dialog(kind, directory=start)
        if not result:
            return None
        return result if isinstance(result, str) else result[0]


def main() -> None:
    threading.Thread(target=server.cleanup_loop, daemon=True).start()

    port = free_port()
    httpd = make_server("127.0.0.1", port, server.app, threaded=True)
    threading.Thread(target=httpd.serve_forever, daemon=True).start()

    try:
        webview.settings["ALLOW_DOWNLOADS"] = True
    except Exception:  # older pywebview
        pass

    try:
        win = webview.create_window(
            NAME, f"http://127.0.0.1:{port}/", js_api=Api(),
            width=1180, height=800, min_size=(460, 560), background_color="#101216",
            transparent=glass_state["window"], frameless=FRAMELESS, easy_drag=False,
        )

        def on_shown():
            style_window()

        win.events.shown += on_shown
        webview.start(storage_path=str(server.DATA_DIR / "webview"))
    except Exception as e:  # noqa: BLE001
        alert(f"{NAME} could not open its window.\n\n"
              "It needs Microsoft Edge WebView2, which is built into Windows 10/11. "
              "Install it from https://developer.microsoft.com/microsoft-edge/webview2 and try again.\n\n"
              f"Details: {e}")
    finally:
        httpd.shutdown()


if __name__ == "__main__":
    main()
