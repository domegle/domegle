# Domegle Desktop

Just want the executable? Download the executable(s) from the latest release and read [how the app works](docs/working.md) and connecting it to the other clients, or try [building the app yourself](docs/building-executables.md).

<br>

<p align="center">
<img src="assets/web-hero-new.png" width="630">
</p>
<br>



A decentralized, Omegle-style random chat desktop app.

* **iroh** (QUIC p2p) finds strangers and carries the signalling — no signalling
  server, no STUN-only offer/answer exchange over some websocket in the cloud.
* **WebRTC** carries camera, microphone and low-latency text between the two
  paired peers.
* **PySide6 + QtWebEngine** hosts the UI, so the WebRTC stack is the real
  Chromium one.


## Install and run

```bash
pip install -r requirements.txt
```

```bash
python -m domegle
```

Useful flags:

| flag | meaning |
| --- | --- |
| `--nick NAME` | display name shown to strangers |
| `--seed TICKET` | add a bootstrap ticket (repeatable) |
| `--headless` | run as a bootstrap/relay node with no window |
| `--print-ticket` | print this node's ticket and exit |
| `--home DIR` | state directory (default `~/.domegle`, or `$DOMEGLE_HOME`) |
| `-v` | debug logging |

State (identity key, config) lives in `~/.domegle`. The identity key is stable,
so your node id and ticket survive restarts.


## Running your own seed

Any node is a valid seed. To keep one online:

```bash
python -m domegle --headless -v
```

Copy the ticket it logs and hand it to others with `--seed`, or paste it into
**Settings → Add a bootstrap ticket** in the app.


---

## Notes and limits

* The PyPI `iroh` package (1.x) has no gossip; the rendezvous backend is what
  actually runs there and it is exercised by the tests. If you install a
  gossip-enabled `iroh-ffi` build, the gossip backend is selected
  automatically and runs *alongside* the lobby exchange.
* Media needs a camera/mic permission grant; the Qt shell grants it
  automatically for the app's own loopback origin and denies everything else.
  With no camera the app degrades to receive-only video plus text.
* There is no moderation, reporting, or content filtering here, and peers learn
  each other's IP addresses once WebRTC connects directly — the same exposure
  any p2p video chat has.

## Docs
Related Documentation

- <a href="docs/config.md">Configuration</a>
- <a href="docs/working.md"> Working </a>
- <a href="docs/building-executables.md">Build From Source (Executbales) </a>
