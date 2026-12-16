"""Decentralized peer discovery.

Every Domegle node is simultaneously a client and a rendezvous point:

* it answers ``LOBBY_ALPN`` connections, merging the caller's announcement into
  its roster and replying with a random sample of the peers it knows;
* it periodically dials a few peers (seeds at first, then peers it has learned)
  and does the same in reverse.

The result is an epidemic roster: one hard-coded seed ticket is enough to join,
and the swarm keeps working when that seed goes away. When the installed iroh
build has gossip, presence is *also* broadcast on the global topic and both
sources feed the same directory.
"""

from __future__ import annotations

import asyncio
import contextlib
import logging
import random
import time

import iroh

from ..config import Config, LOBBY_ALPN, PROTOCOL_VERSION
from ..protocol import FrameReader, FrameWriter, ProtocolError, close_connection, open_frames
from .backend import Backend

log = logging.getLogger(__name__)

ROSTER_SAMPLE = 32
LOBBY_TIMEOUT = 15.0


class Peer:
    __slots__ = ("node_id", "ticket", "last_seen", "nickname")

    def __init__(self, node_id: str, ticket: str, nickname: str = ""):
        self.node_id = node_id
        self.ticket = ticket
        self.nickname = nickname
        self.last_seen = time.monotonic()

    def as_dict(self) -> dict:
        return {"node_id": self.node_id, "ticket": self.ticket}


def ticket_owner(ticket: str) -> str | None:
    """Node id a ticket actually belongs to, or None if it does not parse."""
    try:
        return str(iroh.EndpointTicket.from_string(ticket).endpoint_addr().id())
    except Exception:
        return None


class PeerDirectory:
    """Roster of live peers, keyed by node id."""

    def __init__(self, ttl: float, self_id: str = ""):
        self.ttl = ttl
        self.self_id = self_id
        self._peers: dict[str, Peer] = {}

    def __len__(self) -> int:
        self.prune()
        return len(self._peers)

    def merge(self, node_id: str, ticket: str) -> bool:
        """Record a peer. Returns True if this is somebody new."""
        if not node_id or not ticket or node_id == self.self_id:
            return False
        # A ticket that does not belong to the claimed node id is either a bug
        # or an attempt to poison the roster; drop it either way.
        owner = ticket_owner(ticket)
        if owner is None or owner != node_id:
            log.debug("rejecting roster entry for %s (ticket mismatch)", node_id[:8])
            return False
        existing = self._peers.get(node_id)
        if existing is None:
            self._peers[node_id] = Peer(node_id, ticket)
            return True
        existing.ticket = ticket
        existing.last_seen = time.monotonic()
        return False

    def merge_many(self, entries) -> int:
        added = 0
        for entry in entries or ():
            if not isinstance(entry, dict):
                continue
            if self.merge(str(entry.get("node_id", "")), str(entry.get("ticket", ""))):
                added += 1
        return added

    def prune(self) -> None:
        cutoff = time.monotonic() - self.ttl
        stale = [pid for pid, peer in self._peers.items() if peer.last_seen < cutoff]
        for pid in stale:
            self._peers.pop(pid, None)

    def get(self, node_id: str) -> Peer | None:
        return self._peers.get(node_id)

    def all(self) -> list[Peer]:
        self.prune()
        return list(self._peers.values())

    def sample(self, count: int, exclude: set[str] | None = None) -> list[Peer]:
        peers = [p for p in self.all() if not exclude or p.node_id not in exclude]
        if len(peers) <= count:
            random.shuffle(peers)
            return peers
        return random.sample(peers, count)


class DiscoveryService:
    """Keeps :class:`PeerDirectory` populated from lobby exchange and gossip."""

    def __init__(self, backend: Backend, config: Config, on_change=None):
        self.backend = backend
        self.config = config
        self.directory = PeerDirectory(config.peer_ttl, backend.node_id)
        self.on_change = on_change or (lambda: None)
        self._tasks: list[asyncio.Task] = []
        self._closed = False

    def start(self) -> None:
        self.directory.self_id = self.backend.node_id
        self._tasks.append(asyncio.create_task(self._serve_lobby(), name="lobby-serve"))
        self._tasks.append(asyncio.create_task(self._announce_loop(), name="lobby-announce"))
        if self.backend.supports_gossip:
            self._tasks.append(asyncio.create_task(self._gossip_listen(), name="gossip-listen"))
            self._tasks.append(asyncio.create_task(self._gossip_announce(), name="gossip-announce"))

    async def stop(self) -> None:
        self._closed = True
        for task in self._tasks:
            task.cancel()
        for task in self._tasks:
            with contextlib.suppress(asyncio.CancelledError, Exception):
                await task
        self._tasks.clear()

    # ------------------------------------------------------------- serving --
    async def _serve_lobby(self) -> None:
        queue = self.backend.connections(LOBBY_ALPN)
        while not self._closed:
            conn = await queue.get()
            asyncio.create_task(self._handle_lobby(conn))

    async def _handle_lobby(self, conn) -> None:
        writer = None
        try:
            bi = await asyncio.wait_for(conn.accept_bi(), LOBBY_TIMEOUT)
            writer, reader = open_frames(bi)
            msg = await asyncio.wait_for(reader.read(), LOBBY_TIMEOUT)
            if not msg or msg.get("t") != "announce":
                return
            changed = self.directory.merge(str(msg.get("node_id", "")), str(msg.get("ticket", "")))
            changed |= bool(self.directory.merge_many(msg.get("peers")))
            await writer.write(self._roster_message(exclude={str(msg.get("node_id", ""))}))
            await writer.finish()
            if changed:
                self.on_change()
        except (asyncio.TimeoutError, ProtocolError) as exc:
            log.debug("lobby session dropped: %s", exc)
        except Exception as exc:
            log.debug("lobby session failed: %s", exc)
        finally:
            if writer is not None:
                await writer.finish()
            close_connection(conn)

    def _roster_message(self, exclude: set[str] | None = None) -> dict:
        peers = [p.as_dict() for p in self.directory.sample(ROSTER_SAMPLE, exclude)]
        return {
            "t": "roster",
            "v": PROTOCOL_VERSION,
            "node_id": self.backend.node_id,
            "ticket": self.backend.ticket,
            "peers": peers,
        }

    # ----------------------------------------------------------- announcing --
    async def _announce_loop(self) -> None:
        # A short random delay keeps a swarm of nodes started together from
        # hammering the same seed in lockstep.
        await asyncio.sleep(random.uniform(0.2, 1.5))
        while not self._closed:
            try:
                await self._announce_round()
            except Exception as exc:
                log.debug("announce round failed: %s", exc)
            await asyncio.sleep(self.config.announce_interval * random.uniform(0.8, 1.2))

    def _announce_targets(self) -> list[str]:
        """Tickets to contact this round: known peers first, seeds as backup."""
        known = [p.ticket for p in self.directory.sample(self.config.fanout)]
        seeds = [t for t in self.config.bootstrap if ticket_owner(t) != self.backend.node_id]
        random.shuffle(seeds)
        if not known:
            return seeds[: max(self.config.fanout, 1)]
        # Always keep one seed in the mix so a partitioned node can rejoin.
        return known + seeds[:1]

    async def _announce_round(self) -> None:
        self.backend.refresh_ticket()
        targets = self._announce_targets()
        if not targets:
            return
        await asyncio.gather(*(self._announce_to(t) for t in targets), return_exceptions=True)

    async def _announce_to(self, ticket_str: str) -> None:
        conn = None
        writer: FrameWriter | None = None
        reader: FrameReader | None = None
        try:
            conn = await asyncio.wait_for(
                self.backend.connect(ticket_str, LOBBY_ALPN), LOBBY_TIMEOUT
            )
            bi = await asyncio.wait_for(conn.open_bi(), LOBBY_TIMEOUT)
            writer, reader = open_frames(bi)
            await writer.write(
                {
                    "t": "announce",
                    "v": PROTOCOL_VERSION,
                    "node_id": self.backend.node_id,
                    "ticket": self.backend.ticket,
                    "peers": [p.as_dict() for p in self.directory.sample(ROSTER_SAMPLE)],
                }
            )
            await writer.finish()
            reply = await asyncio.wait_for(reader.read(), LOBBY_TIMEOUT)
            if not reply or reply.get("t") != "roster":
                return
            changed = self.directory.merge(
                str(reply.get("node_id", "")), str(reply.get("ticket", ""))
            )
            changed |= bool(self.directory.merge_many(reply.get("peers")))
            if changed:
                self.on_change()
        except Exception as exc:
            log.debug("announce to %s... failed: %s", ticket_str[:16], exc)
        finally:
            if writer is not None:
                await writer.finish()
            if conn is not None:
                close_connection(conn)

    # ------------------------------------------------------------- gossip ---
    async def _gossip_listen(self) -> None:
        while not self._closed:
            try:
                msg = await self.backend.next_gossip()
            except Exception as exc:
                log.debug("gossip receive failed: %s", exc)
                await asyncio.sleep(1.0)
                continue
            if msg is None:
                return
            if self.directory.merge(str(msg.get("node_id", "")), str(msg.get("ticket", ""))):
                self.on_change()

    async def _gossip_announce(self) -> None:
        while not self._closed:
            self.backend.refresh_ticket()
            await self.backend.broadcast(
                {
                    "t": "presence",
                    "v": PROTOCOL_VERSION,
                    "node_id": self.backend.node_id,
                    "ticket": self.backend.ticket,
                }
            )
            await asyncio.sleep(5.0)
