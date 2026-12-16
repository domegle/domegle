"""Newline-delimited JSON framing over an iroh bi-directional stream.

Every Domegle message is one JSON object on one line. The stream is used for
the WebRTC handshake (SDP + ICE), for lobby peer exchange, and as a text-chat
fallback when the WebRTC data channel never opens.
"""

from __future__ import annotations

import asyncio
import json

MAX_FRAME = 1 << 20        # 1 MiB - an SDP blob is a few KiB at most
READ_CHUNK = 64 * 1024


class ProtocolError(Exception):
    pass


class FrameReader:
    """Reads JSON objects from an iroh RecvStream."""

    def __init__(self, recv):
        self._recv = recv
        self._buf = bytearray()
        self._eof = False

    async def read(self) -> dict | None:
        """Next message, or None at end of stream."""
        while True:
            nl = self._buf.find(b"\n")
            if nl >= 0:
                line = bytes(self._buf[:nl])
                del self._buf[: nl + 1]
                line = line.strip()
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
                    raise ProtocolError("truncated frame at end of stream")
                return None

            try:
                chunk = await self._recv.read(READ_CHUNK)
            except Exception:
                # A closed connection surfaces as an ffi error; treat as EOF.
                chunk = None
            if not chunk:
                self._eof = True
                continue
            if len(self._buf) + len(chunk) > MAX_FRAME:
                raise ProtocolError("frame exceeds maximum size")
            self._buf += chunk

    async def read_typed(self, timeout: float | None = None) -> dict | None:
        if timeout is None:
            return await self.read()
        return await asyncio.wait_for(self.read(), timeout)


class FrameWriter:
    """Writes JSON objects to an iroh SendStream (serialised by a lock)."""

    def __init__(self, send):
        self._send = send
        self._lock = asyncio.Lock()
        self.closed = False

    async def write(self, msg: dict) -> None:
        if self.closed:
            return
        payload = json.dumps(msg, separators=(",", ":")).encode("utf-8") + b"\n"
        if len(payload) > MAX_FRAME:
            raise ProtocolError("frame exceeds maximum size")
        async with self._lock:
            await self._send.write_all(payload)

    async def finish(self) -> None:
        if self.closed:
            return
        self.closed = True
        try:
            await self._send.finish()
        except Exception:
            pass


def open_frames(bi) -> tuple[FrameWriter, FrameReader]:
    """Wrap an iroh BiStream into (writer, reader)."""
    return FrameWriter(bi.send()), FrameReader(bi.recv())


def close_connection(conn, code: int = 0, reason: bytes = b"bye") -> None:
    """Close an iroh connection across binding variants.

    iroh 1.x wants ``close(error_code, reason)``; some builds expose a
    zero-argument ``close()``. Never let either shape raise at a call site.
    """
    if conn is None:
        return
    try:
        conn.close(code, reason)
    except TypeError:
        try:
            conn.close()
        except Exception:
            pass
    except Exception:
        pass


#  message constructors 

def hello(node_id: str, nickname: str, version: int) -> dict:
    return {"t": "hello", "v": version, "node_id": node_id, "nick": nickname}


def match_request(node_id: str) -> dict:
    return {"t": "match_req", "node_id": node_id}


def match_ok(nickname: str) -> dict:
    return {"t": "match_ok", "nick": nickname}


def match_busy(reason: str = "busy") -> dict:
    return {"t": "match_busy", "reason": reason}


def sdp(description: dict) -> dict:
    return {"t": "sdp", "sdp": description}


def ice(candidate: dict) -> dict:
    return {"t": "ice", "candidate": candidate}


def chat(text: str) -> dict:
    return {"t": "chat", "text": text}


def typing(active: bool) -> dict:
    return {"t": "typing", "on": bool(active)}


def bye(reason: str = "left") -> dict:
    return {"t": "bye", "reason": reason}
