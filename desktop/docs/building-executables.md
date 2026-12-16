# Building standalone executables

`domegle_app.py` is the PyInstaller entry point and `domegle-single-dir.spec` is the build
recipe. They work as-is on Windows, macOS and Linux — PyInstaller does not
cross-compile, so run the build on each target OS.

```bash
pip install -r requirements.txt -r requirements-build.txt
pyinstaller domegle-single-dir.spec
```

The result is a **one-directory** bundle in `dist/` (`dist/Domegle/Domegle.exe`,
`dist/Domegle.app`, `dist/Domegle/Domegle`). Expect ~600 MB — Qt WebEngine is a
full Chromium.

One-dir, not one-file, on purpose: WebEngine ships a helper process plus a few
hundred MB of resources, and re-unpacking that per launch is slow and breaks
macOS code signing.


Keep a console window (Windows) so `--headless` and `-v` print somewhere:

```bash
DOMEGLE_BUILD_CONSOLE=1 pyinstaller domegle-single-dir.spec
```

Either way the app always writes `~/.domegle/domegle.log`, and any failure
before the window exists lands in `~/.domegle/crash.log`.


> If you want a single executable file, run pyinstaller domegle-single-executable.spec



What the entry point handles that a plain `python -m domegle` gets for free:

* `multiprocessing.freeze_support()` before anything else, so a frozen child
  process does not re-launch the whole app;
* stdio stubs, because a windowed build has `sys.stdout`/`stderr` set to `None`;
* Qt WebEngine resource/locale paths, and disabling the Chromium sandbox on
  Linux where a relocatable bundle cannot ship the setuid helper;
* a crash log, since a windowed build has nowhere to print a traceback.

The spec takes care of two things generic bundling misses: `web/` is copied in
as data (the UI is served over loopback from real files), and the iroh native
library is collected into `iroh/` — `iroh_ffi.py` loads it with ctypes from its
own package directory, so it has to land exactly there.

Platform notes:

* **macOS** — the spec's `BUNDLE` sets `NSCameraUsageDescription` and
  `NSMicrophoneUsageDescription`. Without them macOS denies capture silently and
  the app looks broken rather than un-permitted. Ship signed and notarized if
  you distribute it; add `codesign_identity` / `entitlements_file` in the spec.
* **Linux** — the bundle needs the usual desktop libs present on the host
  (`libxkbcommon`, `libnss3`, GTK/X11 or Wayland client libs). Build on the
  oldest glibc you intend to support.
* **Windows** — the first launch may trip SmartScreen unless the exe is signed.
