#!/usr/bin/env python3
"""PyInstaller entry point for Domegle (Windows, macOS and Linux).

Build with the bundled spec, which collects ``web/``, the iroh native library
and the Qt WebEngine runtime:

    pyinstaller domegle.spec

Run it directly for a source checkout too - it behaves exactly like
``python -m domegle``:

    python domegle_app.py --nick alice

Everything a frozen build needs that a normal interpreter gives you for free is
set up here, *before* anything imports Qt or iroh:

* ``multiprocessing.freeze_support`` - a frozen child process re-executes the
  exe, and without this the app would fork copies of itself instead;
* stdio stubs - a windowed build has no console, so ``sys.stdout``/``stderr``
  are ``None`` and any stray ``print`` would raise;
* Qt WebEngine locations - the sandbox and the resource/locale paths have to be
  pointed at the unpacked bundle;
* a crash log next to the app's state, since a windowed build has nowhere else
  to report a failure that happens before the window exists.
"""

from __future__ import annotations

import multiprocessing
import os
import sys
import traceback
from pathlib import Path

# The bundle root is the only import path a frozen build should trust, and a
# source checkout needs its own directory on sys.path when run as a script.
if getattr(sys, "frozen", False):
    _ROOT = Path(getattr(sys, "_MEIPASS", Path(sys.executable).resolve().parent))
else:
    _ROOT = Path(__file__).resolve().parent
if str(_ROOT) not in sys.path:
    sys.path.insert(0, str(_ROOT))


def _install_stdio_stubs() -> None:
    """Windowed builds have no console; give the interpreter somewhere to write."""
    for name in ("stdout", "stderr"):
        if getattr(sys, name, None) is None:
            setattr(sys, name, open(os.devnull, "w", encoding="utf-8"))
    if getattr(sys, "stdin", None) is None:
        sys.stdin = open(os.devnull, "r", encoding="utf-8")


def _configure_qt_webengine() -> None:
    """Point Qt WebEngine at the unpacked runtime and pick a workable sandbox."""
    if not getattr(sys, "frozen", False):
        return

    root = Path(getattr(sys, "_MEIPASS", Path(sys.executable).resolve().parent))
    for base in (root, root / "_internal"):
        resources = base / "PySide6" / "Qt" / "resources"
        translations = base / "PySide6" / "Qt" / "translations" / "qtwebengine_locales"
        if resources.is_dir():
            os.environ.setdefault("QTWEBENGINE_RESOURCES_PATH", str(resources))
            if translations.is_dir():
                os.environ.setdefault("QTWEBENGINE_LOCALES_PATH", str(translations))
            break

    # The Chromium sandbox needs a setuid helper that a relocatable bundle
    # cannot provide on Linux; on Windows and macOS it is fine as shipped.
    if sys.platform.startswith("linux"):
        os.environ.setdefault("QTWEBENGINE_DISABLE_SANDBOX", "1")

    flags = os.environ.get("QTWEBENGINE_CHROMIUM_FLAGS", "")
    if "--enable-features" not in flags:
        # WebRTC needs to reach the network; keep the loopback UI origin usable.
        os.environ["QTWEBENGINE_CHROMIUM_FLAGS"] = (flags + " --autoplay-policy=no-user-gesture-required").strip()


def _crash_log_path() -> Path:
    home = os.environ.get("DOMEGLE_HOME")
    base = Path(home) if home else Path.home() / ".domegle"
    return base / "crash.log"


def _report_crash(exc: BaseException) -> None:
    text = "".join(traceback.format_exception(type(exc), exc, exc.__traceback__))
    try:
        path = _crash_log_path()
        path.parent.mkdir(parents=True, exist_ok=True)
        with path.open("a", encoding="utf-8") as handle:
            handle.write(text + "\n")
    except OSError:
        pass
    try:
        sys.stderr.write(text)
        sys.stderr.flush()
    except Exception:
        pass


def main() -> int:
    # Must come first: a frozen process re-executes this file for every child.
    multiprocessing.freeze_support()
    _install_stdio_stubs()
    _configure_qt_webengine()

    from domegle.main import main as run

    return run(sys.argv[1:])


if __name__ == "__main__":
    try:
        sys.exit(main())
    except SystemExit:
        raise
    except BaseException as exc:  # noqa: BLE001 - last line of defence
        _report_crash(exc)
        sys.exit(1)
