"""Runtime configuration for a Domegle node."""

from __future__ import annotations

import json
import os
import secrets
from dataclasses import dataclass, field, asdict
from pathlib import Path

# --- wire identifiers -------------------------------------------------------

# Gossip topic (only used when the installed iroh build ships gossip support).
TOPIC_BYTES = b"domegle_global_lobby_v1000000000"

# ALPNs. SIGNAL carries the WebRTC handshake, LOBBY carries peer exchange.
SIGNAL_ALPN = b"/domegle/signal/1"
LOBBY_ALPN = b"/domegle/lobby/1"
GOSSIP_APP_ALPN = b"/domegle/0.9"

PROTOCOL_VERSION = 1

# Seed nodes. Any running Domegle node is a valid seed: it answers LOBBY_ALPN
# and hands back the peers it knows about, so the roster spreads epidemically.
DEFAULT_BOOTSTRAP = [
    "endpointabl7ipoeu3rvolszmxlo4rcylex6u2wdom3xhn2ery7uahznsoa2ubaaenuhi5dqom5c6l3fovrtcljrfzzgk3dbpexg4mbonfzg62bonruw42zof4aqacqkbilp3vycaeadgrgn4h65oaqbaeqacqoqbaabnyiaaaaaaaaaaop7p3yc",
]

DEFAULT_ICE_SERVERS = [
    {"urls": ["stun:stun.l.google.com:19302"]},
    {"urls": ["stun:stun1.l.google.com:19302"]},
]


def default_state_dir() -> Path:
    env = os.environ.get("DOMEGLE_HOME")
    if env:
        return Path(env)
    return Path.home() / ".domegle"


@dataclass
class Config:
    # identity / storage
    state_dir: Path = field(default_factory=default_state_dir)
    nickname: str = "stranger"

    # discovery
    bootstrap: list[str] = field(default_factory=lambda: list(DEFAULT_BOOTSTRAP))
    announce_interval: float = 8.0       # seconds between lobby announces
    peer_ttl: float = 150.0              # drop peers unheard-of for this long
    fanout: int = 3                      # peers contacted per announce round

    # matchmaking
    match_timeout: float = 12.0          # wait for match_ok before giving up
    rematch_cooldown: float = 90.0       # don't re-pair with the same peer
    dial_retry_cooldown: float = 20.0    # back off after a failed/busy dial
    search_interval: float = 1.0         # seconds between match attempts

    # webrtc
    ice_servers: list[dict] = field(default_factory=lambda: list(DEFAULT_ICE_SERVERS))

    # local plumbing
    http_host: str = "127.0.0.1"
    ipc_token: str = field(default_factory=lambda: secrets.token_urlsafe(24))

    # misc
    verbose: bool = False
    last_seen_desktop_windows_release: str = ""

    # ---------------------------------------------------------------- io ----
    @property
    def path(self) -> Path:
        return self.state_dir / "config.json"

    @property
    def secret_key_path(self) -> Path:
        return self.state_dir / "secret.key"

    @classmethod
    def load(cls, state_dir: Path | None = None) -> "Config":
        cfg = cls()
        if state_dir is not None:
            cfg.state_dir = Path(state_dir)
        cfg.state_dir.mkdir(parents=True, exist_ok=True)
        if cfg.path.exists():
            try:
                raw = json.loads(cfg.path.read_text(encoding="utf-8"))
            except Exception:
                raw = {}
            for key, value in raw.items():
                if key in {"state_dir", "ipc_token"}:
                    continue
                if hasattr(cfg, key):
                    setattr(cfg, key, value)
        # Seeds are additive: never lose the built-in ones.
        cfg.bootstrap = _unique(list(cfg.bootstrap) + list(DEFAULT_BOOTSTRAP))
        return cfg

    def save(self) -> None:
        self.state_dir.mkdir(parents=True, exist_ok=True)
        data = asdict(self)
        data.pop("state_dir", None)
        data.pop("ipc_token", None)
        tmp = self.path.with_suffix(".tmp")
        tmp.write_text(json.dumps(data, indent=2), encoding="utf-8")
        tmp.replace(self.path)

    def add_bootstrap(self, ticket: str) -> bool:
        ticket = ticket.strip()
        if not ticket or ticket in self.bootstrap:
            return False
        self.bootstrap.append(ticket)
        self.save()
        return True

    def load_or_create_secret(self) -> bytes:
        """A stable identity keeps our node id (and ticket) across restarts."""
        p = self.secret_key_path
        if p.exists():
            data = bytes.fromhex(p.read_text(encoding="utf-8").strip())
            if len(data) == 32:
                return data
        data = secrets.token_bytes(32)
        p.write_text(data.hex(), encoding="utf-8")
        try:
            os.chmod(p, 0o600)
        except OSError:
            pass
        return data


def _unique(items: list[str]) -> list[str]:
    seen: set[str] = set()
    out: list[str] = []
    for item in items:
        item = item.strip()
        if item and item not in seen:
            seen.add(item)
            out.append(item)
    return out
