# -*- mode: python ; coding: utf-8 -*-
"""PyInstaller spec for Domegle - one directory per platform.

    pyinstaller domegle.spec

One-dir rather than one-file on purpose: Qt WebEngine ships a helper process and
a few hundred MB of resources, and unpacking that into a temp directory on every
launch is slow and, on macOS, breaks code signing. Pass --onefile-style builds
only if you know you need them.

Environment switches:
  DOMEGLE_BUILD_CONSOLE=1   keep a console window (Windows) so `--headless`
                            and `-v` output is visible.
"""

import os
import sys
from pathlib import Path

from PyInstaller.utils.hooks import collect_dynamic_libs, collect_submodules

PROJECT = Path(os.path.abspath(SPECPATH))
CONSOLE = os.environ.get("DOMEGLE_BUILD_CONSOLE", "") not in ("", "0", "false", "False")

# The UI is plain files served over loopback, so they must ride along.
#datas = [(str(PROJECT / "web"), "web")]
datas = [(str(PROJECT / "web"), "web"), (str(PROJECT / "domegleicon.png"), "."),]

# iroh is a uniffi binding: iroh_ffi.py loads iroh_ffi.dll/.so/.dylib from its
# own package directory with ctypes, so the library has to land in `iroh/`.
binaries = collect_dynamic_libs("iroh")

hiddenimports = [
    "iroh",
    "iroh.iroh_ffi",
    *collect_submodules("websockets"),
]

excludes = [
    "tkinter", "test", "unittest", "pydoc_data",
    "matplotlib", "numpy", "PIL", "scipy", "pandas",
    # Qt modules WebEngine does not pull in and this app never touches.
    "PySide6.QtQuick3D", "PySide6.QtCharts", "PySide6.QtDataVisualization",
    "PySide6.Qt3DCore", "PySide6.Qt3DRender", "PySide6.QtBluetooth",
    "PySide6.QtSerialPort", "PySide6.QtMultimediaWidgets", "PySide6.QtSql",
    "PySide6.QtTest", "PySide6.QtDesigner", "PySide6.QtUiTools",
]

a = Analysis(
    [str(PROJECT / "domegle_app.py")],
    pathex=[str(PROJECT)],
    binaries=binaries,
    datas=datas,
    hiddenimports=hiddenimports,
    hookspath=[],
    hooksconfig={},
    runtime_hooks=[],
    excludes=excludes,
    noarchive=False,
    optimize=0,
)

pyz = PYZ(a.pure)

exe = EXE(
    pyz,
    a.scripts,
    [],
    exclude_binaries=True,
    name="Domegle",
    debug=False,
    bootloader_ignore_signals=False,
    strip=False,
    upx=False,          # UPX corrupts Qt WebEngine binaries
    console=CONSOLE,
    disable_windowed_traceback=False,
    argv_emulation=sys.platform == "darwin",   # let macOS pass open-with args
    target_arch=None,
    codesign_identity=None,
    entitlements_file=None,
    icon=str(PROJECT / "domegleicon.ico"),
)

coll = COLLECT(
    exe,
    a.binaries,
    a.datas,
    strip=False,
    upx=False,
    upx_exclude=[],
    name="Domegle",
)

if sys.platform == "darwin":
    # Without these usage strings macOS silently denies camera and microphone,
    # and the app looks broken rather than un-permitted.
    app = BUNDLE(
        coll,
        name="Domegle.app",
        icon=None,
        bundle_identifier="net.domegle.app",
        info_plist={
            "CFBundleName": "Domegle",
            "CFBundleDisplayName": "Domegle",
            "CFBundleShortVersionString": "0.1.0",
            "CFBundleVersion": "0.1.0",
            "NSHighResolutionCapable": True,
            "NSCameraUsageDescription":
                "Domegle uses your camera for video chat with the stranger you are paired with.",
            "NSMicrophoneUsageDescription":
                "Domegle uses your microphone for voice chat with the stranger you are paired with.",
            "NSLocalNetworkUsageDescription":
                "Domegle connects directly to peers on your network to find and reach strangers.",
        },
    )
