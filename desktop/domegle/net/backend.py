"""iroh transport backends.

Two shapes of the iroh Python binding exist in the wild:

* stock ``iroh`` (PyPI, 1.x) - endpoint, tickets, ALPNs, bi-streams. No gossip.
* gossip-enabled builds of ``iroh-ffi`` - additionally expose ``GossipNode``
  and ``AppRouterBuilder``.

Both are supported. The backend hides the difference behind one interface:
accept connections per-ALPN, dial peers, and (optionally) broadcast presence on
a gossip topic. When gossip is missing, discovery falls back to the lobby
peer-exchange in :mod:`domegle.net.rendezvous`, which needs nothing but plain
connections.
"""

from __future__ import annotations

import asyncio
import contextlib
import json
import logging

import iroh

from ..config import Config, GOSSIP_APP_ALPN, LOBBY_ALPN, SIGNAL_ALPN, TOPIC_BYTES
from ..protocol import close_connection

log = logging.getLogger(__name__)

HAS_GOSSIP = hasattr(iroh, "GossipNode") and hasattr(iroh, "AppRouterBuilder")


def backend_kind() -> str:
    return "gossip" if HAS_GOSSIP else "rendezvous"


class Backend:
    """Common surface shared by both transports."""

    supports_gossip = False

    def __init__(self, config: Config):
        self.config = config
        self.endpoint = None
        self.node_id: str = ""
        self.ticket: str = ""
        self._queues: dict[bytes, asyncio.Queue] = {
            SIGNAL_ALPN: asyncio.Queue(),
            LOBBY_ALPN: asyncio.Queue(),
        }
        self._tasks: list[asyncio.Task] = []
        self._closed = False

    # ----------------------------------------------------------- lifecycle --
    async def start(self) -> None:  # pragma: no cover - overridden
        raise NotImplementedError

    async def shutdown(self) -> None:
        self._closed = True
        for task in self._tasks:
            task.cancel()
        for task in self._tasks:
            with contextlib.suppress(asyncio.CancelledError, Exception):
                await task
        self._tasks.clear()
        if self.endpoint is not None:
            with contextlib.suppress(Exception):
                await self.endpoint.close()

    def _spawn(self, coro, name: str) -> None:
        self._tasks.append(asyncio.create_task(coro, name=name))

    # -------------------------------------------------------------- common --
    def connections(self, alpn: bytes) -> asyncio.Queue:
        return self._queues[alpn]

    def _endpoint_options(self, alpns: list[bytes]):
        return iroh.EndpointOptions(
            alpns=alpns,
            secret_key=self.config.load_or_create_secret(),
        )

    def _publish_identity(self) -> None:
        addr = self.endpoint.addr()
        self.node_id = str(addr.id())
        self.ticket = str(iroh.EndpointTicket.from_addr(addr))

    def refresh_ticket(self) -> str:
        """Our ticket grows as relay/direct addresses are discovered."""
        try:
            self._publish_identity()
        except Exception as exc:  # endpoint closed
            log.debug("ticket refresh failed: %s", exc)
        return self.ticket

    async def connect(self, ticket_str: str, alpn: bytes):
        addr = iroh.EndpointTicket.from_string(ticket_str).endpoint_addr()
        return await self.endpoint.connect(addr, alpn)

    # -------------------------------------------------------------- gossip --
    async def broadcast(self, payload: dict) -> None:
        return None

    async def next_gossip(self) -> dict | None:
        await asyncio.sleep(3600)
        return None


class LegacyBackend(Backend):
    """Stock iroh 1.x: hand-rolled accept loop, no gossip."""

    supports_gossip = False

    async def start(self) -> None:
        opts = self._endpoint_options([SIGNAL_ALPN, LOBBY_ALPN])
        self.endpoint = await iroh.Endpoint.bind(opts)
        self._publish_identity()
        self._spawn(self._accept_loop(), "accept-loop")
        self._spawn(self._online_watch(), "online-watch")

    async def _online_watch(self) -> None:
        # Resolves once a home relay is usable; our ticket is far more useful
        # to other peers once it carries that relay URL.
        with contextlib.suppress(Exception):
            await self.endpoint.online()
        self.refresh_ticket()

    async def _accept_loop(self) -> None:
        while not self._closed:
            try:
                incoming = await self.endpoint.accept_next()
            except Exception as exc:
                if self._closed:
                    return
                log.warning("accept_next failed: %s", exc)
                await asyncio.sleep(0.5)
                continue
            if incoming is None:
                return
            # Complete the handshake off the accept loop: one stalled peer must
            # never block everybody else's connections.
            self._spawn(self._finish_accept(incoming), "accept")

    async def _finish_accept(self, incoming) -> None:
        try:
            accepting = await asyncio.wait_for(incoming.accept(), 20)
            conn = await asyncio.wait_for(accepting.connect(), 20)
        except Exception as exc:
            log.debug("inbound handshake failed: %s", exc)
            return
        alpn = bytes(conn.alpn() or b"")
        queue = self._queues.get(alpn)
        if queue is None:
            log.debug("refusing unknown alpn %r", alpn)
            close_connection(conn, 1, b"unsupported alpn")
            return
        await queue.put(conn)


class GossipBackend(Backend):
    """Gossip-enabled iroh-ffi builds: router plus a global lobby topic."""

    supports_gossip = True

    def __init__(self, config: Config):
        super().__init__(config)
        self.gossip = None
        self.router = None
        self.topic = None

    async def start(self) -> None:
        opts = self._endpoint_options([GOSSIP_APP_ALPN, SIGNAL_ALPN, LOBBY_ALPN])
        self.endpoint = await iroh.Endpoint.bind(opts)
        self._publish_identity()

        bootstrap = []
        for ticket_str in self.config.bootstrap:
            try:
                bootstrap.append(iroh.EndpointTicket.from_string(ticket_str).endpoint_addr())
            except Exception as exc:
                log.warning("skipping invalid bootstrap ticket: %s", exc)

        self.gossip = await iroh.GossipNode.spawn(self.endpoint)
        self.topic = await self.gossip.subscribe(TOPIC_BYTES, bootstrap)

        builder = iroh.AppRouterBuilder(self.endpoint)
        await builder.accept_gossip(self.gossip)
        receivers = {
            SIGNAL_ALPN: await builder.accept_custom_alpn(SIGNAL_ALPN),
            LOBBY_ALPN: await builder.accept_custom_alpn(LOBBY_ALPN),
        }
        self.router = await builder.spawn()

        for alpn, receiver in receivers.items():
            self._spawn(self._pump(alpn, receiver), "pump-" + alpn.decode())
        self.refresh_ticket()

    async def _pump(self, alpn: bytes, receiver) -> None:
        while not self._closed:
            try:
                conn = await receiver.next_connection()
            except Exception as exc:
                if self._closed:
                    return
                log.warning("receiver %r failed: %s", alpn, exc)
                await asyncio.sleep(0.5)
                continue
            if conn is None:
                return
            await self._queues[alpn].put(conn)

    async def broadcast(self, payload: dict) -> None:
        if self.topic is None:
            return
        data = json.dumps(payload, separators=(",", ":")).encode("utf-8")
        with contextlib.suppress(Exception):
            await self.topic.broadcast(data)

    async def next_gossip(self) -> dict | None:
        if self.topic is None:
            await asyncio.sleep(3600)
            return None
        raw = await self.topic.next_message()
        if raw is None:
            return None
        try:
            msg = json.loads(bytes(raw).decode("utf-8"))
        except Exception:
            return {}
        return msg if isinstance(msg, dict) else {}

    async def shutdown(self) -> None:
        await super().shutdown()
        if self.router is not None:
            with contextlib.suppress(Exception):
                await self.router.shutdown()


def build_backend(config: Config) -> Backend:
    return GossipBackend(config) if HAS_GOSSIP else LegacyBackend(config)
