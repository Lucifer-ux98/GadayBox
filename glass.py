"""
Windows 11 window effects for GadayBox.

- set_backdrop: the see-through, blurred glass ("acrylic"). Windows 11 22H2+ uses the built-in system backdrop
  for a normal window; frameless (edge-to-edge) windows and Windows 10 use the older accent-policy call,
  which also works on windows without a frame.
- round_corners: Windows 11 rounded corners for the frameless window.
- shadow: the drop shadow a frameless window loses with its frame.
On any other system, supported() is False and nothing happens.
"""

import ctypes
import sys
from ctypes import wintypes

WIN = sys.platform == "win32"


def build() -> int:
    return sys.getwindowsversion().build if WIN else 0


def supported() -> bool:
    return WIN and build() >= 17134          # Windows 10 version 1803 or newer


def is_windows_11() -> bool:
    return WIN and build() >= 22000


class _Margins(ctypes.Structure):
    _fields_ = [("left", ctypes.c_int), ("right", ctypes.c_int), ("top", ctypes.c_int), ("bottom", ctypes.c_int)]


class _AccentPolicy(ctypes.Structure):
    _fields_ = [("state", ctypes.c_int), ("flags", ctypes.c_int), ("color", ctypes.c_uint), ("anim", ctypes.c_int)]


class _CompositionAttrib(ctypes.Structure):
    _fields_ = [("attrib", ctypes.c_int), ("data", ctypes.c_void_p), ("size", ctypes.c_size_t)]


def _dwm_attr(hwnd: int, attr: int, value: int) -> None:
    fn = ctypes.windll.dwmapi.DwmSetWindowAttribute
    fn.argtypes = [wintypes.HWND, wintypes.DWORD, ctypes.c_void_p, wintypes.DWORD]
    v = ctypes.c_int(value)
    fn(hwnd, attr, ctypes.byref(v), 4)


def _extend_frame(hwnd: int, margin: int) -> None:
    fn = ctypes.windll.dwmapi.DwmExtendFrameIntoClientArea
    fn.argtypes = [wintypes.HWND, ctypes.c_void_p]
    m = _Margins(margin, margin, margin, margin)
    fn(hwnd, ctypes.byref(m))


def _accent(hwnd: int, state: int, color: int = 0) -> None:
    policy = _AccentPolicy(state, 2 if state else 0, color, 0)
    data = _CompositionAttrib(19, ctypes.cast(ctypes.pointer(policy), ctypes.c_void_p), ctypes.sizeof(policy))
    fn = ctypes.windll.user32.SetWindowCompositionAttribute
    fn.argtypes = [wintypes.HWND, ctypes.c_void_p]
    fn(hwnd, ctypes.byref(data))


def dark_title(hwnd: int) -> None:
    if supported():
        try:
            _dwm_attr(hwnd, 20, 1)            # DWMWA_USE_IMMERSIVE_DARK_MODE
        except Exception:  # noqa: BLE001
            pass


def round_corners(hwnd: int) -> None:
    if is_windows_11():
        try:
            _dwm_attr(hwnd, 33, 2)            # DWMWA_WINDOW_CORNER_PREFERENCE = DWMWCP_ROUND
        except Exception:  # noqa: BLE001
            pass


def shadow(hwnd: int) -> None:
    """Drop shadow for a frameless window (the same trick pywebview uses for its 'shadow' option)."""
    if supported():
        try:
            _dwm_attr(hwnd, 2, 2)             # DWMWA_NCRENDERING_POLICY = enabled
            _extend_frame(hwnd, 1)
        except Exception:  # noqa: BLE001
            pass


def set_backdrop(hwnd: int, on: bool, frameless: bool = False) -> None:
    """Turn the blurred see-through backdrop on or off for a window handle."""
    if not supported():
        return
    dark_title(hwnd)
    if build() >= 22621 and not frameless:   # Windows 11 22H2 and newer, normal window
        _dwm_attr(hwnd, 38, 3 if on else 1)   # DWMWA_SYSTEMBACKDROP_TYPE: 3 = acrylic, 1 = none
    else:                                     # frameless windows, Windows 10 and early Windows 11
        _accent(hwnd, 4 if on else 0, 0x99161210)   # acrylic + dark tint (ABGR)
    _extend_frame(hwnd, -1 if on else (1 if frameless else 0))
