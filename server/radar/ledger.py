"""Persist verified history and keep unverified observations out of revisions."""

import argparse
from contextlib import closing
from datetime import date, datetime
from hashlib import sha256
import json
from pathlib import Path
import re
import sqlite3
from urllib.parse import urlsplit

from .collect import SHANGHAI, normalize


CRITICAL_FIELDS = ("activity_date", "start_time", "end_time", "title", "location", "speaker", "event_status", "scope")
FACT_FIELDS = ("title", "activity_date", "start_time", "end_time", "location", "speaker")
SCHEMA = """
CREATE TABLE IF NOT EXISTS runs (
    run_id TEXT PRIMARY KEY,
    import_time TEXT NOT NULL,
    business_date TEXT NOT NULL,
    snapshot_path TEXT NOT NULL,
    source_status TEXT NOT NULL
);
CREATE TABLE IF NOT EXISTS observations (
    run_id TEXT NOT NULL REFERENCES runs(run_id),
    lecture_id TEXT NOT NULL,
    result TEXT NOT NULL,
    payload TEXT NOT NULL,
    PRIMARY KEY (run_id, lecture_id)
);
CREATE TABLE IF NOT EXISTS authoritatives (
    lecture_id TEXT PRIMARY KEY,
    revision INTEGER NOT NULL CHECK (revision > 0),
    last_verified_at TEXT NOT NULL,
    payload TEXT NOT NULL
);
CREATE TABLE IF NOT EXISTS revisions (
    lecture_id TEXT NOT NULL,
    revision INTEGER NOT NULL CHECK (revision > 0),
    run_id TEXT NOT NULL REFERENCES runs(run_id),
    change_kind TEXT NOT NULL,
    payload TEXT NOT NULL,
    PRIMARY KEY (lecture_id, revision)
);
CREATE TABLE IF NOT EXISTS source_aliases (
    alias_id TEXT PRIMARY KEY,
    lecture_id TEXT NOT NULL REFERENCES authoritatives(lecture_id)
);
"""


def canonical(value):
    return json.dumps(value, sort_keys=True, ensure_ascii=False, separators=(",", ":"))


def validate_url(value):
    result = urlsplit(value)
    return bool(result.scheme == "https" and result.hostname and result.path.strip("/") and not result.username)


def source_key(institution, url):
    return sha256(f"{institution}\n{url}".encode()).hexdigest()[:24]


def verify_rows(rows, evidence_dir):
    """Only accept records produced by the local feed normalizer."""
    seen = set()
    for row in rows:
        expected = normalize(row)
        key = expected["lecture_id"]
        if expected != row or key in seen:
            raise ValueError("Invalid normalized event or repeated source")
        seen.add(key)


def decide(previous, incoming):
    if incoming["verification"] != "verified" or incoming["scope"] == "outside":
        return "review" if previous else "candidate"
    if previous is None:
        return "discovered"
    changed = [key for key in CRITICAL_FIELDS if previous.get(key) != incoming.get(key)]
    if not changed:
        return "confirmed"
    if all(previous.get(key) is None and incoming.get(key) is not None for key in changed):
        return "new_field"
    return "review"


def ingest(snapshot, database):
    serialized = snapshot.read_bytes()
    run_id = sha256(serialized).hexdigest()
    data = json.loads(serialized)
    rows = data["rows"]
    verify_rows(rows, snapshot.parent / "evidence")
    stamp = datetime.now(SHANGHAI).isoformat(timespec="seconds")
    results = {}
    with closing(sqlite3.connect(database, timeout=15)) as connection:
        connection.execute("PRAGMA foreign_keys = ON")
        connection.executescript(SCHEMA)
        with connection:
            connection.execute("BEGIN IMMEDIATE")
            existing_columns = {column[1] for column in connection.execute("PRAGMA table_info(runs)")}
            if "snapshot_path" not in existing_columns:
                connection.execute("ALTER TABLE runs ADD COLUMN snapshot_path TEXT")
            inserted = connection.execute(
                "INSERT OR IGNORE INTO runs(run_id,import_time,business_date,snapshot_path,source_status) VALUES (?, ?, ?, ?, ?)",
                (run_id, stamp, data["business_date"], str(snapshot.resolve()), canonical(data["source_runs"])),
            ).rowcount
            if inserted == 0:
                return {"duplicate_run": True, "run_id": run_id}
            for row in rows:
                observed_key = row["lecture_id"]
                alias = connection.execute("SELECT lecture_id FROM source_aliases WHERE alias_id=?", (observed_key,)).fetchone()
                key = alias[0] if alias else observed_key
                stored = connection.execute("SELECT revision, payload FROM authoritatives WHERE lecture_id = ?", (key,)).fetchone()
                if not stored and row["verification"] == "verified":
                    existing_aliases = []
                    for url in row.get("duplicate_sources", []):
                        alternate = source_key(row["institution"], url)
                        candidate = connection.execute("""
                            SELECT lecture_id,revision,payload FROM authoritatives WHERE lecture_id=?
                            UNION
                            SELECT a.lecture_id,a.revision,a.payload FROM source_aliases sa
                              JOIN authoritatives a ON a.lecture_id=sa.lecture_id WHERE sa.alias_id=?
                        """, (alternate, alternate)).fetchone()
                        if candidate and candidate not in existing_aliases:
                            existing_aliases.append(candidate)
                    if len(existing_aliases) == 1:
                        key, revision, payload = existing_aliases[0]
                        stored = (revision, payload)
                        connection.execute("INSERT OR IGNORE INTO source_aliases VALUES (?,?)", (observed_key, key))
                        alias = (key,)
                    elif existing_aliases:
                        connection.execute("INSERT INTO observations VALUES (?,?,?,?)", (run_id, observed_key, "review", canonical(row)))
                        results["review"] = results.get("review", 0) + 1
                        continue
                previous = json.loads(stored[1]) if stored else None
                change = decide(previous, row)
                if alias and change == "new_field":
                    change = "review"
                payload = canonical(row)
                connection.execute("INSERT INTO observations VALUES (?, ?, ?, ?)", (run_id, observed_key, change, payload))
                results[change] = results.get(change, 0) + 1
                if change in {"discovered", "new_field"}:
                    revision = stored[0] + 1 if stored else 1
                    authoritative = canonical({**row, "revision": revision})
                    connection.execute("INSERT INTO revisions VALUES (?, ?, ?, ?, ?)", (key, revision, run_id, change, authoritative))
                    connection.execute("""
                        INSERT INTO authoritatives VALUES (?, ?, ?, ?)
                        ON CONFLICT (lecture_id) DO UPDATE SET
                          revision=excluded.revision, last_verified_at=excluded.last_verified_at, payload=excluded.payload
                    """, (key, revision, stamp, authoritative))
                elif change == "confirmed":
                    connection.execute("UPDATE authoritatives SET last_verified_at = ? WHERE lecture_id = ?", (stamp, key))
                if change in {"confirmed", "new_field", "discovered"}:
                    for url in row.get("duplicate_sources", []):
                        other_key = source_key(row["institution"], url)
                        identity_in_use = connection.execute(
                            "SELECT 1 FROM authoritatives WHERE lecture_id=?", (other_key,),
                        ).fetchone()
                        if other_key != key and not identity_in_use:
                            connection.execute("INSERT OR IGNORE INTO source_aliases VALUES (?,?)", (other_key, key))
    return {"run_id": run_id, "changes": results}


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("snapshot", type=Path)
    parser.add_argument("database", type=Path)
    args = parser.parse_args()
    print(json.dumps(ingest(args.snapshot, args.database), ensure_ascii=False, indent=2))
