"""Entry point: ``python -m domegle``."""

from __future__ import annotations

import argparse
import logging
import signal
import sys
import threading
import time
from logging.handlers import RotatingFileHandler
from pathlib import Path

from .config import Config
from .net import backend_kind


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        prog="domegle",
        description="Decentralized Omegle-style chat over iroh + WebRTC.",
    )
    parser.add_argument("--nick", help="display name shown to strangers")
    parser.add_argument(
        "--seed",
        action="append",
        default=[],
        metavar="TICKET",
        help="extra bootstrap ticket (repeatable)",
    )
    parser.add_argument("--home", type=Path, help="state directory (default ~/.domegle)")
    parser.add_argument(
        "--headless",
        action="store_true",
        help="run as a bootstrap/relay node with no window",
    )
    parser.add_argument("--print-ticket", action="store_true", help="print our ticket and exit")
    parser.add_argument("-v", "--verbose", action="store_true", help="debug logging")
    return parser


def configure_logging(verbose: bool, log_file: Path | None = None) -> None:
    """Console logging where there is a console, plus an optional log file.

    A windowed PyInstaller build has no stdout at all - ``sys.stderr`` is None -
    so a StreamHandler there would raise on the first record. The log file is
    what makes those builds debuggable.
    """
    level = logging.DEBUG if verbose else logging.INFO
    formatter = logging.Formatter(
        "%(asctime)s %(levelname)-7s %(name)s: %(message)s", datefmt="%H:%M:%S"
    )
    root = logging.getLogger()
    root.setLevel(level)
    for handler in list(root.handlers):
        root.removeHandler(handler)

    if sys.stderr is not None:
        stream = logging.StreamHandler()
        stream.setFormatter(formatter)
        root.addHandler(stream)

    if log_file is not None:
        try:
            log_file.parent.mkdir(parents=True, exist_ok=True)
            rotating = RotatingFileHandler(
                log_file, maxBytes=1_000_000, backupCount=2, encoding="utf-8"
            )
            rotating.setFormatter(formatter)
            root.addHandler(rotating)
        except OSError:
            pass

    if not root.handlers:
        root.addHandler(logging.NullHandler())
    logging.getLogger("websockets").setLevel(logging.WARNING)


def main(argv: list[str] | None = None) -> int:
    args = build_parser().parse_args(argv)
    config = Config.load(args.home)
    configure_logging(args.verbose, config.state_dir / "domegle.log")
    log = logging.getLogger("domegle")

    config.verbose = args.verbose
    if args.nick:
        config.nickname = args.nick
    for ticket in args.seed:
        config.add_bootstrap(ticket)
    config.save()

    # Imported late so --help works without Qt installed.
    from .bridge import NodeRuntime

    runtime = NodeRuntime(config)
    log.info("starting node (%s discovery)...", backend_kind())
    runtime.start()
    log.info("node id : %s", runtime.core.node_id)
    log.info("ticket  : %s", runtime.core.ticket)
    log.info("ui      : %s", runtime.url)

    if args.print_ticket:
        print(runtime.core.ticket)
        runtime.stop()
        return 0

    if args.headless:
        stop = threading.Event()

        def _sigint(*_):
            stop.set()

        signal.signal(signal.SIGINT, _sigint)
        log.info("headless bootstrap node running - Ctrl+C to stop")
        try:
            while not stop.is_set():
                time.sleep(0.5)
        finally:
            runtime.stop()
        return 0

    from .ui import run_gui

    try:
        return run_gui(runtime)
    finally:
        runtime.stop()


if __name__ == "__main__":
    sys.exit(main())
