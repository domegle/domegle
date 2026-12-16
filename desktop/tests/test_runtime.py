"""Smoke test for the local plumbing: static server + IPC websocket + node.

Run with:  python tests/test_runtime.py
"""

from __future__ import annotations

import asyncio
import json
import shutil
import sys
import tempfile
import urllib.request
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))

from websockets.asyncio.client import connect  # noqa: E402

from domegle.bridge import NodeRuntime  # noqa: E402
from domegle.config import Config  # noqa: E402


async def check_ipc(runtime: NodeRuntime) -> None:
    url = f"ws://{runtime.config.http_host}:{runtime.ipc.port}/ipc?token={runtime.config.ipc_token}"
    async with connect(url) as ws:
        snapshot = json.loads(await asyncio.wait_for(ws.recv(), 10))
        assert snapshot["e"] == "state", snapshot
        assert snapshot["node_id"], snapshot
        print("snapshot ok:", snapshot["short_id"], snapshot["backend"], "peers:", snapshot["peers"])

        await ws.send(json.dumps({"c": "set_nick", "nick": "tester"}))
        while True:
            msg = json.loads(await asyncio.wait_for(ws.recv(), 10))
            if msg.get("e") == "state" and msg.get("nickname") == "tester":
                break
        print("command round-trip ok")

    bad = f"ws://{runtime.config.http_host}:{runtime.ipc.port}/ipc?token=wrong"
    try:
        async with connect(bad) as ws:
            await asyncio.wait_for(ws.recv(), 5)
        raise AssertionError("bad token was accepted")
    except AssertionError:
        raise
    except Exception:
        print("bad token rejected ok")


def main() -> int:
    root = Path(tempfile.mkdtemp(prefix="domegle-runtime-"))
    config = Config()
    config.state_dir = root
    config.state_dir.mkdir(parents=True, exist_ok=True)
    config.bootstrap = []
    runtime = NodeRuntime(config)
    try:
        runtime.start()
        print("node:", runtime.core.node_id[:8])
        print("url :", runtime.url)

        for name in ("index.html", "app.js", "styles.css"):
            with urllib.request.urlopen(f"{runtime.static.base_url}/{name}", timeout=10) as resp:
                assert resp.status == 200 and resp.read(), name
        print("static files ok")

        asyncio.run(check_ipc(runtime))
        print("\nALL CHECKS PASSED")
        return 0
    finally:
        runtime.stop()
        shutil.rmtree(root, ignore_errors=True)


if __name__ == "__main__":
    sys.exit(main())
