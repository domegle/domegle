#!/usr/bin/env python3
"""Standalone Domegle bootstrap node.

One file, one dependency (the ``iroh`` Python binding). Run it on an always-on
machine and hand its ticket to users as a seed; every Domegle client - desktop,
Android and browser - can join the swarm through it.

What it does, all the time, in the background:

* **rendezvous** - answers ``/domegle/lobby/1``. A client announces itself and
  gets back a random sample of the peers this node knows. It also announces to
  a few known peers every round, so its roster stays fresh and separate seeds
  federate with each other.
* **ticket** - writes its current endpoint ticket to ``<state dir>/ticket.txt``
  on start and rewrites it whenever it changes, so there is always one file to
  ``cat`` and share.

It is *unlisted*: it never puts its own id into a roster, so no
client ever picks it as a chat partner. It only introduces people. Anyone who
dials it for a chat anyway gets a polite hard refusal.

    python3 domegle_bootstrap.py                    # run in the foreground
    python3 domegle_bootstrap.py --show-ticket      # print the current ticket

Wire protocol: newline-delimited JSON over iroh bi-streams, identical to
``domegle/net/rendezvous.py`` in the desktop app. Keep the constants below in
step with ``domegle/config.py``.
"""

from __future__ import annotations

import argparse
import asyncio
import contextlib
import json
import logging
import os
import random
import secrets
import signal
import sys
import time
from datetime import datetime, timezone
from pathlib import Path

__version__ = "1.0.0"

log = logging.getLogger("domegle-bootstrap")

# --- wire identifiers (must match domegle/config.py) --------------------------

SIGNAL_ALPN = b"/domegle/signal/1"
LOBBY_ALPN = b"/domegle/lobby/1"
PROTOCOL_VERSION = 1

DEFAULT_SEEDS = ["endpointabl7ipoeu3rvolszmxlo4rcylex6u2wdom3xhn2ery7uahznsoa2ubaaenuhi5dqom5c6l3fovrtcljrfzzgk3dbpexg4mbonfzg62bonruw42zof4aqacqkbilp3vycaeadgrgn4h65oaqbaeqacqoqbaabnyiaaaaaaaaaaop7p3yc"]

# --- tuning -------------------------------------------------------------------

ANNOUNCE_INTERVAL = 8.0     # seconds between outbound lobby rounds
FANOUT = 3                  # known peers contacted per round
PEER_TTL = 150.0            # forget peers unheard-of for this long
ROSTER_SAMPLE = 32          # peers handed out per roster reply
LOBBY_TIMEOUT = 15.0
MAX_FRAME = 1 << 20

TICKET_CHECK_INTERVAL = 10.0
STATUS_INTERVAL = 30.0
HEARTBEAT_INTERVAL = 60.0

REFUSAL = "bootstrap-node"  # not a soft refusal, so clients back off ~20 s


# --- framing ------------------------------------------------------------------

class ProtocolError(Exception):
    pass


class FrameReader:
    def __init__(self, recv):
        self._recv = recv
        self._buf = bytearray()
        self._eof = False

    async def read(self) -> dict | None:
        while True:
            nl = self._buf.find(b"\n")
            if nl >= 0:
                line = bytes(self._buf[:nl]).strip()
                del self._buf[: nl + 1]
                if not line:
                    continue
                try:
                    msg = json.loads(line.decode("utf-8"))
                except (UnicodeDecodeError, json.JSONDecodeError) as exc:
                    raise ProtocolError(f"malformed frame: {exc}") from exc
                if not isinstance(msg, dict):
                    raise ProtocolError("frame is not an object")
                return msg
            if self._eof:
                if self._buf:
                    raise ProtocolError("truncated frame")
                return None
            try:
                chunk = await self._recv.read(64 * 1024)
            except Exception:
                chunk = None        # a closed connection surfaces as an ffi error
            if not chunk:
                self._eof = True
                continue
            if len(self._buf) + len(chunk) > MAX_FRAME:
                raise ProtocolError("frame too large")
            self._buf += chunk


class FrameWriter:
    def __init__(self, send):
        self._send = send
        self.closed = False

    async def write(self, msg: dict) -> None:
        if not self.closed:
            payload = json.dumps(msg, separators=(",", ":")).encode("utf-8") + b"\n"
            await self._send.write_all(payload)

    async def finish(self) -> None:
        if not self.closed:
            self.closed = True
            with contextlib.suppress(Exception):
                await self._send.finish()


def open_frames(bi) -> tuple[FrameWriter, FrameReader]:
    return FrameWriter(bi.send()), FrameReader(bi.recv())


def close_connection(conn, code: int = 0, reason: bytes = b"bye") -> None:
    """``close(code, reason)`` on iroh 1.x, ``close()`` on some builds."""
    if conn is None:
        return
    try:
        conn.close(code, reason)
    except TypeError:
        with contextlib.suppress(Exception):
            conn.close()
    except Exception:
        pass


# --- peer directory -----------------------------------------------------------

def load_iroh():
    try:
        import iroh
    except ImportError:
        sys.exit(
            "The iroh Python binding is not installed.\n"
            "  pip install iroh\n"
            "See README.md next to this script."
        )
    return iroh


iroh = None     # bound in main(), so --help works without it


def ticket_owner(ticket: str) -> str | None:
    try:
        return str(iroh.EndpointTicket.from_string(ticket).endpoint_addr().id())
    except Exception:
        return None


class Peer:
    __slots__ = ("node_id", "ticket", "last_seen")

    def __init__(self, node_id: str, ticket: str):
        self.node_id = node_id
        self.ticket = ticket
        self.last_seen = time.monotonic()


class PeerDirectory:
    def __init__(self, self_id: str):
        self.self_id = self_id
        self._peers: dict[str, Peer] = {}

    def merge(self, node_id: str, ticket: str) -> bool:
        """Record a peer. True if it is new. Rejects tickets not owned by the id."""
        if not node_id or not ticket or node_id == self.self_id:
            return False
        if ticket_owner(ticket) != node_id:
            log.debug("rejected roster entry for %s: ticket mismatch", node_id[:8])
            return False
        now = time.monotonic()
        peer = self._peers.get(node_id)
        is_new = peer is None
        if is_new:
            peer = self._peers[node_id] = Peer(node_id, ticket)
        peer.ticket = ticket
        peer.last_seen = now
        return is_new

    def merge_many(self, entries) -> int:
        added = 0
        for entry in entries or ():
            if isinstance(entry, dict):
                added += self.merge(str(entry.get("node_id", "")), str(entry.get("ticket", "")))
        return added

    def prune(self) -> None:
        cutoff = time.monotonic() - PEER_TTL
        for node_id in [p.node_id for p in self._peers.values() if p.last_seen < cutoff]:
            del self._peers[node_id]

    def all(self) -> list[Peer]:
        self.prune()
        return list(self._peers.values())

    def sample(self, count: int, exclude: str = "") -> list[Peer]:
        peers = [p for p in self.all() if p.node_id != exclude]
        return random.sample(peers, count) if len(peers) > count else peers

    def __len__(self) -> int:
        self.prune()
        return len(self._peers)


def roster_entries(peers: list[Peer]) -> list[dict]:
    return [{"node_id": p.node_id, "ticket": p.ticket} for p in peers]


# --- state on disk ------------------------------------------------------------

def default_state_dir() -> Path:
    # systemd sets STATE_DIRECTORY when the unit declares StateDirectory=.
    for var in ("DOMEGLE_BOOTSTRAP_HOME", "STATE_DIRECTORY"):
        value = os.environ.get(var)
        if value:
            return Path(value.split(":")[0])
    return Path.home() / ".domegle-bootstrap"


def utc_now() -> str:
    return datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")


def write_atomic(path: Path, text: str, mode: int = 0o644) -> None:
    tmp = path.with_name(f".{path.name}.tmp")
    tmp.write_text(text, encoding="utf-8")
    with contextlib.suppress(OSError):
        os.chmod(tmp, mode)
    tmp.replace(path)


class StateFiles:
    """Everything this node keeps on disk, in one directory.

    secret.key          the node's identity, so its id survives restarts (0600)
    ticket.txt          the current ticket, one line - the file to share
    node_id.txt         the stable endpoint id
    status.json         counters and the ticket, refreshed every 30 s
    ticket-history.log  every ticket this node has published, timestamped
    """

    def __init__(self, directory: Path):
        self.dir = directory
        self.dir.mkdir(parents=True, exist_ok=True)

    def secret_key(self) -> bytes:
        path = self.dir / "secret.key"
        if path.exists():
            data = bytes.fromhex(path.read_text(encoding="utf-8").strip())
            if len(data) == 32:
                return data
            raise SystemExit(f"{path} is corrupt; delete it to generate a new identity")
        data = secrets.token_bytes(32)
        write_atomic(path, data.hex() + "\n", mode=0o600)
        return data

    def publish_ticket(self, node_id: str, ticket: str) -> None:
        write_atomic(self.dir / "ticket.txt", ticket + "\n")
        write_atomic(self.dir / "node_id.txt", node_id + "\n")
        with open(self.dir / "ticket-history.log", "a", encoding="utf-8") as fh:
            fh.write(f"{utc_now()} {ticket}\n")

    def write_status(self, status: dict) -> None:
        write_atomic(self.dir / "status.json", json.dumps(status, indent=2) + "\n")

    def read_ticket(self) -> str | None:
        path = self.dir / "ticket.txt"
        return path.read_text(encoding="utf-8").strip() if path.exists() else None


# --- the node -----------------------------------------------------------------

class BootstrapNode:
    def __init__(self, state: StateFiles, seeds: list[str], bind: str | None = None):
        self.state = state
        self.seeds = seeds
        self.bind = bind

        self.endpoint = None

        self.node_id = ""
        self.ticket = ""
        self.ticket_changed_at = ""
        self.started_at = utc_now()
        self.directory: PeerDirectory | None = None

        self.queues = {SIGNAL_ALPN: asyncio.Queue(), LOBBY_ALPN: asyncio.Queue()}
        self.stats = dict.fromkeys(
            ("lobby_in", "announce_ok", "announce_fail", "chat_refused"), 0
        )
        self.tasks: list[asyncio.Task] = []
        self.stopping = asyncio.Event()
        self.exit_code = 0

    # -- lifecycle --

    async def start(self) -> None:
        options = iroh.EndpointOptions(
            alpns=[SIGNAL_ALPN, LOBBY_ALPN],
            secret_key=self.state.secret_key(),
            bind_addr=self.bind,
        )
        self.endpoint = await iroh.Endpoint.bind(options)
        self.node_id = str(self.endpoint.addr().id())
        self.directory = PeerDirectory(self.node_id)
        self.seeds = [t for t in self.seeds if ticket_owner(t) not in (None, self.node_id)]

        self._spawn(self._accept_loop(), "accept")

        for coro, name in (
            (self._serve_lobby(), "lobby"),
            (self._serve_signal(), "signal"),
            (self._announce_loop(), "announce"),
            (self._ticket_loop(), "ticket"),
            (self._status_loop(), "status"),
            (self._heartbeat_loop(), "heartbeat"),
        ):
            self._spawn(coro, name)
        closed = getattr(self.endpoint, "closed", None)
        if closed is not None:
            self._spawn(self._watch_closed(closed), "watch")

        log.info("node %s up (rendezvous, %d seed%s)", self.node_id,
                 len(self.seeds), "" if len(self.seeds) == 1 else "s")
        log.info("waiting for a relay before publishing the ticket...")

    async def run(self) -> int:
        await self.start()
        await self.stopping.wait()
        await self.shutdown()
        return self.exit_code

    def stop(self, code: int = 0) -> None:
        if not self.stopping.is_set():
            self.exit_code = code
            self.stopping.set()

    async def shutdown(self) -> None:
        log.info("shutting down")
        for task in self.tasks:
            task.cancel()
        for task in self.tasks:
            with contextlib.suppress(asyncio.CancelledError, Exception):
                await task
        if self.endpoint is not None:
            with contextlib.suppress(Exception):
                await asyncio.wait_for(self.endpoint.close(), 5)
        self.write_status(running=False)

    def _spawn(self, coro, name: str) -> None:
        self.tasks.append(asyncio.create_task(self._guard(coro, name), name=name))

    async def _guard(self, coro, name: str) -> None:
        """A background loop that dies takes the process with it.

        Better a clean exit that systemd restarts than a node that looks alive
        but has silently stopped answering.
        """
        try:
            await coro
        except asyncio.CancelledError:
            raise
        except Exception:
            log.exception("task %s crashed", name)
            self.stop(1)

    async def _watch_closed(self, closed) -> None:
        reason = await closed()
        if not self.stopping.is_set():
            log.error("endpoint closed unexpectedly: %s", reason)
            self.stop(1)

    # -- inbound connections --

    async def _accept_loop(self) -> None:
        """Accept connections by hand and route them by ALPN."""
        while not self.stopping.is_set():
            try:
                incoming = await self.endpoint.accept_next()
            except Exception as exc:
                log.warning("accept failed: %s", exc)
                await asyncio.sleep(0.5)
                continue
            if incoming is None:
                if not self.stopping.is_set():
                    log.error("endpoint stopped accepting connections")
                    self.stop(1)
                return
            asyncio.create_task(self._finish_accept(incoming))

    async def _finish_accept(self, incoming) -> None:
        try:
            accepting = await asyncio.wait_for(incoming.accept(), 20)
            conn = await asyncio.wait_for(accepting.connect(), 20)
        except Exception as exc:
            log.debug("inbound handshake failed: %s", exc)
            return
        queue = self.queues.get(bytes(conn.alpn() or b""))
        if queue is None:
            close_connection(conn, 1, b"unsupported alpn")
        else:
            await queue.put(conn)

    # -- rendezvous --

    async def _serve_lobby(self) -> None:
        queue = self.queues[LOBBY_ALPN]
        while True:
            asyncio.create_task(self._handle_lobby(await queue.get()))

    async def _handle_lobby(self, conn) -> None:
        writer = None
        try:
            bi = await asyncio.wait_for(conn.accept_bi(), LOBBY_TIMEOUT)
            writer, reader = open_frames(bi)
            msg = await asyncio.wait_for(reader.read(), LOBBY_TIMEOUT)
            if not msg or msg.get("t") != "announce":
                return
            caller = str(msg.get("node_id", ""))
            new = self.directory.merge(caller, str(msg.get("ticket", "")))
            new += self.directory.merge_many(msg.get("peers"))
            # No node_id/ticket of our own: every client skips an entry without
            # them, so we hand out peers without becoming a chat candidate.
            await writer.write({
                "t": "roster",
                "v": PROTOCOL_VERSION,
                "peers": roster_entries(self.directory.sample(ROSTER_SAMPLE, exclude=caller)),
            })
            self.stats["lobby_in"] += 1
            if new:
                log.info("learned %d peer(s) from %s (now %d)", new, caller[:8] or "?", len(self.directory))
        except Exception as exc:
            log.debug("lobby session failed: %s", exc)
        finally:
            if writer is not None:
                await writer.finish()
            close_connection(conn)

    async def _announce_loop(self) -> None:
        await asyncio.sleep(random.uniform(0.5, 2.0))
        while True:
            known = [p.ticket for p in self.directory.sample(FANOUT)]
            seeds = random.sample(self.seeds, len(self.seeds))
            # Known peers first; one seed always, so a partitioned node rejoins.
            targets = known + seeds[:1] if known else seeds[:FANOUT]
            if targets:
                await asyncio.gather(*(self._announce_to(t) for t in targets))
            await asyncio.sleep(ANNOUNCE_INTERVAL * random.uniform(0.8, 1.2))

    async def _announce_to(self, ticket: str) -> None:
        conn = writer = None
        try:
            addr = iroh.EndpointTicket.from_string(ticket).endpoint_addr()
            conn = await asyncio.wait_for(self.endpoint.connect(addr, LOBBY_ALPN), LOBBY_TIMEOUT)
            bi = await asyncio.wait_for(conn.open_bi(), LOBBY_TIMEOUT)
            writer, reader = open_frames(bi)
            await writer.write({
                "t": "announce",
                "v": PROTOCOL_VERSION,
                "peers": roster_entries(self.directory.sample(ROSTER_SAMPLE)),
            })
            await writer.finish()
            reply = await asyncio.wait_for(reader.read(), LOBBY_TIMEOUT)
            if reply and reply.get("t") == "roster":
                new = self.directory.merge(str(reply.get("node_id", "")), str(reply.get("ticket", "")))
                new += self.directory.merge_many(reply.get("peers"))
                if new:
                    log.info("learned %d peer(s) by announcing (now %d)", new, len(self.directory))
            self.stats["announce_ok"] += 1
        except Exception as exc:
            self.stats["announce_fail"] += 1
            log.debug("announce to %s... failed: %s", ticket[:20], exc)
        finally:
            if writer is not None:
                await writer.finish()
            close_connection(conn)

    async def _serve_signal(self) -> None:
        """Nobody should dial us for a chat - we are unlisted - but say no fast."""
        queue = self.queues[SIGNAL_ALPN]
        while True:
            asyncio.create_task(self._refuse_chat(await queue.get()))

    async def _refuse_chat(self, conn) -> None:
        writer = None
        try:
            bi = await asyncio.wait_for(conn.accept_bi(), 10)
            writer, reader = open_frames(bi)
            await asyncio.wait_for(reader.read(), 10)
            await writer.write({"t": "match_busy", "reason": REFUSAL})
            self.stats["chat_refused"] += 1
        except Exception as exc:
            log.debug("chat refusal failed: %s", exc)
        finally:
            if writer is not None:
                await writer.finish()
            close_connection(conn)

    # -- ticket + status --

    def refresh_ticket(self) -> bool:
        """Republish the ticket if it changed. It grows as addresses are found."""
        try:
            ticket = str(iroh.EndpointTicket.from_addr(self.endpoint.addr()))
        except Exception as exc:
            log.debug("ticket refresh failed: %s", exc)
            return False
        if ticket == self.ticket:
            return False
        self.ticket = ticket
        self.ticket_changed_at = utc_now()
        self.state.publish_ticket(self.node_id, ticket)
        log.info("ticket: %s", ticket)
        return True

    async def _ticket_loop(self) -> None:
        # Nothing is published until the home relay is up, so ticket.txt only
        # ever holds a ticket that works from behind NAT. With no relay after
        # 30 s (no internet?) publish the direct-address one anyway.
        try:
            await asyncio.wait_for(self.endpoint.online(), 30)
        except Exception:
            log.warning("no relay after 30 s; publishing a direct-address-only ticket")
        self.refresh_ticket()
        log.info("ticket file: %s", self.state.dir / "ticket.txt")
        while True:
            await asyncio.sleep(TICKET_CHECK_INTERVAL)
            self.refresh_ticket()

    def write_status(self, running: bool = True) -> None:
        with contextlib.suppress(Exception):
            self.state.write_status({
                "running": running,
                "version": __version__,
                "pid": os.getpid(),
                "node_id": self.node_id,
                "ticket": self.ticket,
                "ticket_changed_at": self.ticket_changed_at,
                "started_at": self.started_at,
                "updated_at": utc_now(),
                "mode": "rendezvous",
                "peers": len(self.directory) if self.directory else 0,
                "seeds": len(self.seeds),
                "stats": self.stats,
            })

    async def _status_loop(self) -> None:
        while True:
            self.write_status()
            await asyncio.sleep(STATUS_INTERVAL)

    async def _heartbeat_loop(self) -> None:
        while True:
            await asyncio.sleep(HEARTBEAT_INTERVAL)
            s = self.stats
            log.info(
                "alive: %d peers | lobby in %d | announces %d ok / %d failed",
                len(self.directory), s["lobby_in"], s["announce_ok"], s["announce_fail"],
            )


# --- command line -------------------------------------------------------------

def parse_args(argv=None) -> argparse.Namespace:
    parser = argparse.ArgumentParser(
        description="Standalone Domegle bootstrap node: rendezvous only, ticket written to disk.",
    )
    parser.add_argument("--dir", type=Path, default=None,
                        help="state directory (default: $STATE_DIRECTORY or ~/.domegle-bootstrap)")
    parser.add_argument("--seed", action="append", default=[], metavar="TICKET",
                        help="another node's ticket to federate with (repeatable)")
    parser.add_argument("--no-default-seeds", action="store_true",
                        help="do not join through the built-in Domegle seed")
    parser.add_argument("--bind", metavar="ADDR:PORT",
                        help="fixed UDP address to listen on, e.g. 0.0.0.0:11204, so a firewall "
                             "rule can let peers connect directly (default: random port)")
    parser.add_argument("--log-level", default="INFO",
                        choices=["DEBUG", "INFO", "WARNING", "ERROR"])
    parser.add_argument("--show-ticket", action="store_true",
                        help="print the ticket of a running (or last run) node and exit")
    parser.add_argument("--version", action="version", version=f"%(prog)s {__version__}")
    return parser.parse_args(argv)


def seeds_from(args: argparse.Namespace, state: StateFiles) -> list[str]:
    # seeds.txt in the state dir lets you add seeds without editing the unit.
    extra_file = state.dir / "seeds.txt"
    from_file = []
    if extra_file.exists():
        from_file = [line.strip() for line in extra_file.read_text(encoding="utf-8").splitlines()
                     if line.strip() and not line.lstrip().startswith("#")]
    seeds = list(args.seed) + from_file + ([] if args.no_default_seeds else DEFAULT_SEEDS)
    return list(dict.fromkeys(seeds))


async def amain(args: argparse.Namespace) -> int:
    iroh.iroh_ffi.uniffi_set_event_loop(asyncio.get_running_loop())
    state = StateFiles(args.dir or default_state_dir())
    node = BootstrapNode(state, seeds_from(args, state), bind=args.bind)

    loop = asyncio.get_running_loop()
    for sig in (signal.SIGINT, signal.SIGTERM):
        with contextlib.suppress(NotImplementedError, AttributeError):   # Windows
            loop.add_signal_handler(sig, node.stop)
    return await node.run()


def main(argv=None) -> int:
    global iroh
    args = parse_args(argv)
    if args.show_ticket:
        ticket = StateFiles(args.dir or default_state_dir()).read_ticket()
        if not ticket:
            print("no ticket yet - has the node been started?", file=sys.stderr)
            return 1
        print(ticket)
        return 0

    # journald timestamps every line itself; don't print a second one.
    under_journal = bool(os.environ.get("JOURNAL_STREAM"))
    logging.basicConfig(
        level=getattr(logging, args.log_level),
        format=("" if under_journal else "%(asctime)s ") + "%(levelname)-7s %(message)s",
        datefmt="%Y-%m-%d %H:%M:%S",
        stream=sys.stdout,
    )
    iroh = load_iroh()
    try:
        return asyncio.run(amain(args))
    except KeyboardInterrupt:
        return 0


if __name__ == "__main__":
    sys.exit(main())
