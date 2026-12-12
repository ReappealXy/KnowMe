#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""Win32 Native High-DPI Executable Icon Extractor (Zero External Binary Deps).

Extracts real 32x32/48x48 32-bit ARGB icons from Windows .exe files via shell32/user32/gdi32
and caches them as crisp PNGs under %LOCALAPPDATA%\\KnowMe\\icon_cache.
"""
from __future__ import annotations

import ctypes
import ctypes.wintypes as wt
import hashlib
import io
import os
from pathlib import Path
from typing import Dict, Optional

from PIL import Image, ImageDraw, ImageFont

SHGFI_ICON = 0x000000100
SHGFI_LARGEICON = 0x000000000
SHGFI_USEFILEATTRIBUTES = 0x000000010
FILE_ATTRIBUTE_NORMAL = 0x00000080
DIB_RGB_COLORS = 0
BI_RGB = 0


class SHFILEINFOW(ctypes.Structure):
    _fields_ = [
        ("hIcon", wt.HICON),
        ("iIcon", ctypes.c_int),
        ("dwAttributes", wt.DWORD),
        ("szDisplayName", wt.WCHAR * 260),
        ("szTypeName", wt.WCHAR * 80),
    ]


class ICONINFO(ctypes.Structure):
    _fields_ = [
        ("fIcon", wt.BOOL),
        ("xHotspot", wt.DWORD),
        ("yHotspot", wt.DWORD),
        ("hbmMask", wt.HBITMAP),
        ("hbmColor", wt.HBITMAP),
    ]


class BITMAP(ctypes.Structure):
    _fields_ = [
        ("bmType", wt.LONG),
        ("bmWidth", wt.LONG),
        ("bmHeight", wt.LONG),
        ("bmWidthBytes", wt.LONG),
        ("bmPlanes", wt.WORD),
        ("bmBitsPixel", wt.WORD),
        ("bmBits", ctypes.c_void_p),
    ]


class BITMAPINFOHEADER(ctypes.Structure):
    _fields_ = [
        ("biSize", wt.DWORD),
        ("biWidth", wt.LONG),
        ("biHeight", wt.LONG),
        ("biPlanes", wt.WORD),
        ("biBitCount", wt.WORD),
        ("biCompression", wt.DWORD),
        ("biSizeImage", wt.DWORD),
        ("biXPelsPerMeter", wt.LONG),
        ("biYPelsPerMeter", wt.LONG),
        ("biClrUsed", wt.DWORD),
        ("biClrImportant", wt.DWORD),
    ]


class BITMAPINFO(ctypes.Structure):
    _fields_ = [
        ("bmiHeader", BITMAPINFOHEADER),
        ("bmiColors", wt.DWORD * 3),
    ]


_MEM_ICON_CACHE: Dict[str, bytes] = {}
_EXE_PATH_MAP: Dict[str, str] = {}


def register_exe_path(exe_name: str, full_path: str) -> None:
    if exe_name and full_path and os.path.isfile(full_path):
        _EXE_PATH_MAP[exe_name.lower()] = full_path


_U32 = ctypes.WinDLL("user32", use_last_error=True) if os.name == "nt" else None
_G32 = ctypes.WinDLL("gdi32", use_last_error=True) if os.name == "nt" else None
_SH32 = ctypes.WinDLL("shell32", use_last_error=True) if os.name == "nt" else None


def _configure_win32_argtypes() -> None:
    if os.name != "nt":
        return
    _U32.GetIconInfo.argtypes = [ctypes.c_void_p, ctypes.POINTER(ICONINFO)]
    _U32.GetIconInfo.restype = wt.BOOL
    _U32.DestroyIcon.argtypes = [ctypes.c_void_p]
    _U32.DestroyIcon.restype = wt.BOOL
    _U32.GetDC.argtypes = [ctypes.c_void_p]
    _U32.GetDC.restype = ctypes.c_void_p
    _U32.ReleaseDC.argtypes = [ctypes.c_void_p, ctypes.c_void_p]
    _U32.ReleaseDC.restype = ctypes.c_int
    _U32.PrivateExtractIconsW.argtypes = [
        wt.LPCWSTR, ctypes.c_int, ctypes.c_int, ctypes.c_int,
        ctypes.POINTER(ctypes.c_void_p), ctypes.POINTER(wt.UINT), wt.UINT, wt.UINT,
    ]
    _U32.PrivateExtractIconsW.restype = wt.UINT

    _G32.GetObjectW.argtypes = [ctypes.c_void_p, ctypes.c_int, ctypes.c_void_p]
    _G32.GetObjectW.restype = ctypes.c_int
    _G32.GetDIBits.argtypes = [
        ctypes.c_void_p, ctypes.c_void_p, wt.UINT, wt.UINT,
        ctypes.c_void_p, ctypes.POINTER(BITMAPINFO), wt.UINT,
    ]
    _G32.GetDIBits.restype = ctypes.c_int
    _G32.DeleteObject.argtypes = [ctypes.c_void_p]
    _G32.DeleteObject.restype = wt.BOOL

    _SH32.SHGetFileInfoW.argtypes = [
        wt.LPCWSTR, wt.DWORD, ctypes.POINTER(SHFILEINFOW), wt.UINT, wt.UINT,
    ]
    _SH32.SHGetFileInfoW.restype = ctypes.c_size_t


_configure_win32_argtypes()


def _extract_hicon_png(hicon: int) -> Optional[bytes]:
    if not hicon or os.name != "nt":
        return None
    u32, g32 = _U32, _G32

    ii = ICONINFO()
    if not u32.GetIconInfo(ctypes.c_void_p(hicon), ctypes.byref(ii)):
        return None

    try:
        if not ii.hbmColor:
            return None
        bmp = BITMAP()
        if not g32.GetObjectW(ii.hbmColor, ctypes.sizeof(BITMAP), ctypes.byref(bmp)):
            return None
        w, h = int(bmp.bmWidth), int(bmp.bmHeight)
        if w <= 0 or h <= 0 or w > 512 or h > 512:
            return None

        bmi = BITMAPINFO()
        bmi.bmiHeader.biSize = ctypes.sizeof(BITMAPINFOHEADER)
        bmi.bmiHeader.biWidth = w
        bmi.bmiHeader.biHeight = -h  # Top-down DIB
        bmi.bmiHeader.biPlanes = 1
        bmi.bmiHeader.biBitCount = 32
        bmi.bmiHeader.biCompression = BI_RGB

        buf_len = w * h * 4
        buf = ctypes.create_string_buffer(buf_len)
        hdc = u32.GetDC(0)
        try:
            lines = g32.GetDIBits(
                hdc,
                ii.hbmColor,
                0,
                h,
                buf,
                ctypes.byref(bmi),
                DIB_RGB_COLORS,
            )
        finally:
            u32.ReleaseDC(0, hdc)

        if not lines:
            return None

        raw = bytearray(buf.raw)
        # Convert BGRA -> RGBA and detect if alpha channel is all zero (legacy 24-bit icons)
        has_alpha = False
        for i in range(0, buf_len, 4):
            b, g, r, a = raw[i], raw[i + 1], raw[i + 2], raw[i + 3]
            raw[i] = r
            raw[i + 1] = g
            raw[i + 2] = b
            if a != 0:
                has_alpha = True

        if not has_alpha:
            for i in range(3, buf_len, 4):
                raw[i] = 255

        img = Image.frombytes("RGBA", (w, h), bytes(raw))
        out = io.BytesIO()
        img.save(out, format="PNG")
        return out.getvalue()
    finally:
        if ii.hbmColor:
            g32.DeleteObject(ii.hbmColor)
        if ii.hbmMask:
            g32.DeleteObject(ii.hbmMask)


def _extract_exe_icon_win32(target_path: str) -> Optional[bytes]:
    if os.name != "nt" or not target_path:
        return None
    sh32, u32 = _SH32, _U32

    # First try PrivateExtractIconsW at 48x48 for extra-sharp high-DPI icon
    if os.path.isfile(target_path):
        hicon_arr = (ctypes.c_void_p * 1)()
        id_arr = (wt.UINT * 1)()
        extracted = u32.PrivateExtractIconsW(
            target_path,
            0,
            48,
            48,
            hicon_arr,
            id_arr,
            1,
            0,
        )
        if extracted and hicon_arr[0]:
            try:
                png = _extract_hicon_png(int(hicon_arr[0]))
                if png:
                    return png
            finally:
                u32.DestroyIcon(hicon_arr[0])

    sfi = SHFILEINFOW()
    flags = SHGFI_ICON | SHGFI_LARGEICON
    attr = 0
    if not os.path.isfile(target_path):
        flags |= SHGFI_USEFILEATTRIBUTES
        attr = FILE_ATTRIBUTE_NORMAL

    res = sh32.SHGetFileInfoW(
        target_path,
        attr,
        ctypes.byref(sfi),
        ctypes.sizeof(SHFILEINFOW),
        flags,
    )
    if res and sfi.hIcon:
        try:
            return _extract_hicon_png(int(ctypes.cast(sfi.hIcon, ctypes.c_void_p).value or 0))
        finally:
            u32.DestroyIcon(sfi.hIcon)
    return None


def _make_monogram_png(label: str) -> bytes:
    """Clean dark-toned app badge fallback when executable file isn't available locally."""
    palettes = [
        ((16, 185, 129), (6, 95, 70)),
        ((14, 165, 233), (7, 89, 133)),
        ((139, 92, 246), (76, 29, 149)),
        ((245, 158, 11), (146, 64, 14)),
        ((236, 72, 153), (131, 24, 67)),
    ]
    h = int(hashlib.md5(label.encode("utf-8")).hexdigest()[:6], 16)
    fg, bg = palettes[h % len(palettes)]

    img = Image.new("RGBA", (64, 64), (0, 0, 0, 0))
    d = ImageDraw.Draw(img)
    d.rounded_rectangle((2, 2, 61, 61), radius=15, fill=(bg[0], bg[1], bg[2], 235), outline=(fg[0], fg[1], fg[2], 140), width=2)

    ch = (label.strip() or "?")[0].upper()
    try:
        font = ImageFont.truetype("msyhbd.ttc", 28)
    except Exception:
        font = ImageFont.load_default()
    bbox = d.textbbox((0, 0), ch, font=font)
    tw, th = bbox[2] - bbox[0], bbox[3] - bbox[1]
    d.text(((64 - tw) / 2 - bbox[0], (64 - th) / 2 - bbox[1] - 1), ch, fill=(240, 253, 250, 255), font=font)

    buf = io.BytesIO()
    img.save(buf, format="PNG")
    return buf.getvalue()


def _discover_common_exe_path(exe_low: str) -> Optional[str]:
    if exe_low in _EXE_PATH_MAP:
        return _EXE_PATH_MAP[exe_low]
    # Check running processes or common Windows/Program Files locations quickly
    win_dir = os.environ.get("WINDIR", r"C:\Windows")
    local_app = os.environ.get("LOCALAPPDATA", "")
    prog_files = os.environ.get("ProgramFiles", r"C:\Program Files")
    prog_x86 = os.environ.get("ProgramFiles(x86)", r"C:\Program Files (x86)")
    candidates = [
        os.path.join(win_dir, exe_low),
        os.path.join(win_dir, "System32", exe_low),
        os.path.join(local_app, "Programs", "Antigravity", exe_low),
        os.path.join(local_app, "Programs", "Microsoft VS Code", exe_low),
        os.path.join(local_app, "Programs", "cursor", exe_low),
        os.path.join(local_app, "Programs", "Obsidian", exe_low),
        os.path.join(prog_files, "Google", "Chrome", "Application", exe_low),
        os.path.join(prog_x86, "Microsoft", "Edge", "Application", exe_low),
        os.path.join(prog_files, "Tencent", "WeChat", exe_low),
        os.path.join(prog_files, "Tencent", "Weixin", exe_low),
    ]
    for c in candidates:
        if os.path.isfile(c):
            _EXE_PATH_MAP[exe_low] = c
            return c
    return None


def get_app_icon_png(exe_or_id: str, friendly_name: str, cache_dir: Path) -> bytes:
    key = (exe_or_id or friendly_name or "unknown").lower().strip()
    if key in _MEM_ICON_CACHE:
        return _MEM_ICON_CACHE[key]

    cache_dir.mkdir(parents=True, exist_ok=True)
    digest = hashlib.sha1(key.encode("utf-8")).hexdigest()[:16]
    disk_file = cache_dir / f"{digest}.png"
    if disk_file.is_file() and disk_file.stat().st_size > 80:
        data = disk_file.read_bytes()
        _MEM_ICON_CACHE[key] = data
        return data

    png_bytes: Optional[bytes] = None
    if key.endswith(".exe"):
        full_path = _discover_common_exe_path(key)
        if full_path:
            png_bytes = _extract_exe_icon_win32(full_path)

    if not png_bytes:
        png_bytes = _make_monogram_png(friendly_name or exe_or_id or "App")
    else:
        try:
            disk_file.write_bytes(png_bytes)
        except Exception:
            pass

    _MEM_ICON_CACHE[key] = png_bytes
    return png_bytes
