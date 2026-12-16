"""End-to-end check: two nodes discover each other, pair, and relay signals.

Run with:  python tests/test_pairing.py
It spins up two real iroh endpoints in one process, seeds the second with the
first one's ticket, and drives them through the same command/event API the UI
uses. No Qt, no browser.
"""

from __future__ import annotations

import asyncio
import shutil
import sys
import tempfile
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))

import iroh  # noqa: E402

from domegle.config import Config  # noqa: E402
from domegle.core import DomegleCore  # noqa: E402


class Recorder:
    def __init__(self, name: str):
        self.name = name
        self.events: list[dict] = []

    def __call__(self, event: dict) -> None:
        self.events.append(event)

    def find(self, kind: str) -> dict | None:
        for event in reversed(self.events):
            if event.get("e") == kind:
                return event
        return None


async def wait_for(predicate, timeout: float, what: str):
    deadline = asyncio.get_running_loop().time() + timeout
    while asyncio.get_running_loop().time() < deadline:
        value = predicate()
        if value:
            return value
        await asyncio.sleep(0.2)
    raise AssertionError(f"timed out waiting for {what}")


def make_config(root: Path, name: str, bootstrap: list[str]) -> Config:
    cfg = Config()
    cfg.state_dir = root / name
    cfg.state_dir.mkdir(parents=True, exist_ok=True)
    cfg.bootstrap = list(bootstrap)
    cfg.nickname = name
    cfg.announce_interval = 2.0
    cfg.search_interval = 0.5
    cfg.rematch_cooldown = 5.0
    return cfg


async def main() -> int:
    iroh.iroh_ffi.uniffi_set_event_loop(asyncio.get_running_loop())
    root = Path(tempfile.mkdtemp(prefix="domegle-test-"))
    rec_a, rec_b = Recorder("alice"), Recorder("bob")
    core_a = DomegleCore(make_config(root, "alice", []), rec_a)
    core_b = None
    try:
        await core_a.start()
        print("alice:", core_a.node_id[:8])

        # Give alice a moment to pick up her relay so the ticket is dialable.
        await asyncio.sleep(2.0)
        core_a.backend.refresh_ticket()

        core_b = DomegleCore(make_config(root, "bob", [core_a.ticket]), rec_b)
        await core_b.start()
        print("bob:  ", core_b.node_id[:8])

        await wait_for(lambda: core_b.peer_count() > 0, 30, "bob to learn about alice")
        await wait_for(lambda: core_a.peer_count() > 0, 30, "alice to learn about bob")
        print("discovery ok")

        await core_a.handle_command({"c": "start"})
        await core_b.handle_command({"c": "start"})

        await wait_for(lambda: core_a.session is not None, 40, "alice to pair")
        await wait_for(lambda: core_b.session is not None, 40, "bob to pair")
        assert core_a.session.peer_id == core_b.node_id
        assert core_b.session.peer_id == core_a.node_id
        assert core_a.session.initiator != core_b.session.initiator
        print("paired; initiator =", "alice" if core_a.session.initiator else "bob")

        # SDP relay
        offer = {"type": "offer", "sdp": "v=0\r\no=- 1 1 IN IP4 127.0.0.1\r\n"}
        await core_a.handle_command({"c": "signal", "data": {"kind": "sdp", "sdp": offer}})
        got = await wait_for(lambda: rec_b.find("signal"), 10, "bob to receive the offer")
        assert got["data"]["sdp"] == offer, got
        print("sdp relay ok")

        # ICE relay
        candidate = {"candidate": "candidate:1 1 udp 1 10.0.0.1 5000 typ host", "sdpMid": "0"}
        await core_b.handle_command({"c": "signal", "data": {"kind": "ice", "candidate": candidate}})
        got = await wait_for(
            lambda: (rec_a.find("signal") or {}).get("data", {}).get("kind") == "ice"
            and rec_a.find("signal"),
            10,
            "alice to receive the candidate",
        )
        assert got["data"]["candidate"] == candidate, got
        print("ice relay ok")

        # Fallback chat over iroh
        await core_a.handle_command({"c": "chat", "text": "hello stranger"})
        got = await wait_for(lambda: rec_b.find("chat"), 10, "bob to receive chat")
        assert got["text"] == "hello stranger", got
        print("iroh chat ok")

        # Next: alice hangs up, bob must be told
        await core_a.handle_command({"c": "next"})
        await wait_for(lambda: core_b.session is None, 15, "bob to see the disconnect")
        assert rec_b.find("ended") is not None
        print("hangup ok")

        print("\nALL CHECKS PASSED")
        return 0
    finally:
        if core_b is not None:
            await core_b.shutdown()
        await core_a.shutdown()
        shutil.rmtree(root, ignore_errors=True)


if __name__ == "__main__":
    sys.exit(asyncio.run(main()))
