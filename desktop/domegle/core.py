"""Matchmaking and per-chat session handling.

The whole node lives on one asyncio loop:

* :class:`DomegleCore` owns the iroh endpoint, the peer directory and the
  search loop that pairs us with a random stranger;
* :class:`Session` owns exactly one paired conversation - a single iroh
  bi-stream carrying the WebRTC handshake (SDP + ICE), typing indicators and
  fallback text chat.

Everything the UI sees goes through ``emit`` as a JSON-able event dict; every
UI action arrives through :meth:`DomegleCore.handle_command`.
"""

from __future__ import annotations

import asyncio
import contextlib
import logging
import random
import time

from . import protocol
from .config import Config, PROTOCOL_VERSION, SIGNAL_ALPN
from .net import Backend, backend_kind, build_backend
from .net.rendezvous import DiscoveryService

log = logging.getLogger(__name__)

MATCH_HANDSHAKE_TIMEOUT = 20.0
MAX_CHAT_CHARS = 4000

# Refusals that say "not right now" rather than "this peer is unreachable".
SOFT_REFUSALS = {"in-chat", "not-searching", "dialing", "raced"}


def _trim(table: dict[str, float], limit: int = 512) -> dict[str, float]:
    if len(table) <= limit:
        return table
    now = time.monotonic()
    return {key: value for key, value in table.items() if value > now}


class Session:
    """One paired conversation over a single iroh bi-stream."""

    def __init__(self, core: "DomegleCore", conn, writer, reader,
                 peer_id: str, peer_nick: str, initiator: bool):
        self.core = core
        self.conn = conn
        self.writer = writer
        self.reader = reader
        self.peer_id = peer_id
        self.peer_nick = peer_nick or "stranger"
        self.initiator = initiator
        self.started_at = time.monotonic()
        self.closed = False
        self._task: asyncio.Task | None = None

    def start(self) -> None:
        self._task = asyncio.create_task(self._run(), name=f"session-{self.peer_id[:8]}")

    async def send(self, msg: dict) -> None:
        if self.closed:
            return
        try:
            await self.writer.write(msg)
        except Exception as exc:
            log.debug("session send failed: %s", exc)
            await self.close("send-failed")

    async def _run(self) -> None:
        try:
            while not self.closed:
                msg = await self.reader.read()
                if msg is None:
                    await self.close("peer-disconnected")
                    return
                await self._dispatch(msg)
        except asyncio.CancelledError:
            raise
        except Exception as exc:
            log.debug("session %s ended: %s", self.peer_id[:8], exc)
            await self.close("stream-error")

    async def _dispatch(self, msg: dict) -> None:
        kind = msg.get("t")
        if kind == "sdp":
            description = msg.get("sdp")
            if isinstance(description, dict):
                self.core.emit({"e": "signal", "data": {"kind": "sdp", "sdp": description}})
        elif kind == "ice":
            candidate = msg.get("candidate")
            if isinstance(candidate, dict):
                self.core.emit({"e": "signal", "data": {"kind": "ice", "candidate": candidate}})
        elif kind == "chat":
            text = str(msg.get("text", ""))[:MAX_CHAT_CHARS]
            if text:
                self.core.emit({"e": "chat", "text": text, "via": "iroh"})
        elif kind == "typing":
            self.core.emit({"e": "typing", "on": bool(msg.get("on"))})
        elif kind == "bye":
            await self.close(str(msg.get("reason", "peer-left")), notify_peer=False)
        else:
            log.debug("ignoring unknown frame %r", kind)

    async def close(self, reason: str, notify_peer: bool = True) -> None:
        if self.closed:
            return
        self.closed = True
        if notify_peer:
            with contextlib.suppress(Exception):
                await asyncio.wait_for(self.writer.write(protocol.bye(reason)), 3)
        with contextlib.suppress(Exception):
            await self.writer.finish()
        with contextlib.suppress(Exception):
            protocol.close_connection(self.conn)
        await self.core._on_session_closed(self, reason)

    async def cancel(self) -> None:
        if self._task is not None and self._task is not asyncio.current_task():
            self._task.cancel()
            with contextlib.suppress(asyncio.CancelledError, Exception):
                await self._task


class DomegleCore:
    def __init__(self, config: Config, emit):
        self.config = config
        self._emit = emit
        self.backend: Backend = build_backend(config)
        self.discovery: DiscoveryService | None = None

        self.session: Session | None = None
        self.want_chat = False               # user pressed Start and has not stopped
        self._pending_dial: str | None = None
        self._pair_lock = asyncio.Lock()
        # Two different kinds of "skip this peer": one stops us from re-dialing
        # somebody who just turned us down, the other stops us from landing in
        # the same conversation twice in a row. Only the second one is a reason
        # to refuse an incoming request.
        self._dial_cooldown: dict[str, float] = {}
        self._recent_partners: dict[str, float] = {}
        self._tasks: list[asyncio.Task] = []
        self._running = False

    # --------------------------------------------------------------- state --
    @property
    def node_id(self) -> str:
        return self.backend.node_id

    @property
    def ticket(self) -> str:
        return self.backend.ticket

    def peer_count(self) -> int:
        return len(self.discovery.directory) if self.discovery else 0

    def status(self) -> str:
        if self.session is not None:
            return "matched"
        return "searching" if self.want_chat else "idle"

    def snapshot(self) -> dict:
        peer = self.session.peer_id if self.session else None
        return {
            "e": "state",
            "node_id": self.node_id,
            "short_id": self.node_id[:8],
            "ticket": self.ticket,
            "nickname": self.config.nickname,
            "backend": backend_kind(),
            "peers": self.peer_count(),
            "status": self.status(),
            "peer_id": peer,
            "peer_nick": self.session.peer_nick if self.session else None,
            "initiator": self.session.initiator if self.session else None,
            "ice_servers": self.config.ice_servers,
            "bootstrap": self.config.bootstrap,
            "last_seen_desktop_windows_release": self.config.last_seen_desktop_windows_release,
            "version": PROTOCOL_VERSION,
        }

    def emit(self, event: dict) -> None:
        self._emit(event)

    def log_ui(self, text: str, level: str = "info") -> None:
        log.info(text) if level == "info" else log.warning(text)
        self.emit({"e": "log", "level": level, "text": text})

    # ----------------------------------------------------------- lifecycle --
    async def start(self) -> None:
        self._running = True
        await self.backend.start()
        self.discovery = DiscoveryService(self.backend, self.config, on_change=self._peers_changed)
        self.discovery.start()
        self._tasks.append(asyncio.create_task(self._accept_signals(), name="signal-accept"))
        self._tasks.append(asyncio.create_task(self._search_loop(), name="search"))
        self._tasks.append(asyncio.create_task(self._heartbeat(), name="heartbeat"))
        self.log_ui(
            f"node {self.node_id[:8]} online ({backend_kind()} discovery, "
            f"{len(self.config.bootstrap)} seed(s))"
        )
        self.emit(self.snapshot())

    async def shutdown(self) -> None:
        self._running = False
        self.want_chat = False
        if self.session is not None:
            await self.session.close("shutdown")
        for task in self._tasks:
            task.cancel()
        for task in self._tasks:
            with contextlib.suppress(asyncio.CancelledError, Exception):
                await task
        self._tasks.clear()
        if self.discovery is not None:
            await self.discovery.stop()
        await self.backend.shutdown()

    def _peers_changed(self) -> None:
        self.emit({"e": "peers", "count": self.peer_count()})

    async def _heartbeat(self) -> None:
        """Periodic state refresh - ticket and peer count both drift."""
        while self._running:
            await asyncio.sleep(5.0)
            self.emit(self.snapshot())

    #  inbound  
    async def _accept_signals(self) -> None:
        queue = self.backend.connections(SIGNAL_ALPN)
        while self._running:
            conn = await queue.get()
            asyncio.create_task(self._handle_signal_conn(conn))

    async def _handle_signal_conn(self, conn) -> None:
        peer_id = ""
        writer = None
        try:
            peer_id = str(conn.remote_id())     # authenticated by QUIC, not claimed
            bi = await asyncio.wait_for(conn.accept_bi(), MATCH_HANDSHAKE_TIMEOUT)
            writer, reader = protocol.open_frames(bi)
            msg = await asyncio.wait_for(reader.read(), MATCH_HANDSHAKE_TIMEOUT)
            if not msg or msg.get("t") != "match_req":
                await writer.write(protocol.match_busy("bad-request"))
                await writer.finish()
                protocol.close_connection(conn)
                return

            reason = self._refuse_reason(peer_id)
            async with self._pair_lock:
                reason = reason or self._refuse_reason(peer_id)
                if reason:
                    await writer.write(protocol.match_busy(reason))
                    await writer.finish()
                    with contextlib.suppress(Exception):
                        protocol.close_connection(conn)
                    return
                await writer.write(protocol.match_ok(self.config.nickname))
                self._install_session(
                    Session(self, conn, writer, reader, peer_id,
                            str(msg.get("nick", "")), initiator=False)
                )
        except Exception as exc:
            log.debug("inbound match from %s failed: %s", peer_id[:8], exc)
            if writer is not None:
                with contextlib.suppress(Exception):
                    await writer.finish()
            with contextlib.suppress(Exception):
                protocol.close_connection(conn)

    def _refuse_reason(self, peer_id: str) -> str | None:
        """Why we cannot take this incoming match right now (None = accept)."""
        if self.session is not None:
            return "in-chat"
        if not self.want_chat:
            return "not-searching"
        if self._recent_partners.get(peer_id, 0.0) > time.monotonic():
            return "just-chatted"
        if self._pending_dial is not None:
            # Simultaneous dials: the node with the smaller id keeps the dialer
            # role, so exactly one of the two attempts survives.
            if peer_id > self.node_id:
                return "dialing"
        return None

    #  outbound  
    async def _search_loop(self) -> None:
        while self._running:
            await asyncio.sleep(self.config.search_interval * random.uniform(0.6, 1.4))
            if not self.want_chat or self.session is not None or self._pending_dial:
                continue
            peer = self._pick_candidate()
            if peer is None:
                continue
            await self._try_match(peer.node_id, peer.ticket)

    def _pick_candidate(self):
        if self.discovery is None:
            return None
        now = time.monotonic()
        candidates = [
            p for p in self.discovery.directory.all()
            if p.node_id != self.node_id
            and self._dial_cooldown.get(p.node_id, 0.0) <= now
            and self._recent_partners.get(p.node_id, 0.0) <= now
        ]
        if not candidates:
            return None
        return random.choice(candidates)

    async def _try_match(self, peer_id: str, ticket: str) -> None:
        async with self._pair_lock:
            if not self.want_chat or self.session is not None or self._pending_dial:
                return
            self._pending_dial = peer_id
        conn = None
        writer = None
        try:
            conn = await asyncio.wait_for(
                self.backend.connect(ticket, SIGNAL_ALPN), self.config.match_timeout
            )
            bi = await asyncio.wait_for(conn.open_bi(), self.config.match_timeout)
            writer, reader = protocol.open_frames(bi)
            await writer.write(
                {
                    "t": "match_req",
                    "v": PROTOCOL_VERSION,
                    "node_id": self.node_id,
                    "nick": self.config.nickname,
                }
            )
            reply = await asyncio.wait_for(reader.read(), self.config.match_timeout)
            if not reply or reply.get("t") != "match_ok":
                reason = (reply or {}).get("reason", "no-reply")
                self._cool(peer_id, self._refusal_backoff(reason))
                log.debug("peer %s declined: %s", peer_id[:8], reason)
                await writer.finish()
                protocol.close_connection(conn)
                return

            async with self._pair_lock:
                if self.session is not None or not self.want_chat:
                    # An inbound match landed while we were dialing.
                    await writer.write(protocol.bye("raced"))
                    await writer.finish()
                    protocol.close_connection(conn)
                    return
                self._install_session(
                    Session(self, conn, writer, reader, peer_id,
                            str(reply.get("nick", "")), initiator=True)
                )
        except asyncio.TimeoutError:
            self._cool(peer_id, self._refusal_backoff("timeout"))
            log.debug("dial to %s timed out", peer_id[:8])
            await self._discard(conn, writer)
        except Exception as exc:
            self._cool(peer_id, self._refusal_backoff("error"))
            log.debug("dial to %s failed: %s", peer_id[:8], exc)
            await self._discard(conn, writer)
        finally:
            self._pending_dial = None

    async def _discard(self, conn, writer) -> None:
        if writer is not None:
            with contextlib.suppress(Exception):
                await writer.finish()
        if conn is not None:
            with contextlib.suppress(Exception):
                protocol.close_connection(conn)

    def _refusal_backoff(self, reason: str) -> float:
        """How long to skip a peer that just turned us down.

        A refusal that only reflects a moment in time - they were mid-dial, not
        yet searching, or holding their own cooldown on us - deserves a short,
        *randomised* pause. Without the randomness two nodes retry in lockstep
        and refuse each other forever; without the shortness a single mistimed
        attempt costs both of them the full dial cooldown.
        """
        if reason in SOFT_REFUSALS:
            return random.uniform(2.0, 6.0)
        return self.config.dial_retry_cooldown * random.uniform(0.7, 1.3)

    def _cool(self, peer_id: str, seconds: float) -> None:
        """Do not dial this peer again for a while."""
        self._dial_cooldown[peer_id] = time.monotonic() + seconds
        self._dial_cooldown = _trim(self._dial_cooldown)

    def _remember_partner(self, peer_id: str) -> None:
        """Do not pair with this peer again for a while, either way round."""
        self._recent_partners[peer_id] = time.monotonic() + self.config.rematch_cooldown
        self._recent_partners = _trim(self._recent_partners)

    #  sessions 
    def _install_session(self, session: Session) -> None:
        self.session = session
        self._remember_partner(session.peer_id)
        session.start()
        self.log_ui(
            f"paired with {session.peer_id[:8]} "
            f"({'offering' if session.initiator else 'answering'})"
        )
        self.emit(
            {
                "e": "matched",
                "peer_id": session.peer_id,
                "peer_nick": session.peer_nick,
                "initiator": session.initiator,
            }
        )
        self.emit(self.snapshot())

    async def _on_session_closed(self, session: Session, reason: str) -> None:
        if self.session is not session:
            return
        self.session = None
        # Push the window out from the *end* of the chat, not the start.
        self._remember_partner(session.peer_id)
        self.emit({"e": "ended", "reason": reason, "peer_id": session.peer_id})
        self.emit(self.snapshot())
        self.log_ui(f"chat with {session.peer_id[:8]} ended ({reason})")

    async def _end_session(self, reason: str) -> None:
        session = self.session
        if session is None:
            return
        await session.close(reason)
        await session.cancel()

    # commands 
    async def handle_command(self, msg: dict) -> None:
        command = msg.get("c")
        if command == "hello":
            self.emit(self.snapshot())
        elif command == "start":
            self.want_chat = True
            self.emit(self.snapshot())
            self.log_ui("looking for a stranger...")
        elif command == "next":
            self.want_chat = True
            await self._end_session("next")
            self.emit(self.snapshot())
        elif command == "stop":
            self.want_chat = False
            await self._end_session("stopped")
            self.emit(self.snapshot())
        elif command == "signal":
            await self._forward_signal(msg.get("data") or {})
        elif command == "chat":
            text = str(msg.get("text", ""))[:MAX_CHAT_CHARS]
            if text and self.session is not None:
                await self.session.send(protocol.chat(text))
        elif command == "typing":
            if self.session is not None:
                await self.session.send(protocol.typing(bool(msg.get("on"))))
        elif command == "set_nick":
            nickname = str(msg.get("nick", "")).strip()[:32] or "stranger"
            self.config.nickname = nickname
            self.config.save()
            self.emit(self.snapshot())
        elif command == "add_bootstrap":
            ticket = str(msg.get("ticket", "")).strip()
            from .net.rendezvous import ticket_owner

            owner = ticket_owner(ticket)
            if owner is None:
                self.log_ui("that ticket does not parse", "warn")
            elif owner == self.node_id:
                self.log_ui("that ticket is your own node", "warn")
            else:
                self.config.add_bootstrap(ticket)
                if self.discovery is not None:
                    self.discovery.directory.merge(owner, ticket)
                self.log_ui(f"added seed {owner[:8]}")
                self.emit(self.snapshot())
                self._peers_changed()
        elif command == "release_seen":
            tag = str(msg.get("tag", "")).strip()[:128]
            if tag.startswith("desktop-windows-") and tag != self.config.last_seen_desktop_windows_release:
                self.config.last_seen_desktop_windows_release = tag
                self.config.save()
                self.emit(self.snapshot())
        else:
            log.debug("unknown ui command %r", command)

    async def _forward_signal(self, data: dict) -> None:
        session = self.session
        if session is None:
            return
        kind = data.get("kind")
        if kind == "sdp" and isinstance(data.get("sdp"), dict):
            await session.send(protocol.sdp(data["sdp"]))
        elif kind == "ice" and isinstance(data.get("candidate"), dict):
            await session.send(protocol.ice(data["candidate"]))
