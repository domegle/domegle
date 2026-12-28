"""Local plumbing between the Python node and the WebRTC page.

The UI is a normal web page, so it needs two loopback services:

* a static HTTP server for ``web/`` - serving over ``http://127.0.0.1`` gives
  the page a secure context, which ``getUserMedia`` requires;
* a WebSocket the page uses to talk to the node. It carries UI commands one way
  and node events the other, and is guarded by a per-run token so no other
  local page can drive the node.

The node itself runs on its own asyncio loop in a background thread, leaving
the Qt main thread free.
"""

from __future__ import annotations

import asyncio
import functools
import http.server
import json
import logging
import socketserver
import threading
import urllib.parse
from pathlib import Path

from websockets.asyncio.server import serve as ws_serve

from .config import Config
from .core import DomegleCore
from .resources import web_dir

log = logging.getLogger(__name__)


class _QuietHandler(http.server.SimpleHTTPRequestHandler):
    def log_message(self, fmt, *args):  # noqa: D401 - silence stderr spam
        log.debug("http: " + fmt, *args)

    def end_headers(self):
        # The page is single-origin and local; keep it out of any cache so an
        # edited web/ file shows up on reload.
        self.send_header("Cache-Control", "no-store")
        super().end_headers()


class StaticServer:
    """Serves ``web/`` on 127.0.0.1 with an ephemeral port."""

    def __init__(self, host: str, directory: Path):
        handler = functools.partial(_QuietHandler, directory=str(directory))
        socketserver.TCPServer.allow_reuse_address = True
        self._server = socketserver.ThreadingTCPServer((host, 0), handler)
        self._server.daemon_threads = True
        self.host, self.port = self._server.server_address[:2]
        self._thread = threading.Thread(
            target=self._server.serve_forever, name="domegle-http", daemon=True
        )

    def start(self) -> None:
        self._thread.start()

    def stop(self) -> None:
        self._server.shutdown()
        self._server.server_close()

    @property
    def base_url(self) -> str:
        return f"http://{self.host}:{self.port}"


class IpcServer:
    """WebSocket bridge: node events out, UI commands in."""

    def __init__(self, config: Config, core: DomegleCore):
        self.config = config
        self.core = core
        self._server = None
        self._clients: set[asyncio.Queue] = set()
        self.port = 0

    async def start(self) -> None:
        self._server = await ws_serve(self._handle, self.config.http_host, 0)
        self.port = list(self._server.sockets)[0].getsockname()[1]

    async def stop(self) -> None:
        if self._server is not None:
            self._server.close()
            await self._server.wait_closed()

    def emit(self, event: dict) -> None:
        """Called from the node loop; fan the event out to connected pages."""
        payload = json.dumps(event, separators=(",", ":"))
        for queue in list(self._clients):
            try:
                queue.put_nowait(payload)
            except asyncio.QueueFull:
                log.debug("dropping event for a slow UI client")

    async def _handle(self, websocket) -> None:
        query = urllib.parse.urlparse(websocket.request.path).query
        token = urllib.parse.parse_qs(query).get("token", [""])[0]
        if token != self.config.ipc_token:
            log.warning("rejected IPC client with a bad token")
            await websocket.close(code=4401, reason="unauthorized")
            return

        queue: asyncio.Queue = asyncio.Queue(maxsize=512)
        self._clients.add(queue)
        sender = asyncio.create_task(self._sender(websocket, queue))
        try:
            queue.put_nowait(json.dumps(self.core.snapshot(), separators=(",", ":")))
            async for raw in websocket:
                try:
                    msg = json.loads(raw)
                except (TypeError, ValueError):
                    continue
                if isinstance(msg, dict):
                    try:
                        await self.core.handle_command(msg)
                    except Exception:
                        log.exception("command failed: %r", msg.get("c"))
        except Exception as exc:
            log.debug("ipc client dropped: %s", exc)
        finally:
            self._clients.discard(queue)
            sender.cancel()

    async def _sender(self, websocket, queue: asyncio.Queue) -> None:
        try:
            while True:
                payload = await queue.get()
                await websocket.send(payload)
        except asyncio.CancelledError:
            raise
        except Exception as exc:
            log.debug("ipc send failed: %s", exc)


class NodeRuntime:
    """Runs the node on a dedicated asyncio loop in a background thread."""

    def __init__(self, config: Config):
        self.config = config
        self.loop = asyncio.new_event_loop()
        self.core: DomegleCore | None = None
        self.ipc: IpcServer | None = None
        self.static = StaticServer(config.http_host, web_dir())
        self._thread = threading.Thread(target=self._run, name="domegle-node", daemon=True)
        self._ready = threading.Event()
        self._error: BaseException | None = None

    #  control 
    def start(self, timeout: float = 60.0) -> None:
        self.static.start()
        self._thread.start()
        if not self._ready.wait(timeout):
            raise RuntimeError("node failed to start in time")
        if self._error is not None:
            raise RuntimeError(f"node failed to start: {self._error}")

    def stop(self, timeout: float = 10.0) -> None:
        if self.loop.is_running():
            future = asyncio.run_coroutine_threadsafe(self._shutdown(), self.loop)
            try:
                future.result(timeout)
            except Exception as exc:
                log.debug("shutdown error: %s", exc)
            self.loop.call_soon_threadsafe(self.loop.stop)
        self._thread.join(timeout)
        self.static.stop()

    @property
    def url(self) -> str:
        return (
            f"{self.static.base_url}/index.html"
            f"?port={self.ipc.port}&token={urllib.parse.quote(self.config.ipc_token)}"
        )

    # inner 
    def _run(self) -> None:
        asyncio.set_event_loop(self.loop)
        try:
            self.loop.run_until_complete(self._boot())
        except BaseException as exc:  # noqa: BLE001 - surfaced to start()
            self._error = exc
            log.exception("node boot failed")
            self._ready.set()
            return
        self._ready.set()
        try:
            self.loop.run_forever()
        finally:
            self.loop.close()

    async def _boot(self) -> None:
        import iroh

        # uniffi needs to know which loop to hand results back to.
        iroh.iroh_ffi.uniffi_set_default_event_loop(asyncio.get_running_loop())

        core_holder: dict = {}

        def emit(event: dict) -> None:
            ipc = core_holder.get("ipc")
            if ipc is not None:
                ipc.emit(event)

        self.core = DomegleCore(self.config, emit)
        self.ipc = IpcServer(self.config, self.core)
        core_holder["ipc"] = self.ipc
        await self.ipc.start()
        await self.core.start()

    async def _shutdown(self) -> None:
        if self.core is not None:
            await self.core.shutdown()
        if self.ipc is not None:
            await self.ipc.stop()
