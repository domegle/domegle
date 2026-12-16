# Tests

Each file is a standalone script — they spin up real iroh endpoints, so they
need working network access.

```bash
python tests/test_pairing.py
```

Two nodes in one process: discovery → pairing → SDP/ICE relay → chat → hangup.

```bash
python tests/test_runtime.py
```

Static server, IPC websocket, token rejection, command round-trip.

```bash
python tests/test_gui.py
```

Opens the real Qt window and reads live node state back out of the page.
