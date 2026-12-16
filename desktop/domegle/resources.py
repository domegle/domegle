"""Locating bundled files, both from a source checkout and from a frozen build.

PyInstaller unpacks data files into ``sys._MEIPASS`` (one-file) or next to the
executable (one-dir), so nothing may assume ``__file__`` sits inside the source
tree.
"""

from __future__ import annotations

import sys
from pathlib import Path


def is_frozen() -> bool:
    return bool(getattr(sys, "frozen", False))


def bundle_root() -> Path:
    """Directory that bundled data files were unpacked into."""
    meipass = getattr(sys, "_MEIPASS", None)
    if meipass:
        return Path(meipass)
    if is_frozen():
        return Path(sys.executable).resolve().parent
    return Path(__file__).resolve().parent.parent


def web_dir() -> Path:
    """Directory holding index.html / app.js / styles.css."""
    root = bundle_root()
    for candidate in (root / "web", root / "_internal" / "web", root / "domegle" / "web"):
        if (candidate / "index.html").is_file():
            return candidate
    # Source checkout fallback - keeps `python -m domegle` working no matter
    # where it is launched from.
    fallback = Path(__file__).resolve().parent.parent / "web"
    if (fallback / "index.html").is_file():
        return fallback
    raise FileNotFoundError(
        f"could not locate the web/ directory (looked under {root}). "
        "If this is a frozen build, the data files were not bundled."
    )
