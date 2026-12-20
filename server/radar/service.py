"""Private workstation service state and read views."""

from contextlib import closing, contextmanager
from datetime import date, datetime, time, timedelta
from hashlib import sha256
import json
from pathlib import Path
import re
import sqlite3
from uuid import uuid4

from . import VERSION, collect, ledger


SCHEDULER_SCHEMA = """
CREATE TABLE IF NOT EXISTS refresh_settings (
    id INTEGER PRIMARY KEY CHECK (id = 1),
    weekday INTEGER NOT NULL,
    time TEXT NOT NULL,
    enabled INTEGER NOT NULL,
    revision INTEGER NOT NULL,
    updated_at TEXT NOT NULL
);
CREATE TABLE IF NOT EXISTS refresh_jobs (
    run_id TEXT PRIMARY KEY,
    kind TEXT NOT NULL,
    mode TEXT NOT NULL,
    scope TEXT NOT NULL,
    status TEXT NOT NULL,
    requested_at TEXT NOT NULL,
    started_at TEXT,
    ended_at TEXT,
    schedule_key TEXT UNIQUE,
    job_note TEXT,
    ledger_run_id TEXT,
    result TEXT
);
CREATE TABLE IF NOT EXISTS refresh_keys (
    key TEXT PRIMARY KEY,
    request TEXT NOT NULL,
    run_id TEXT NOT NULL REFERENCES refresh_jobs(run_id)
);
CREATE TABLE IF NOT EXISTS service_identity (
    id INTEGER PRIMARY KEY CHECK (id=1),
    epoch TEXT NOT NULL
);
"""
QUEUED = ("queued", "running")
DONE = ("success", "partial", "failed")


class ServiceMissing(ValueError):
    pass


class ServiceConflict(ValueError):
    pass


class ServiceCursorExpired(ValueError):
    pass


def now_china():
    return datetime.now(collect.SHANGHAI)


def timestamp():
    return now_china().isoformat(timespec="seconds")


def decode_cursor(value, prefix):
    if not value:
        return 0
    match = re.fullmatch(rf"{prefix}\.(\d{{1,16}})", value)
    if not match:
        raise ServiceCursorExpired("Cursor is invalid or belongs to another resource")
    return int(match[1])


def visible(row):
    result = dict(row)
    for key in ("documents",):
        if key in result:
            result[key] = [{field: value for field, value in doc.items() if field != "path"} for doc in result[key]]
    if "review" in result:
        decision = result.pop("review")
        result["reviewed_change"] = {
            "event_status": result["event_status"],
            "source_url": result.get("revision_notice_url"),
            "proof_sha256": decision["proof_sha256"],
        }
    if "revision_evidence" in result:
        result.pop("revision_evidence")
    return result


def list_slice(items, offset, limit, prefix):
    if not 1 <= limit <= 200:
        raise ValueError("limit must be 1–200")
    result = items[offset:offset + limit]
    more = offset + len(result) < len(items)
    return {
        "items": result, "next_cursor": f"{prefix}.{offset + len(result)}" if more else None,
        "has_more": more, "server_time": timestamp(),
    }


class Service:
    def __init__(self, root):
        self.root = Path(root).resolve()
        self.database = self.root / "Database" / "lecture-radar.sqlite"
        self.runs_dir = self.root / "Reports" / "refresh"
        self.runs_dir.mkdir(parents=True, exist_ok=True)
        self.database.parent.mkdir(parents=True, exist_ok=True)
        self.source_ids = {row["id"] for row in json.loads(collect.SOURCE_FILE.read_bytes())}
        with self.connection() as conn:
            conn.execute("PRAGMA journal_mode = WAL")
            conn.executescript(ledger.SCHEMA + SCHEDULER_SCHEMA)
            conn.execute("INSERT OR IGNORE INTO refresh_settings VALUES (1,6,'10:00',0,1,?)", (timestamp(),))
            conn.execute("INSERT OR IGNORE INTO service_identity VALUES (1,?)", (uuid4().hex[:12],))
            self.epoch = conn.execute("SELECT epoch FROM service_identity WHERE id=1").fetchone()["epoch"]
            conn.commit()

    @contextmanager
    def connection(self, immediate=False):
        with closing(sqlite3.connect(self.database, timeout=15)) as conn:
            conn.row_factory = sqlite3.Row
            conn.execute("PRAGMA foreign_keys = ON")
            with conn:
                if immediate:
                    conn.execute("BEGIN IMMEDIATE")
                yield conn

    def health(self):
        return {"status": "ok", "api_version": "1", "service_version": VERSION, "server_time": timestamp(),
                "time_zone": "Asia/Shanghai", "refresh": self.refresh_status(None, allow_empty=True),
                "capabilities": ["lectures", "history", "pending", "sync", "refresh", "files", "inbox", "notifications"]}

    def settings(self):
        with self.connection() as conn:
            row = conn.execute("SELECT * FROM refresh_settings WHERE id=1").fetchone()
        return {"weekday": row["weekday"], "time": row["time"], "enabled": bool(row["enabled"]),
                "time_zone": "Asia/Shanghai", "revision": row["revision"]}

    def update_settings(self, config, etag):
        if hasattr(config, "model_dump"):
            config = config.model_dump()
        weekday, clock, enabled = config["weekday"], config["time"], config["enabled"]
        if isinstance(clock, time):
            if clock.tzinfo or clock.second or clock.microsecond:
                raise ValueError("Use Beijing time HH:MM")
            clock = clock.strftime("%H:%M")
        if not isinstance(weekday, int) or not 0 <= weekday <= 6 or not re.fullmatch(r"(?:[01]\d|2[0-3]):[0-5]\d", clock):
            raise ValueError("Use weekday 0–6 (Monday–Sunday) and HH:MM")
        if not isinstance(enabled, bool) or config.get("time_zone", "Asia/Shanghai") != "Asia/Shanghai":
            raise ValueError("Invalid refresh settings")
        try:
            prior = int(str(etag).strip('"'))
        except ValueError as error:
            raise ServiceConflict("Refresh settings need the current revision") from error
        with self.connection(immediate=True) as conn:
            changed = conn.execute(
                "UPDATE refresh_settings SET weekday=?,time=?,enabled=?,revision=revision+1,updated_at=? WHERE id=1 AND revision=?",
                (weekday, clock, enabled, timestamp(), prior),
            ).rowcount
            if not changed:
                raise ServiceConflict("Refresh settings changed; reload before editing")
        return self.settings()

    def _current(self):
        with self.connection() as conn:
            rows = conn.execute("SELECT payload,last_verified_at FROM authoritatives").fetchall()
        return [{**visible(json.loads(row["payload"])), "last_verified_at": row["last_verified_at"]} for row in rows]

    def lectures(self, window="next_week", from_date=None, to_date=None, limit=50, cursor=None, **kwargs):
        window = window or "next_week"
        today = now_china().date()
        monday = today - timedelta(days=today.weekday())
        available = {
            "this_week": (monday, monday + timedelta(days=7)),
            "next_week": (monday + timedelta(days=7), monday + timedelta(days=14)),
            "future30": (today, today + timedelta(days=30)),
            "future_30": (today, today + timedelta(days=30)),
        }
        names = {"next": "next_week", "week": "this_week", "future": "future30"}
        window = names.get(window, window)
        if from_date or to_date:
            if not from_date or not to_date:
                raise ValueError("Both date boundaries are required")
            start, end = (value if isinstance(value, date) else date.fromisoformat(value) for value in (from_date, to_date))
        elif window in available:
            start, end = available[window]
        else:
            raise ValueError("Unknown lecture window")
        if not start < end or (end - start).days > 366:
            raise ValueError("Invalid window")
        rows = [row for row in self._current() if start.isoformat() <= row["activity_date"] < end.isoformat()]
        rows.sort(key=lambda row: (row["activity_date"], row.get("start_time") or "99:99", row["lecture_id"]))
        prefix = f"l{start:%Y%m%d}{end:%Y%m%d}"
        return {**list_slice(rows, decode_cursor(cursor, prefix), limit, prefix),
                "from": start.isoformat(), "to_exclusive": end.isoformat(), "time_zone": "Asia/Shanghai",
                "refresh": self.refresh_status(None, allow_empty=True)}

    def lecture(self, lecture_id):
        with self.connection() as conn:
            row = conn.execute("SELECT payload,last_verified_at FROM authoritatives WHERE lecture_id=?", (lecture_id,)).fetchone()
        if row is None:
            raise ServiceMissing("Lecture not found")
        return {**visible(json.loads(row["payload"])), "last_verified_at": row["last_verified_at"]}

    def evidence_content(self, evidence_id):
        if not re.fullmatch(r"[a-f0-9]{64}", evidence_id):
            raise ServiceMissing("Evidence not found")
        with self.connection() as conn:
            record = conn.execute("""
                SELECT r.snapshot_path, json_extract(d.value,'$.path') AS evidence_path
                FROM observations o JOIN runs r ON r.run_id=o.run_id,
                     json_each(o.payload, '$.documents') d
                WHERE json_extract(d.value,'$.sha256')=? AND r.snapshot_path IS NOT NULL
                ORDER BY r.rowid DESC LIMIT 1
            """, (evidence_id,)).fetchone()
        if not record:
            raise ServiceMissing("Evidence not found")
        file = Path(record["snapshot_path"]).parent / "evidence" / Path(record["evidence_path"]).name
        mime = {".png": "image/png", ".jpg": "image/jpeg"}.get(file.suffix)
        if file.stem != evidence_id or not mime:
            raise ServiceMissing("Use the original announcement for text evidence")
        try:
            handle = file.open("rb")
            content = handle.read(5 * collect.LIMIT + 1)
            if len(content) > 5 * collect.LIMIT or sha256(content).hexdigest() != evidence_id:
                handle.close()
                raise ServiceMissing("Archived evidence failed its integrity check")
            handle.seek(0)
        except OSError as exc:
            raise ServiceMissing("Archived evidence is unavailable") from exc
        return {"sha256": evidence_id, "size": len(content), "mime": mime, "name": file.name}, handle

    def history(self, q=None, cursor=None, limit=50):
        today = now_china().date().isoformat()
        query = (q or "").strip().casefold()
        rows = [row for row in self._current() if row["activity_date"] < today
                and all(term in " ".join(row.get(key) or "" for key in ("title", "institution", "speaker")).casefold()
                        for term in query.split())]
        rows.sort(key=lambda row: (row["activity_date"], row.get("start_time") or "", row["lecture_id"]), reverse=True)
        return list_slice(rows, decode_cursor(cursor, "h"), limit, "h")

    def pending(self, cursor=None, limit=50):
        with self.connection() as conn:
            items = conn.execute("""
                SELECT payload FROM (
                    SELECT payload,result,ROW_NUMBER() OVER (PARTITION BY lecture_id ORDER BY rowid DESC) AS sequence,
                           rowid AS ordinal
                    FROM observations
                ) WHERE result IN ('candidate','review') AND sequence=1 ORDER BY ordinal DESC
            """).fetchall()
        rows = [visible(json.loads(row["payload"])) for row in items]
        rows = [dict(row, verification="pending") for row in rows if row["scope"] != "outside"]
        return list_slice(rows, decode_cursor(cursor, "p"), limit, "p")

    def revisions(self, lecture_id, cursor=None, limit=50):
        self.lecture(lecture_id)
        with self.connection() as conn:
            rows = conn.execute("SELECT revision,change_kind,payload FROM revisions WHERE lecture_id=? ORDER BY revision DESC",
                                (lecture_id,)).fetchall()
        result = [{"revision": row["revision"], "change_kind": row["change_kind"], "lecture": visible(json.loads(row["payload"]))}
                  for row in rows]
        return list_slice(result, decode_cursor(cursor, "r"), limit, "r")

    def sync(self, cursor=None, limit=100):
        if not cursor or cursor.startswith("full."):
            return self.snapshot(cursor, limit)
        match = re.fullmatch(r"s\.([0-9a-f]{12})\.(\d{1,16})(?:\.(\d{1,16}))?", cursor)
        if not match or match[1] != self.epoch:
            raise ServiceCursorExpired("Server snapshot was rebuilt or the cursor is invalid")
        after = int(match[2])
        if not 1 <= limit <= 200:
            raise ValueError("limit must be 1–200")
        with self.connection() as conn:
            current = conn.execute("SELECT COALESCE(MAX(rowid),0) AS latest FROM revisions").fetchone()["latest"]
            upper = int(match[3]) if match[3] else current
            if after > upper or upper > current:
                raise ServiceCursorExpired("Server snapshot was rebuilt")
            rows = conn.execute("""
                SELECT rowid AS seq,payload,change_kind FROM revisions WHERE rowid>? AND rowid<=? ORDER BY rowid LIMIT ?
            """, (after, upper, limit + 1)).fetchall()
        page = rows[:limit]
        more = len(rows) > limit
        next_cursor = f"s.{self.epoch}.{page[-1]['seq']}.{upper}" if more else f"s.{self.epoch}.{upper}"
        return {"items": [{"kind": "lecture", "action": row["change_kind"], "sequence": row["seq"],
                           "lecture": visible(json.loads(row["payload"]))} for row in page],
                "next_cursor": next_cursor, "has_more": more, "snapshot_id": f"s.{self.epoch}.{upper}",
                "refresh": self.refresh_status(None, allow_empty=True), "server_time": timestamp()}

    def snapshot(self, cursor=None, limit=100):
        if not 1 <= limit <= 200:
            raise ValueError("limit must be 1–200")
        with self.connection() as conn:
            current = conn.execute("SELECT COALESCE(MAX(rowid),0) AS latest FROM revisions").fetchone()["latest"]
            offset = 0
            upper = current
            if cursor:
                match = re.fullmatch(r"full\.([0-9a-f]{12})\.(\d{1,16})\.(\d{1,16})", cursor)
                if not match or match[1] != self.epoch:
                    raise ServiceCursorExpired("Invalid snapshot cursor")
                upper, offset = map(int, match.groups()[1:])
                if upper > current or offset > upper:
                    raise ServiceCursorExpired("Server snapshot was rebuilt")
            rows = conn.execute("""
              SELECT r.rowid AS seq,r.payload FROM revisions r JOIN
                (SELECT lecture_id,MAX(rowid) AS seq FROM revisions WHERE rowid<=? GROUP BY lecture_id) current
              ON r.rowid=current.seq WHERE r.rowid>? ORDER BY r.rowid LIMIT ?
            """, (upper, offset, limit + 1)).fetchall()
        page = rows[:limit]
        more = len(rows) > limit
        return {"items": [{"kind": "lecture", "action": "snapshot", "sequence": row["seq"],
                           "lecture": visible(json.loads(row["payload"]))} for row in page],
                "next_cursor": f"full.{self.epoch}.{upper}.{page[-1]['seq']}" if more else None,
                "sync_cursor": f"s.{self.epoch}.{upper}",
                "has_more": more, "snapshot_id": f"s.{self.epoch}.{upper}", "server_time": timestamp(),
                "refresh": self.refresh_status(None, allow_empty=True)}

    def refresh(self, mode="full", source_ids=None, idempotency_key=None):
        source_ids = sorted(set(source_ids or []))
        if mode not in {"full", "supplement"} or not set(source_ids) <= self.source_ids:
            raise ValueError("Unsupported refresh scope")
        if mode == "full" and source_ids:
            raise ValueError("A full refresh always covers all enabled sources")
        if idempotency_key and not re.fullmatch(r"[\w.:-]{1,128}", idempotency_key):
            raise ValueError("Invalid idempotency key")
        scope = ledger.canonical(source_ids)
        request = ledger.canonical([mode, source_ids])
        reused = False
        with self.connection(immediate=True) as conn:
            prior = conn.execute("SELECT request,run_id FROM refresh_keys WHERE key=?", (idempotency_key,)).fetchone() if idempotency_key else None
            if prior:
                if prior["request"] != request:
                    raise ServiceConflict("Request key already used for a different scope")
                run_id, reused = prior["run_id"], True
            else:
                job = conn.execute("""
                    SELECT run_id FROM refresh_jobs WHERE status IN ('queued','running') AND (mode='full' OR (mode=? AND scope=?))
                    ORDER BY rowid LIMIT 1
                """, (mode, scope)).fetchone()
                if job:
                    run_id, reused = job["run_id"], True
                else:
                    run_id = self._enqueue(conn, "manual", mode, scope)
                if idempotency_key:
                    conn.execute("INSERT INTO refresh_keys VALUES (?,?,?)", (idempotency_key, request, run_id))
        return {**self.refresh_status(run_id), "reused": reused}

    def _enqueue(self, conn, kind, mode, scope, schedule_key=None):
        run_id = uuid4().hex
        conn.execute("""
          INSERT INTO refresh_jobs(run_id,kind,mode,scope,status,requested_at,schedule_key)
          VALUES (?,?,?,?,?,?,?)
        """, (run_id, kind, mode, scope, "queued", timestamp(), schedule_key))
        return run_id

    def refresh_status(self, run_id=None, allow_empty=False):
        with self.connection() as conn:
            if run_id is None:
                row = conn.execute("SELECT * FROM refresh_jobs ORDER BY rowid DESC LIMIT 1").fetchone()
            else:
                row = conn.execute("SELECT * FROM refresh_jobs WHERE run_id=?", (run_id,)).fetchone()
            latest = conn.execute("SELECT import_time,business_date FROM runs ORDER BY rowid DESC LIMIT 1").fetchone()
            last_success = conn.execute("SELECT MAX(ended_at) FROM refresh_jobs WHERE status='success' AND mode='full'").fetchone()[0]
        if row is None:
            if not allow_empty:
                raise ServiceMissing("Refresh run not found")
            return {"status": "no_run", "valid_snapshot_at": latest["import_time"] if latest else None,
                    "last_success_at": last_success}
        result = json.loads(row["result"]) if row["result"] else {}
        return {"refresh_run_id": row["run_id"], "run_id": row["run_id"], "status": row["status"],
                "kind": row["kind"], "mode": row["mode"], "started_at": row["started_at"], "ended_at": row["ended_at"],
                "valid_snapshot_at": latest["import_time"] if latest else None, "last_success_at": last_success,
                "error": row["job_note"], **result}

    def _schedule_one(self, conn, now):
        settings = conn.execute("SELECT * FROM refresh_settings WHERE id=1").fetchone()
        if not settings["enabled"]:
            return
        delta = (now.weekday() - settings["weekday"]) % 7
        previous_due = datetime.combine(now.date() - timedelta(days=delta), time.fromisoformat(settings["time"]), collect.SHANGHAI)
        if previous_due > now:
            previous_due -= timedelta(days=7)
        if previous_due < datetime.fromisoformat(settings["updated_at"]):
            return
        week = previous_due.date() - timedelta(days=previous_due.weekday())
        key = str(week)
        if not conn.execute("SELECT 1 FROM refresh_jobs WHERE schedule_key=?", (key,)).fetchone():
            self._enqueue(conn, "weekly", "full", "[]", key)

    def work_once(self):
        with self.connection(immediate=True) as conn:
            self._schedule_one(conn, now_china())
            if conn.execute("SELECT 1 FROM refresh_jobs WHERE status='running'").fetchone():
                return None
            row = conn.execute("SELECT * FROM refresh_jobs WHERE status='queued' ORDER BY rowid LIMIT 1").fetchone()
            if row is None:
                return None
            run_id = row["run_id"]
            conn.execute("UPDATE refresh_jobs SET status='running',started_at=? WHERE run_id=?", (timestamp(), run_id))
        folder = self.runs_dir / run_id
        output = {}
        error = None
        ledger_run_id = None
        status = "failed"
        try:
            day = now_china().date()
            requested = json.loads(row["scope"])
            if row["mode"] == "supplement" and not requested:
                requested = self._supplementary_scope()
            if row["mode"] == "supplement" and not requested:
                error = "No previously failed source or announced future lecture to recheck"
                status = "partial"
            else:
                collect.run(day, folder, source_ids=requested, events=self.root.parent / "events.json")
                data = json.loads((folder / "snapshot.json").read_bytes())
                states = [source["status"] for source in data["source_runs"]]
                good = sum(state in {"success", "partial", "no_qualifying_within_tested_lists"} for state in states)
                if good:
                    ledger_run_id = ledger.ingest(folder / "snapshot.json", self.database)["run_id"]
                    status = "success" if all(state in {"success", "no_qualifying_within_tested_lists"} for state in states) else "partial"
                output = {"source_status": [{"source_id": item["source_id"], "status": item["status"],
                                              "counts": item["counts"], "failures": len(item["errors"])}
                                             for item in data["source_runs"]],
                          "next_week_count": sum(self._is_next_week(item) for item in self._current() if item["event_status"] != "cancelled"),
                          "duration_seconds": data["seconds"], "ai_calls": data["ai_calls"]}
        except Exception as exc:
            error = f"{type(exc).__name__}: refresh preparation or verification failed"
            (self.runs_dir / f"{run_id}.error.txt").write_text(str(exc), encoding="utf-8")
        with self.connection(immediate=True) as conn:
            conn.execute("""
                UPDATE refresh_jobs SET status=?,ended_at=?,ledger_run_id=?,job_note=?,result=? WHERE run_id=?
            """, (status, timestamp(), ledger_run_id, error, ledger.canonical(output), run_id))
        return self.refresh_status(run_id)

    def _supplementary_scope(self):
        failed = {item["source_id"] for item in self.source_status()["items"]
                   if item["status"] in {"partial", "failed", "needs_authorization_or_manual_evidence"}}
        today = now_china().date()
        active = {item["source_id"] for item in self._current()
                  if today.isoformat() <= item["activity_date"] < (today + timedelta(days=30)).isoformat()}
        return sorted((failed | active) & self.source_ids)

    def recover_interrupted(self):
        with self.connection(immediate=True) as conn:
            conn.execute("""
                UPDATE refresh_jobs SET status='failed',ended_at=?,job_note='Interrupted before clean completion'
                WHERE status='running'
            """, (timestamp(),))

    @staticmethod
    def _is_next_week(item):
        today = now_china().date()
        monday = today + timedelta(days=7 - today.weekday())
        return monday.isoformat() <= item["activity_date"] < (monday + timedelta(days=7)).isoformat()

    def notifications(self, cursor=None, limit=50):
        after = decode_cursor(cursor, "n")
        if not 1 <= limit <= 200:
            raise ValueError("limit must be 1–200")
        with self.connection() as conn:
            rows = conn.execute("""
                SELECT rowid AS seq,run_id,status,ended_at,result FROM refresh_jobs
                WHERE kind='weekly' AND status IN ('success','partial','failed') AND rowid>?
                ORDER BY rowid LIMIT ?
            """, (after, limit + 1)).fetchall()
        page = rows[:limit]
        return {"items": [{"refresh_run_id": item["run_id"], "status": item["status"], "created_at": item["ended_at"],
                           "next_week_count": json.loads(item["result"] or "{}").get("next_week_count")} for item in page],
                "next_cursor": f"n.{page[-1]['seq'] if page else after}", "has_more": len(rows) > limit, "server_time": timestamp()}

    def source_status(self):
        registry = json.loads(collect.SOURCE_FILE.read_bytes())
        by_id = {}
        with self.connection() as conn:
            for job in conn.execute("""
                SELECT source_status FROM (
                  SELECT source_status, import_time AS instant, 0 AS priority, rowid AS ordinal FROM runs
                  UNION ALL
                  SELECT json_extract(result,'$.source_status'), ended_at,1,rowid FROM refresh_jobs
                    WHERE result IS NOT NULL AND json_type(result,'$.source_status')='array'
                ) ORDER BY instant DESC, priority DESC, ordinal DESC
            """):
                for row in json.loads(job["source_status"]):
                    by_id.setdefault(row["source_id"], row)
                if len(by_id) == len(registry):
                    break
        return {"items": [{"source_id": source["id"], "name": source["name"], "institution": source["institution"],
                           "url": source["url"], "status": by_id.get(source["id"], {}).get("status", "untried"),
                           "counts": by_id.get(source["id"], {}).get("counts", {}),
                           "failures": by_id.get(source["id"], {}).get("failures", len(by_id.get(source["id"], {}).get("errors", [])))}
                          for source in registry]}

    def backup_status(self):
        directory = self.root / "Backups" / "manifests"
        verified = sorted(directory.glob("*.verified.json"), key=lambda path: path.stat().st_mtime, reverse=True) if directory.is_dir() else []
        manifests = ([path for path in directory.glob("*.json")
                      if not path.name.endswith((".verified.json", ".objects-verified.json"))] if directory.is_dir() else [])
        latest = max(manifests, key=lambda path: path.stat().st_mtime, default=None)
        data = json.loads(latest.read_bytes()) if latest else {}
        return {"status": "ready" if latest else "no_backup", "created_at": data.get("created_at"),
                "backup_id": data.get("backup_id"), "verified_restores": len(verified),
                "missing_evidence_count": len(data.get("missing_evidence_runs", [])),
                "objects": len(data.get("objects", {}))}
