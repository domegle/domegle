"""Headed smoke test: open the real Qt window and read state out of the page.

Run with:  python tests/test_gui.py
Opens the window, waits for the page to connect to the node over the local
websocket, checks the node id rendered in the header, then closes.
"""

from __future__ import annotations

import shutil
import sys
import tempfile
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))

from PySide6.QtCore import QTimer  # noqa: E402
from PySide6.QtWidgets import QApplication  # noqa: E402

from domegle.bridge import NodeRuntime  # noqa: E402
from domegle.config import Config  # noqa: E402
from domegle.ui import MainWindow  # noqa: E402

PROBE = """
JSON.stringify({
  node: document.getElementById('nodeId').textContent,
  backend: document.getElementById('backendTag').textContent,
  ws: state.ws ? state.ws.readyState : -1,
  status: state.status,
  ticket: document.getElementById('ticketOut').value.length
})
"""


def main() -> int:
    root = Path(tempfile.mkdtemp(prefix="domegle-gui-"))
    config = Config()
    config.state_dir = root
    config.state_dir.mkdir(parents=True, exist_ok=True)
    config.bootstrap = []

    runtime = NodeRuntime(config)
    runtime.start()
    expected = runtime.core.node_id[:8]

    app = QApplication.instance() or QApplication([])
    window = MainWindow(runtime)
    window.show()

    result: dict = {"ok": False, "payload": None, "tries": 0}

    def probe() -> None:
        result["tries"] += 1

        def done(value) -> None:
            result["payload"] = value
            if value and expected in str(value) and '"ws":1' in str(value):
                result["ok"] = True
                app.quit()
            elif result["tries"] > 20:
                app.quit()

        window.page.runJavaScript(PROBE, done)

    timer = QTimer()
    timer.timeout.connect(probe)
    timer.start(1000)
    QTimer.singleShot(30000, app.quit)

    try:
        app.exec()
    finally:
        window.close()
        runtime.stop()
        shutil.rmtree(root, ignore_errors=True)

    print("page state:", result["payload"])
    if result["ok"]:
        print("\nGUI CHECK PASSED")
        return 0
    print("\nGUI CHECK FAILED")
    return 1


if __name__ == "__main__":
    sys.exit(main())
