"""Local Files catalog and pending announcement inbox.

Originals remain in the real directories. SQLite holds the catalog and associations.
Only text formats in TEXT_TYPES are read for search.
"""

import base64
from collections import Counter
from contextlib import closing, contextmanager
from datetime import datetime, timezone
from hashlib import sha256
import json
import os
from pathlib import Path, PurePosixPath
import re
import sqlite3
import stat
from tempfile import NamedTemporaryFile
from urllib.parse import urlsplit
from uuid import uuid4


CHUNK_SIZE = 256 * 1024
TEXT_LIMIT = 256 * 1024
STAGING = ".lecture-radar-upload"
INBOX_ARCHIVE = ".lecture-radar-intake"
LOCAL_INBOX_PRINCIPAL = "__workstation_inbox__"
TEXT_TYPES = {
    ".md": "text/markdown",
    ".txt": "text/plain",
    ".csv": "text/csv",
    ".tsv": "text/tab-separated-values",
}
MIME_TYPES = {
    **TEXT_TYPES,
    ".pdf": "application/pdf",
    ".docx": "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
    ".pptx": "application/vnd.openxmlformats-officedocument.presentationml.presentation",
    ".xlsx": "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
    ".jpg": "image/jpeg",
    ".jpeg": "image/jpeg",
    ".png": "image/png",
    ".webp": "image/webp",
    ".gif": "image/gif",
}
WINDOWS_NAME = re.compile(r'[<>:"/\\|?*\x00-\x1f]|^(con|prn|aux|nul|com[0-9¹²³]|lpt[0-9¹²³])(?:\.|$)', re.I)
SCHEMA = """
CREATE TABLE IF NOT EXISTS library_entries (
    file_id TEXT PRIMARY KEY,
    relative_path TEXT NOT NULL,
    path_key TEXT NOT NULL,
    name TEXT NOT NULL,
    name_key TEXT NOT NULL,
    parent_id TEXT REFERENCES library_entries(file_id),
    kind TEXT NOT NULL CHECK (kind IN ('directory','file')),
    mime TEXT,
    size INTEGER,
    modified_at TEXT NOT NULL,
    version INTEGER NOT NULL CHECK (version > 0),
    sha256 TEXT,
    search_text TEXT,
    device TEXT NOT NULL,
    inode TEXT NOT NULL,
    mtime_ns INTEGER NOT NULL,
    available INTEGER NOT NULL CHECK (available IN (0,1))
);
CREATE UNIQUE INDEX IF NOT EXISTS library_active_path ON library_entries(path_key) WHERE available = 1;
CREATE INDEX IF NOT EXISTS library_parent_order ON library_entries(parent_id,available,kind,name_key,file_id);
CREATE TABLE IF NOT EXISTS library_links (
    file_id TEXT NOT NULL REFERENCES library_entries(file_id),
    lecture_id TEXT NOT NULL,
    PRIMARY KEY (file_id,lecture_id)
);
CREATE TABLE IF NOT EXISTS library_inbox (
    inbox_id TEXT PRIMARY KEY,
    status TEXT NOT NULL CHECK (status IN ('pending','reviewed','closed')),
    principal_id TEXT,
    idempotency_key TEXT,
    request_sha256 TEXT NOT NULL,
    source_url TEXT,
    text TEXT,
    source_note TEXT,
    filename TEXT,
    stored_name TEXT,
    sha256 TEXT,
    size INTEGER,
    created_at TEXT NOT NULL,
    UNIQUE (principal_id,idempotency_key)
);
CREATE INDEX IF NOT EXISTS library_inbox_order ON library_inbox(status,created_at,inbox_id);
"""


class FileLibraryError(ValueError):
    """Invalid library operation."""


class FileMissing(FileLibraryError):
    """A file or reference is unavailable."""


class FileConflict(FileLibraryError):
    """The item changed, conflicts with another entry, or could not be published safely."""


class UnsafePath(FileConflict):
    """The filesystem entry must not appear in the active library."""


def _now():
    return datetime.now(timezone.utc).isoformat(timespec="seconds")


def _filename(value):
    if (not isinstance(value, str) or not value or len(value) > 150 or value != value.strip()
            or value.endswith(".") or WINDOWS_NAME.search(value) or value.casefold() == STAGING):
        raise FileLibraryError("Invalid file or directory name")
    return value


def _unlinked_stat(path):
    info = path.lstat()
    if stat.S_ISLNK(info.st_mode) or getattr(info, "st_file_attributes", 0) & stat.FILE_ATTRIBUTE_REPARSE_POINT:
        raise UnsafePath("Links and reparse points are unavailable")
    return info


def _check_path(path):
    parts = path.parts
    current = Path(parts[0])
    for part in parts[1:-1]:
        current /= part
        if not stat.S_ISDIR(_unlinked_stat(current).st_mode):
            raise FileConflict("A parent path is not a directory")
    return _unlinked_stat(path)


def _prepare_directory(path):
    absolute = Path(os.path.abspath(path))
    if os.path.normcase(str(absolute.resolve())) != os.path.normcase(str(absolute)):
        raise FileConflict("The library root cannot be a link")
    absolute.mkdir(parents=True, exist_ok=True)
    if not stat.S_ISDIR(_check_path(absolute).st_mode):
        raise FileConflict("The library root must be a directory")
    return absolute


def _fingerprint(info):
    return info.st_dev, info.st_ino, info.st_size, info.st_mtime_ns


def _binary(path):
    before = _check_path(path)
    if not stat.S_ISREG(before.st_mode) or before.st_nlink != 1:
        raise UnsafePath("Only regular files with a single link can be read")
    flags = os.O_RDONLY | getattr(os, "O_BINARY", 0) | getattr(os, "O_NOFOLLOW", 0) | getattr(os, "O_NONBLOCK", 0)
    descriptor = os.open(path, flags)
    fp = os.fdopen(descriptor, "rb")
    try:
        actual = os.fstat(fp.fileno())
        if not stat.S_ISREG(actual.st_mode) or actual.st_nlink != 1 or _fingerprint(actual) != _fingerprint(before):
            raise FileConflict("File changed while it was being opened")
        if _fingerprint(_check_path(path)) != _fingerprint(actual):
            raise FileConflict("File path changed while it was being opened")
        return fp, actual
    except BaseException:
        fp.close()
        raise


def _facts(path, relative, info):
    folder = stat.S_ISDIR(info.st_mode)
    if not folder and not stat.S_ISREG(info.st_mode):
        raise UnsafePath("Unsupported filesystem entry")
    suffix = path.suffix.lower()
    digest = None
    fulltext = None
    if not folder:
        fp, opened = _binary(path)
        with fp:
            measure = sha256()
            buffer = bytearray() if suffix in TEXT_TYPES and opened.st_size <= TEXT_LIMIT else None
            for block in iter(lambda: fp.read(CHUNK_SIZE), b""):
                measure.update(block)
                if buffer is not None:
                    buffer.extend(block)
                    if len(buffer) > TEXT_LIMIT:
                        buffer = None
            if _fingerprint(opened) != _fingerprint(os.fstat(fp.fileno())):
                raise FileConflict("File changed during index")
            if _fingerprint(opened) != _fingerprint(_check_path(path)):
                raise FileConflict("File path changed during index")
            digest = measure.hexdigest()
            info = opened
            if buffer is not None:
                try:
                    fulltext = buffer.decode("utf-8-sig").casefold()
                except UnicodeError:
                    pass
    return {
        "relative_path": relative, "path_key": relative.casefold(),
        "name": path.name, "name_key": path.name.casefold(),
        "kind": "directory" if folder else "file",
        "mime": None if folder else MIME_TYPES.get(suffix, "application/octet-stream"),
        "size": None if folder else info.st_size,
        "modified_at": datetime.fromtimestamp(info.st_mtime, timezone.utc).isoformat(timespec="seconds"),
        "sha256": digest, "search_text": fulltext, "device": str(info.st_dev),
        "inode": str(info.st_ino), "mtime_ns": info.st_mtime_ns,
    }


def _path_of(root, relative):
    tokens = PurePosixPath(relative).parts
    if relative != PurePosixPath(*tokens).as_posix() or not tokens:
        raise FileConflict("Invalid catalog path")
    return root.joinpath(*map(_filename, tokens))


def _active(db, file_id, kind=None):
    row = db.execute("SELECT * FROM library_entries WHERE file_id=? AND available=1", (file_id,)).fetchone()
    if not row or (kind and row["kind"] != kind):
        raise FileMissing("File or directory is unavailable")
    return row


def _identity(row):
    if not int(row["inode"]):
        return None
    return row["kind"], str(row["device"]), str(row["inode"]), row["sha256"]


def _dto(db, row):
    links = db.execute("SELECT lecture_id FROM library_links WHERE file_id=? ORDER BY lecture_id", (row["file_id"],))
    return {
        **{key: row[key] for key in ("file_id", "parent_id", "name", "kind", "mime", "size",
                                     "modified_at", "version", "sha256", "relative_path")},
        "text_searchable": row["search_text"] is not None,
        "lecture_ids": [link[0] for link in links],
    }


def _entry(db, found, previous, parent_id):
    changed = previous and any(previous[key] != found[key] for key in ("relative_path", "sha256"))
    row = {
        **found,
        "file_id": previous["file_id"] if previous else uuid4().hex,
        "parent_id": parent_id,
        "version": previous["version"] + int(bool(changed)) if previous else 1,
        "available": 1,
    }
    keys = list(row)
    db.execute(
        f"INSERT INTO library_entries ({','.join(keys)}) VALUES ({','.join(':'+key for key in keys)}) "
        f"ON CONFLICT(file_id) DO UPDATE SET {','.join(f'{key}=excluded.{key}' for key in keys if key != 'file_id')}",
        row,
    )
    return row


def _decode_cursor(value):
    try:
        if not isinstance(value, str) or not value or len(value) > 2048:
            raise ValueError
        return json.loads(base64.urlsafe_b64decode(value + "=" * (-len(value) % 4)))
    except (ValueError, TypeError, UnicodeError) as exc:
        raise FileLibraryError("Invalid file cursor") from exc


def _encode_cursor(data):
    return base64.urlsafe_b64encode(json.dumps(data, ensure_ascii=False).encode()).decode().rstrip("=")


def _cursor(value, query):
    data = _decode_cursor(value)
    if (not isinstance(data, list) or len(data) != 4 or data[0] != query
            or data[1] not in ("file", "directory") or not isinstance(data[2], str)
            or len(data[2]) > 400 or not isinstance(data[3], str) or not re.fullmatch(r"[0-9a-f]{32}", data[3])):
        raise FileLibraryError("Invalid file cursor")
    return data[1:]


def _publish(temp, destination):
    before = _check_path(destination.parent)
    if not stat.S_ISDIR(before.st_mode):
        raise FileConflict("The destination is not a directory")
    try:
        os.link(temp, destination, follow_symlinks=False)
    except FileExistsError:
        raise
    except OSError as exc:
        raise FileConflict("The file could not be published without overwriting") from exc
    after = _check_path(destination.parent)
    if (before.st_dev, before.st_ino) != (after.st_dev, after.st_ino):
        raise FileConflict("The destination directory changed during upload")
    temp.unlink()


class FileLibrary:
    def __init__(self, database, files_root, inbox_root, *, max_upload_bytes=64 * 1024 * 1024):
        self.database, files_path, inbox_path = map(lambda path: Path(os.path.abspath(path)),
                                                    (database, files_root, inbox_root))
        if files_path.is_relative_to(inbox_path) or inbox_path.is_relative_to(files_path):
            raise FileLibraryError("Files and Inbox must be separate directories")
        if self.database.is_relative_to(files_path) or self.database.is_relative_to(inbox_path):
            raise FileLibraryError("The catalog database must be outside the user file roots")
        if not isinstance(max_upload_bytes, int) or max_upload_bytes < 1:
            raise FileLibraryError("Invalid upload size limit")
        self.max_upload_bytes = max_upload_bytes
        self.files_root = _prepare_directory(files_path)
        self.inbox_root = _prepare_directory(inbox_path)
        with self._connect() as db:
            db.executescript(SCHEMA)

    @contextmanager
    def _connect(self, *, write=False):
        with closing(sqlite3.connect(self.database, timeout=15)) as db:
            db.row_factory = sqlite3.Row
            db.execute("PRAGMA foreign_keys=ON")
            with db:
                if write:
                    db.execute("BEGIN IMMEDIATE")
                yield db

    def scan(self):
        """Discover existing real files, preserve links, and record skipped paths."""
        findings = {}
        errors = []
        blocked = set()
        collisions = set()
        unsafe = set()

        def scan_directory(folder, relative):
            if relative.count("/") > 63:
                blocked.add(relative.casefold())
                errors.append({"path": relative, "reason": "directory_depth_limit"})
                return
            try:
                if not stat.S_ISDIR(_check_path(folder).st_mode):
                    raise FileConflict("Expected a real directory")
                paths = sorted(folder.iterdir(), key=lambda path: path.name.casefold())
            except (OSError, FileConflict):
                blocked.add(relative.casefold())
                errors.append({"path": relative, "reason": "directory_unavailable"})
                return
            for path in paths:
                child = f"{relative}/{path.name}" if relative else path.name
                if not relative and path.name.casefold() == STAGING:
                    continue
                key = child.casefold()
                try:
                    _filename(path.name)
                    info = _check_path(path)
                    if key in findings or key in collisions:
                        collisions.add(key)
                        errors.append({"path": child, "reason": "case_collision"})
                        continue
                    findings[key] = _facts(path, child, info)
                    if stat.S_ISDIR(info.st_mode):
                        scan_directory(path, child)
                except UnsafePath:
                    unsafe.add(key)
                    errors.append({"path": child, "reason": "link_or_unsupported_type"})
                except (OSError, FileLibraryError):
                    blocked.add(key)
                    errors.append({"path": child, "reason": "invalid_or_unavailable"})

        with self._connect(write=True) as db:
            scan_directory(self.files_root, "")
            for key in list(findings):
                if any(key == item or key.startswith(item + "/") for item in collisions | unsafe):
                    findings.pop(key)
            previous = list(db.execute("SELECT * FROM library_entries WHERE available=1 ORDER BY rowid"))
            archived = list(db.execute("SELECT * FROM library_entries WHERE available=0 ORDER BY rowid DESC"))
            fingerprint_counts = Counter(map(_identity, findings.values()))
            old_fingerprints = Counter(map(_identity, previous))
            by_fingerprint = {_identity(row): row for row in previous}
            by_path = {(row["path_key"], row["kind"]): row for row in reversed(archived)}
            by_path.update({(row["path_key"], row["kind"]): row for row in previous})
            matches = {}
            used = set()
            for key, found in findings.items():
                identity = _identity(found)
                if identity and old_fingerprints[identity] == fingerprint_counts[identity] == 1:
                    match = by_fingerprint[identity]
                    if match["path_key"] != key and any(
                            not item or match["path_key"] == item or match["path_key"].startswith(item + "/")
                            for item in blocked):
                        continue
                    matches[key] = match
                    used.add(match["file_id"])
            for key, found in findings.items():
                match = by_path.get((key, found["kind"]))
                if key not in matches and match and match["file_id"] not in used:
                    matches[key] = match
                    used.add(match["file_id"])
            missing = 0
            for row in previous:
                key = row["path_key"]
                if row["file_id"] not in used and any(
                        not item or key == item or key.startswith(item + "/") for item in blocked):
                    continue
                if row["file_id"] not in used:
                    missing += 1
                db.execute("UPDATE library_entries SET available=0 WHERE file_id=?", (row["file_id"],))
            id_by_path = {}
            for key, found in sorted(findings.items(), key=lambda item: item[0].count("/")):
                parent = id_by_path.get(key.rpartition("/")[0])
                entry = _entry(db, found, matches.get(key), parent)
                id_by_path[key] = entry["file_id"]
        return {
            "files": sum(row["kind"] == "file" for row in findings.values()),
            "directories": sum(row["kind"] == "directory" for row in findings.values()),
            "missing": missing, "errors": errors,
        }

    def browse(self, parent_id=None, q=None, cursor=None, limit=50, lecture_id=None):
        if not isinstance(limit, int) or not 1 <= limit <= 100:
            raise FileLibraryError("Invalid page limit")
        if q is not None and (not isinstance(q, str) or len(q) > 200):
            raise FileLibraryError("Invalid search query")
        query = q.strip().casefold() if q else ""
        signature = sha256(json.dumps([parent_id, query, lecture_id]).encode()).hexdigest()[:16]
        filters = ["available=1"]
        values = []
        with self._connect() as db:
            if parent_id is not None:
                _active(db, parent_id, "directory")
            if lecture_id is not None:
                if not db.execute("SELECT 1 FROM authoritatives WHERE lecture_id=?", (lecture_id,)).fetchone():
                    raise FileMissing("Lecture is unavailable")
                filters.append("EXISTS (SELECT 1 FROM library_links WHERE library_links.file_id=library_entries.file_id AND lecture_id=?)")
                values.append(lecture_id)
            if query:
                filters.append("(instr(name_key,?)>0 OR instr(search_text,?)>0)")
                values.extend((query, query))
            elif lecture_id is None or parent_id is not None:
                filters.append("parent_id IS ?")
                values.append(parent_id)
            if cursor is not None:
                filters.append("(kind,name_key,file_id)>(?,?,?)")
                values.extend(_cursor(cursor, signature))
            rows = db.execute("SELECT * FROM library_entries WHERE " + " AND ".join(filters)
                              + " ORDER BY kind,name_key,file_id LIMIT ?", [*values, limit + 1]).fetchall()
            more = len(rows) > limit
            items = rows[:limit]
            next_cursor = None
            if more:
                last = items[-1]
                data = [signature, last["kind"], last["name_key"], last["file_id"]]
                next_cursor = _encode_cursor(data)
            return {"items": [_dto(db, row) for row in items], "next_cursor": next_cursor, "has_more": more}

    def get(self, file_id):
        with self._connect() as db:
            return _dto(db, _active(db, file_id))

    def open_content(self, file_id):
        with self._connect() as db:
            row = _active(db, file_id, "file")
            metadata = _dto(db, row)
            path = _path_of(self.files_root, row["relative_path"])
            try:
                fp, info = _binary(path)
            except FileNotFoundError as exc:
                raise FileMissing("File was moved or removed") from exc
            if _fingerprint(info) != (int(row["device"]), int(row["inode"]), row["size"], row["mtime_ns"]):
                fp.close()
                raise FileConflict("The file changed. Refresh its index before downloading")
            return metadata, fp

    def associate(self, file_id, lecture_id, *, linked=True):
        with self._connect(write=True) as db:
            row = _active(db, file_id, "file")
            table = db.execute("SELECT 1 FROM sqlite_master WHERE type='table' AND name='authoritatives'").fetchone()
            if not table or not db.execute("SELECT 1 FROM authoritatives WHERE lecture_id=?", (lecture_id,)).fetchone():
                raise FileMissing("Lecture is unavailable")
            if linked:
                db.execute("INSERT OR IGNORE INTO library_links VALUES (?,?)", (file_id, lecture_id))
            else:
                db.execute("DELETE FROM library_links WHERE file_id=? AND lecture_id=?", (file_id, lecture_id))
            return _dto(db, row)

    @contextmanager
    def _stage(self, root, stream):
        stage = _prepare_directory(root / STAGING)
        with NamedTemporaryFile(dir=stage, suffix=".part", delete=False) as fp:
            path = Path(fp.name)
            digest = sha256()
            size = 0
            try:
                if not stat.S_ISDIR(_check_path(stage).st_mode):
                    raise FileConflict("Upload staging directory is unavailable")
                for block in iter(lambda: stream.read(CHUNK_SIZE), b""):
                    if not isinstance(block, bytes):
                        raise FileLibraryError("Upload stream must contain bytes")
                    size += len(block)
                    if size > self.max_upload_bytes:
                        raise FileLibraryError("Upload exceeds the size limit")
                    fp.write(block)
                    digest.update(block)
                fp.flush()
                os.fsync(fp.fileno())
                fp.close()
                yield path, digest.hexdigest(), size
            finally:
                fp.close()
                path.unlink(missing_ok=True)

    def upload(self, stream, filename, parent_id=None):
        filename = _filename(filename)
        suffix = Path(filename).suffix.lower()
        if suffix not in MIME_TYPES:
            raise FileLibraryError("This upload type is unsupported")
        with self._stage(self.files_root, stream) as (temp, digest, size), self._connect(write=True) as db:
            parent = _active(db, parent_id, "directory") if parent_id is not None else None
            folder = _path_of(self.files_root, parent["relative_path"]) if parent else self.files_root
            if not stat.S_ISDIR(_check_path(folder).st_mode):
                raise FileConflict("The destination directory is unavailable")
            existing_paths = {path.name.casefold(): path for path in folder.iterdir()}
            for number in range(1, 1001):
                if number == 1:
                    name = filename
                else:
                    appendix = f" ({number})" + Path(filename).suffix
                    name = Path(filename).stem[:150 - len(appendix)] + appendix
                destination = folder / name
                current = existing_paths.get(name.casefold())
                if current is not None:
                    try:
                        info = _check_path(current)
                        if not stat.S_ISREG(info.st_mode) or info.st_size != size:
                            continue
                        facts = _facts(current, current.relative_to(self.files_root).as_posix(), info)
                    except (OSError, FileConflict):
                        continue
                    if facts["sha256"] == digest:
                        return self._register_upload(db, facts, parent_id)
                    continue
                try:
                    _publish(temp, destination)
                except FileExistsError:
                    continue
                facts = _facts(destination, destination.relative_to(self.files_root).as_posix(), _check_path(destination))
                if facts["sha256"] != digest:
                    raise FileConflict("The uploaded file changed before indexing")
                return self._register_upload(db, facts, parent_id)
            raise FileConflict("No available name for this file")

    @staticmethod
    def _register_upload(db, facts, parent_id):
        previous = db.execute("SELECT * FROM library_entries WHERE path_key=? AND available=1",
                              (facts["path_key"],)).fetchone()
        if previous and previous["kind"] != "file":
            db.execute("UPDATE library_entries SET available=0 WHERE file_id=?", (previous["file_id"],))
            previous = None
        return _dto(db, _entry(db, facts, previous, parent_id))

    def submit_inbox(self, *, source_url=None, stream=None, filename=None, text=None, source_note=None,
                     principal_id=None, idempotency_key=None):
        limits = ((source_url, 4096), (text, 32_000), (source_note, 4000), (principal_id, 160), (idempotency_key, 160))
        if any(value is not None and (not isinstance(value, str) or not value.strip() or len(value) > limit)
               for value, limit in limits):
            raise FileLibraryError("Invalid announcement details")
        if source_url:
            try:
                parsed = urlsplit(source_url)
                valid = (parsed.scheme in ("https", "http") and parsed.hostname and not parsed.username
                         and not parsed.password and not any(ch.isspace() for ch in source_url))
            except ValueError:
                valid = False
            if not valid:
                raise FileLibraryError("Invalid announcement link")
        if stream is None and not (source_url or text):
            raise FileLibraryError("Share a link, text, or supported attachment")
        if idempotency_key is not None and principal_id is None:
            raise FileLibraryError("A request key requires a recorded device identity")
        if stream is None:
            if filename is not None:
                raise FileLibraryError("Attachment name supplied without content")
            return self._intake(source_url, text, source_note, principal_id, idempotency_key, None, None)
        filename = _filename(filename)
        if Path(filename).suffix.lower() not in MIME_TYPES:
            raise FileLibraryError("This attachment type is unsupported")
        with self._stage(self.inbox_root, stream) as staged:
            return self._intake(source_url, text, source_note, principal_id, idempotency_key, filename, staged)

    def _intake(self, source_url, text, source_note, principal_id, idempotency_key, filename, staged):
        temp, digest, size = staged or (None, None, None)
        request_sha = sha256(json.dumps([source_url, text, source_note, filename, digest]).encode()).hexdigest()
        with self._connect(write=True) as db:
            if idempotency_key is not None:
                old = db.execute("SELECT * FROM library_inbox WHERE principal_id=? AND idempotency_key=?",
                                 (principal_id, idempotency_key)).fetchone()
                if old:
                    if old["request_sha256"] != request_sha:
                        raise FileConflict("This request key was already used with different content")
                    return self._inbox_dto(old)
            inbox_id = uuid4().hex
            stored_name = None
            if temp:
                archive = _prepare_directory(self.inbox_root / INBOX_ARCHIVE)
                generated = f"{inbox_id}{Path(filename).suffix.lower()}"
                stored_name = f"{INBOX_ARCHIVE}/{generated}"
                try:
                    _publish(temp, archive / generated)
                except FileExistsError as exc:
                    raise FileConflict("The attachment could not be published without overwriting") from exc
            db.execute("INSERT INTO library_inbox VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                       (inbox_id, "pending", principal_id, idempotency_key, request_sha, source_url, text,
                        source_note, filename, stored_name, digest, size, _now()))
            return self._inbox_dto(db.execute("SELECT * FROM library_inbox WHERE inbox_id=?", (inbox_id,)).fetchone())

    @staticmethod
    def _inbox_dto(row):
        return {key: row[key] for key in ("inbox_id", "status", "source_url", "text", "source_note", "filename",
                                           "sha256", "size", "created_at")}

    def inbox_status(self, inbox_id, *, principal_id=None):
        statement = "SELECT * FROM library_inbox WHERE inbox_id=?"
        values = [inbox_id]
        if principal_id is not None:
            statement += " AND principal_id=?"
            values.append(principal_id)
        with self._connect() as db:
            row = db.execute(statement, values).fetchone()
            if not row:
                raise FileMissing("Announcement intake is unavailable")
            return self._inbox_dto(row)

    def list_inbox(self, limit=50, cursor=None):
        """List pending announcements for workstation management."""
        if not isinstance(limit, int) or not 1 <= limit <= 100:
            raise FileLibraryError("Invalid page limit")
        where = "status='pending'"
        values = []
        if cursor is not None:
            data = _decode_cursor(cursor)
            if (not isinstance(data, list) or len(data) != 3 or data[0] != "inbox"
                    or not isinstance(data[1], str) or not isinstance(data[2], str)
                    or not re.fullmatch(r"\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}\+00:00", data[1])
                    or not re.fullmatch(r"[0-9a-f]{32}", data[2])):
                raise FileLibraryError("Invalid Inbox cursor")
            where += " AND (created_at,inbox_id)<(?,?)"
            values.extend(data[1:])
        with self._connect() as db:
            rows = db.execute("SELECT * FROM library_inbox WHERE " + where
                              + " ORDER BY created_at DESC,inbox_id DESC LIMIT ?", [*values, limit + 1]).fetchall()
        items = rows[:limit]
        more = len(rows) > limit
        next_cursor = _encode_cursor(["inbox", items[-1]["created_at"], items[-1]["inbox_id"]]) if more else None
        return {"items": [self._inbox_dto(row) for row in items], "next_cursor": next_cursor, "has_more": more}

    def open_inbox_attachment(self, inbox_id):
        with self._connect() as db:
            row = db.execute("SELECT * FROM library_inbox WHERE inbox_id=? AND stored_name IS NOT NULL", (inbox_id,)).fetchone()
        if not row:
            raise FileMissing("Announcement attachment is unavailable")
        try:
            fp, info = _binary(_path_of(self.inbox_root, row["stored_name"]))
        except OSError as exc:
            raise FileMissing("Announcement attachment is unavailable") from exc
        from hashlib import file_digest
        try:
            if info.st_size != row["size"] or file_digest(fp, sha256).hexdigest() != row["sha256"]:
                raise FileConflict("Announcement attachment changed since upload")
            fp.seek(0)
        except BaseException:
            fp.close()
            raise
        return {"name": row["filename"], "size": row["size"], "sha256": row["sha256"], "mime": "application/octet-stream"}, fp

    def scan_inbox(self):
        """Copy workstation-dropped announcement attachments into the pending intake queue."""
        if not stat.S_ISDIR(_check_path(self.inbox_root).st_mode):
            raise FileConflict("The Inbox is unavailable")
        with self._connect() as db:
            ignored = {row[0].casefold() for row in db.execute(
                "SELECT stored_name FROM library_inbox WHERE stored_name IS NOT NULL"
            )}
        ignored.update({STAGING, INBOX_ARCHIVE})
        items, errors = [], []
        for path in sorted(self.inbox_root.iterdir(), key=lambda item: item.name.casefold()):
            if path.name.casefold() in ignored:
                continue
            try:
                if stat.S_ISDIR(_check_path(path).st_mode):
                    continue
                filename = _filename(path.name)
                if path.suffix.lower() not in MIME_TYPES:
                    raise FileLibraryError("This attachment type is unsupported")
                fp, original = _binary(path)
                with fp, self._stage(self.inbox_root, fp) as staged:
                    after = _fingerprint(os.fstat(fp.fileno()))
                    if after != _fingerprint(original) or after != _fingerprint(_check_path(path)):
                        raise FileConflict("The dropped file changed during intake")
                    if staged[2] != original.st_size:
                        raise FileConflict("The dropped file length is inconsistent")
                    key = sha256(json.dumps([filename, staged[1]]).encode()).hexdigest()
                    item = self._intake(None, None, "Added from the workstation Inbox", LOCAL_INBOX_PRINCIPAL,
                                        key, filename, staged)
                    items.append(item)
            except (OSError, FileLibraryError):
                errors.append({"path": path.name, "reason": "invalid_or_unavailable"})
        return {"items": items, "errors": errors}
