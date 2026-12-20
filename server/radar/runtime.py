"""Start the private loopback API and single persistent refresh worker."""

import argparse
from contextlib import contextmanager
import json
import logging
import os
from pathlib import Path
import threading
from time import monotonic

from .service import Service


LOG = logging.getLogger("lecture_radar.worker")


@contextmanager
def worker_lease(file):
    with file.open("a+b") as handle:
        handle.seek(0)
        if not handle.read(1):
            handle.write(b"\0")
            handle.flush()
        handle.seek(0)
        try:
            if os.name == "nt":
                import msvcrt
                msvcrt.locking(handle.fileno(), msvcrt.LK_NBLCK, 1)
            else:
                import fcntl
                fcntl.flock(handle, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except OSError as exc:
            raise SystemExit("Another worker already owns this data directory") from exc
        yield


def worker(service, files, stop):
    from .backup import ensure_weekly_backup
    from .service import now_china

    service.recover_interrupted()
    last_backup_week = None
    backup_retry_at = 0
    while not stop.is_set():
        try:
            run = service.work_once()
            if run:
                files.scan()
        except Exception:
            LOG.exception("Work item failed; existing data remains available")
        week = now_china().date().isocalendar()[:2]
        if week != last_backup_week and monotonic() >= backup_retry_at:
            try:
                ensure_weekly_backup(service.root)
                last_backup_week = week
            except Exception:
                backup_retry_at = monotonic() + 6 * 3600
                LOG.exception("Weekly backup incomplete; another attempt is scheduled")
        stop.wait(12)


def load_app(root, credentials_path):
    from .api import ApiCredential, create_app
    from .files import FileLibrary
    from .web import mount_management

    service = Service(root)
    files = FileLibrary(service.database, service.root / "Files", service.root / "Inbox")
    file = json.loads(credentials_path.read_bytes())
    credentials = [ApiCredential(entry["principal_id"], entry["token_sha256"], frozenset(entry["scopes"])) for entry in file]
    if not credentials:
        raise ValueError("At least one application credential is required")
    app = create_app(service, files, credentials)
    mount_management(app)
    return app, service, files


def serve(root, credentials_path, port):
    import uvicorn

    app, service, files = load_app(root, credentials_path)
    with worker_lease(service.database.parent / "worker.lock"):
        files.scan()
        stop = threading.Event()
        thread = threading.Thread(target=worker, args=(service, files, stop), name="lecture-radar-worker", daemon=True)
        thread.start()
        try:
            uvicorn.run(app, host="127.0.0.1", port=port, access_log=False, proxy_headers=False,
                        limit_concurrency=16, timeout_keep_alive=15, timeout_graceful_shutdown=20)
        finally:
            stop.set()
            thread.join(timeout=25)


if __name__ == "__main__":
    logging.basicConfig(level=logging.INFO, format="%(asctime)s [%(levelname)s] %(message)s")
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--root", required=True, type=Path)
    parser.add_argument("--credentials", required=True, type=Path)
    parser.add_argument("--port", type=int, default=18783)
    args = parser.parse_args()
    serve(args.root, args.credentials, args.port)
