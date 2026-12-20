"""Content-addressed application backup with isolated restore verification."""

import argparse
from contextlib import closing, contextmanager
from hashlib import sha256
import json
import os
from pathlib import Path, PurePosixPath
import re
import shutil
import sqlite3
import stat
from uuid import uuid4

from .files import STAGING, FileLibrary, _binary
from .service import now_china, timestamp


DB_PATH = "Database/lecture-radar.sqlite"
SUPPORTED_CONFIGS = {"service.json", "retention.json"}


def file_hash(file):
    with file.open("rb") as stream:
        from hashlib import file_digest
        return file_digest(stream, sha256).hexdigest()


def special(path):
    info = path.lstat()
    return stat.S_ISLNK(info.st_mode) or bool(getattr(info, "st_file_attributes", 0) & 0x400)


def plain_files(root):
    if root.is_dir() and not special(root):
        for entry in sorted(root.iterdir()):
            if entry.name.casefold() != STAGING and not special(entry):
                if entry.is_file() and entry.lstat().st_nlink == 1:
                    yield entry
                elif entry.is_dir():
                    yield from plain_files(entry)


def copy_object(file, storage):
    read, _ = _binary(file)
    with read:
        from hashlib import file_digest
        digest = file_digest(read, sha256).hexdigest()
    target = storage / digest
    if not target.is_file():
        temporary = storage / (digest + "." + uuid4().hex + ".part")
        with staged_file(temporary):
            source, _ = _binary(file)
            with source, temporary.open("xb") as out:
                shutil.copyfileobj(source, out, 1024 * 1024)
            if file_hash(temporary) != digest:
                raise ValueError("Source changed while backup read it")
            try:
                os.link(temporary, target)
            except FileExistsError:
                pass
    if file_hash(target) != digest:
        raise ValueError("An existing backup object failed verification")
    return {"sha256": digest, "bytes": target.stat().st_size}


@contextmanager
def staged_file(path):
    try:
        yield
    finally:
        path.unlink(missing_ok=True)


def publish_json(path, value):
    temporary = path.with_name(path.name + "." + uuid4().hex + ".part")
    with staged_file(temporary):
        with temporary.open("x", encoding="utf-8") as output:
            json.dump(value, output, ensure_ascii=False, indent=2)
            output.flush()
            os.fsync(output.fileno())
        try:
            os.link(temporary, path)
        except FileExistsError:
            return json.loads(path.read_bytes())
    return value


def backup(root, label=None):
    root = Path(root).resolve()
    location = root / "Backups"
    storage = location / "objects"
    maintenance = location / "staged"
    manifests = location / "manifests"
    for directory in (storage, maintenance, manifests):
        directory.mkdir(parents=True, exist_ok=True)
    backup_id = label or now_china().strftime("%Y%m%dT%H%M%S") + "-" + uuid4().hex[:8]
    if not backup_id.replace("-", "").isalnum():
        raise ValueError("Invalid backup identifier")
    marker = manifests / (backup_id + ".json")
    if marker.exists():
        return json.loads(marker.read_bytes())
    working = maintenance / (backup_id + "-" + uuid4().hex[:8] + ".sqlite")
    with staged_file(working):
        with closing(sqlite3.connect(root / DB_PATH)) as source, closing(sqlite3.connect(working)) as copy:
            source.backup(copy)
            if copy.execute("PRAGMA integrity_check").fetchone()[0] != "ok":
                raise ValueError("Backup database failed integrity check")
            runs = copy.execute("SELECT run_id,snapshot_path FROM runs").fetchall()
            tables = {row[0] for row in copy.execute("SELECT name FROM sqlite_master WHERE type='table'")}
            inbox = copy.execute("SELECT stored_name,sha256 FROM library_inbox WHERE stored_name IS NOT NULL").fetchall() if "library_inbox" in tables else []
            catalog = copy.execute("SELECT relative_path,sha256 FROM library_entries WHERE available=1 AND kind='file'").fetchall() if "library_entries" in tables else []
        entries = {DB_PATH: copy_object(working, storage)}
    for directory in ("Files", "Inbox"):
        for file in plain_files(root / directory):
            entries[file.relative_to(root).as_posix()] = copy_object(file, storage)
    for filename in SUPPORTED_CONFIGS:
        file = root / "Config" / filename
        if file.is_file() and not special(file):
            entries[file.relative_to(root).as_posix()] = copy_object(file, storage)
    for name, digest in inbox:
        if entries.get("Inbox/" + name, {}).get("sha256") != digest:
            raise ValueError("Archived Inbox attachment changed or disappeared")
    needs_reindex = [name for name, digest in catalog if entries.get("Files/" + name, {}).get("sha256") != digest]
    legacy_runs = []
    for run_id, location in runs:
        if not location:
            legacy_runs.append(run_id)
            continue
        if not re.fullmatch(r"[0-9a-f]{64}", run_id):
            raise ValueError("Invalid archived snapshot identifier")
        snapshot = Path(location)
        if not snapshot.is_file() or special(snapshot):
            raise ValueError("Evidence snapshot missing for a committed import")
        prefix = "Evidence/" + run_id
        pointer = copy_object(snapshot, storage)
        if pointer["sha256"] != run_id:
            raise ValueError("Committed snapshot differs from the archived bytes")
        entries[prefix + "/snapshot.json"] = pointer
        raw = json.loads((storage / run_id).read_bytes())
        documents = [doc for row in raw["rows"] for doc in row["documents"]]
        documents.extend(page["evidence"] for source in raw["source_runs"] for page in source["list_pages"])
        for doc in documents:
            filename = PurePosixPath(doc["path"]).name
            uri = prefix + "/evidence/" + filename
            if uri in entries:
                continue
            if not re.fullmatch(r"[a-f0-9]{64}\.(?:html|png|jpg)", filename) or Path(filename).stem != doc["sha256"]:
                raise ValueError("Invalid committed evidence locator")
            saved = copy_object(snapshot.parent / "evidence" / filename, storage)
            if saved["sha256"] != doc["sha256"]:
                raise ValueError("Committed evidence differs from the archived bytes")
            entries[uri] = saved
    manifest = {"backup_id": backup_id, "created_at": timestamp(), "database_integrity": "ok",
                "objects": entries, "missing_evidence_runs": legacy_runs, "files_pending_reindex": needs_reindex}
    return publish_json(marker, manifest)


def restore(repository, manifest, destination):
    destination = Path(destination).resolve()
    if destination.exists():
        raise ValueError("Restore into a new directory")
    destination.mkdir(parents=True)
    for name, entry in manifest["objects"].items():
        rel = PurePosixPath(name)
        if rel.is_absolute() or ".." in rel.parts or "\\" in name or ":" in name:
            raise ValueError("Invalid relative backup path")
        digest = entry["sha256"]
        if len(digest) != 64 or any(c not in "0123456789abcdef" for c in digest):
            raise ValueError("Invalid backup object key")
        source = Path(repository) / "objects" / digest
        if not source.is_file() or special(source) or file_hash(source) != digest:
            raise ValueError("Missing or corrupted backup object")
        target = destination.joinpath(*rel.parts)
        target.parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(source, target)
    database = destination / DB_PATH
    with closing(sqlite3.connect(database)) as conn:
        with conn:
            for run_id, previous in conn.execute("SELECT run_id,snapshot_path FROM runs").fetchall():
                copy = destination / "Evidence" / run_id / "snapshot.json"
                if copy.is_file():
                    conn.execute("UPDATE runs SET snapshot_path=? WHERE run_id=?", (str(copy), run_id))
                elif previous is not None:
                    raise ValueError("Backup is missing archived evidence referenced by the database")
            conn.execute("UPDATE service_identity SET epoch=? WHERE id=1", (uuid4().hex[:12],))
            conn.execute("UPDATE refresh_jobs SET status='failed',ended_at=?,job_note='Interrupted during restore' WHERE status='running'", (timestamp(),))
        integrity = conn.execute("PRAGMA integrity_check").fetchone()[0]
        if integrity != "ok" or conn.execute("PRAGMA foreign_key_check").fetchone():
            raise ValueError("Restored database failed integrity or foreign key check")
        rows = conn.execute("SELECT COUNT(*) FROM authoritatives").fetchone()[0]
    reindexed = bool(manifest.get("files_pending_reindex"))
    if reindexed:
        FileLibrary(database, destination / "Files", destination / "Inbox").scan()
    return {"restore_integrity": integrity, "authority_rows": rows, "files": len(manifest["objects"]) - 1,
            "files_reindexed": reindexed}


def ensure_weekly_backup(root):
    week = now_china().isocalendar()
    label = f"{week.year}-W{week.week:02}"
    manifest = backup(root, label)
    repository = Path(root) / "Backups"
    verdict = repository / "manifests" / (label + ".objects-verified.json")
    if not verdict.exists():
        source = repository / "objects" / manifest["objects"][DB_PATH]["sha256"]
        with closing(sqlite3.connect(source.resolve().as_uri() + "?mode=ro&immutable=1", uri=True)) as conn:
            integrity = conn.execute("PRAGMA integrity_check").fetchone()[0]
            if integrity != "ok" or conn.execute("PRAGMA foreign_key_check").fetchone():
                raise ValueError("Weekly backup failed isolated database verification")
            result = {"database_integrity": integrity, "authority_rows": conn.execute("SELECT COUNT(*) FROM authoritatives").fetchone()[0],
                      "objects": len(manifest["objects"]), "mode": "hashes_and_isolated_sqlite"}
        publish_json(verdict, result)
    return manifest


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("root", type=Path)
    parser.add_argument("--restore-to", type=Path)
    args = parser.parse_args()
    result = backup(args.root)
    if args.restore_to:
        manifest = result
        result = restore(args.root / "Backups", manifest, args.restore_to)
        publish_json(args.root / "Backups" / "manifests" / (manifest["backup_id"] + ".verified.json"), result)
    print(json.dumps({key: value for key, value in result.items() if key != "objects"}, ensure_ascii=False, indent=2))
