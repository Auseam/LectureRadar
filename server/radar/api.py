"""Authenticated HTTP routes for the private Lecture Radar service."""

from dataclasses import dataclass
from datetime import date
from hashlib import sha256
from hmac import compare_digest
from http import HTTPStatus
import re
from urllib.parse import quote
from uuid import uuid4

from fastapi import Depends, FastAPI, Header, Query, Request
from fastapi.exceptions import RequestValidationError
from fastapi.security import HTTPAuthorizationCredentials, HTTPBearer
from pydantic import BaseModel, ConfigDict, Field, ValidationError, model_validator
from starlette.background import BackgroundTask
from starlette.concurrency import run_in_threadpool
from starlette.datastructures import MutableHeaders, UploadFile
from starlette.exceptions import HTTPException
from starlette.responses import JSONResponse, StreamingResponse


ANDROID_SCOPES = frozenset({"catalog:read", "files:read", "refresh:write", "inbox:submit"})
MANAGER_SCOPES = ANDROID_SCOPES | {"manage:write"}
API_PREFIX = "/api/v1"
MAX_PAGE_SIZE = 100
JSON_LIMIT = 64 * 1024
DEFAULT_INBOX_LIMIT = 64 * 1024 * 1024
UPLOAD_MIME_TYPES = {"image/jpeg", "image/png", "application/pdf"}
IDEMPOTENCY_PATTERN = r"^[A-Za-z0-9._:-]{8,128}$"
WEEKDAY_TIME_PATTERN = r"^(?:[01][0-9]|2[0-3]):[0-5][0-9]$"


@dataclass(frozen=True)
class ApiCredential:
    principal_id: str
    token_sha256: str
    scopes: frozenset[str]

    @classmethod
    def from_token(cls, principal_id, token, scopes=ANDROID_SCOPES):
        return cls(principal_id, sha256(token.encode("utf-8")).hexdigest(), frozenset(scopes))


class Problem(Exception):
    def __init__(self, status, code, detail=None, *, headers=None):
        self.status = status
        self.code = code
        self.detail = detail
        self.headers = headers or {}


class RequestTooLarge(Exception):
    pass


class RequestLimits:
    def __init__(self, app, inbox_limit):
        self.app = app
        self.inbox_limit = inbox_limit

    async def __call__(self, scope, receive, send):
        if scope["type"] != "http":
            await self.app(scope, receive, send)
            return

        request = Request(scope)
        request_id = uuid4().hex
        scope.setdefault("state", {})["request_id"] = request_id
        media_type = request.headers.get("content-type", "").split(";", 1)[0].lower()
        upload_routes = {f"{API_PREFIX}/inbox", f"{API_PREFIX}/admin/files"}
        is_multipart = scope["path"] in upload_routes and media_type == "multipart/form-data"
        limit = self.inbox_limit + JSON_LIMIT if is_multipart else JSON_LIMIT
        seen = 0

        async def send_with_private_headers(message):
            if message["type"] == "http.response.start":
                headers = MutableHeaders(raw=message["headers"])
                headers["X-Request-ID"] = request_id
                headers["Cache-Control"] = "private, no-store"
                headers["X-Content-Type-Options"] = "nosniff"
            await send(message)

        async def read_limited():
            nonlocal seen
            message = await receive()
            if message["type"] == "http.request":
                seen += len(message.get("body", b""))
                if seen > limit:
                    raise RequestTooLarge()
            return message

        length = request.headers.get("content-length")
        if length is not None and length.isascii() and length.isdecimal() and int(length) > limit:
            await problem_response(request, Problem(413, "REQUEST_TOO_LARGE"))(scope, receive, send_with_private_headers)
            return
        await self.app(scope, read_limited, send_with_private_headers)


class RefreshRequest(BaseModel):
    model_config = ConfigDict(extra="forbid")
    mode: str = Field(default="full", pattern=r"^(?:full|supplement)$")
    source_ids: list[str] = Field(default_factory=list, max_length=100)

    @model_validator(mode="after")
    def validate_source_ids(self):
        if any(not re.fullmatch(r"[A-Za-z0-9_-]{1,128}", value) for value in self.source_ids):
            raise ValueError("Invalid source ID")
        if self.mode == "full" and self.source_ids:
            raise ValueError("A full refresh has no source filter")
        return self


class WeeklySettingsRequest(BaseModel):
    model_config = ConfigDict(extra="forbid")
    weekday: int = Field(ge=1, le=7, strict=True)
    time: str | None = Field(default=None, pattern=WEEKDAY_TIME_PATTERN)
    local_time: str | None = Field(default=None, pattern=WEEKDAY_TIME_PATTERN)
    time_zone: str | None = Field(default=None, pattern=r"^Asia/Shanghai$")
    timezone: str | None = Field(default=None, pattern=r"^Asia/Shanghai$")
    enabled: bool = True

    @model_validator(mode="after")
    def validate_clock(self):
        if self.time is None and self.local_time is None:
            raise ValueError("Missing weekly time")
        if self.time is not None and self.local_time is not None and self.time != self.local_time:
            raise ValueError("Ambiguous weekly time")
        return self

    def for_service(self):
        return {
            "weekday": self.weekday - 1,
            "time": self.time if self.time is not None else self.local_time,
            "time_zone": "Asia/Shanghai",
            "enabled": self.enabled,
        }


class InboxRequest(BaseModel):
    model_config = ConfigDict(extra="forbid")
    kind: str = Field(pattern=r"^(?:url|text)$")
    url: str | None = Field(default=None, min_length=1, max_length=2048, pattern="^https?://")
    text: str | None = Field(default=None, min_length=1, max_length=16000)
    source_note: str | None = Field(default=None, max_length=1000)

    @model_validator(mode="after")
    def validate_content(self):
        is_url = self.kind == "url"
        if (self.url is not None) != is_url or (self.text is not None) == is_url:
            raise ValueError("Supply the content indicated by kind")
        if self.text is not None and not self.text.strip():
            raise ValueError("Text cannot be empty")
        return self


class FileAssociationRequest(BaseModel):
    model_config = ConfigDict(extra="forbid")
    lecture_id: str = Field(min_length=1, max_length=128, pattern=r"^[A-Za-z0-9_-]+$")
    linked: bool = Field(default=True, strict=True)


def problem_response(request, problem):
    result = {
        "type": "about:blank",
        "status": problem.status,
        "title": HTTPStatus(problem.status).phrase,
        "code": problem.code,
        "request_id": getattr(request.state, "request_id", ""),
    }
    if problem.detail is not None:
        result["detail"] = problem.detail
    if problem.code == "SYNC_CURSOR_EXPIRED":
        result["recovery_path"] = f"{API_PREFIX}/sync/snapshot"
    return JSONResponse(result, status_code=problem.status, media_type="application/problem+json", headers=problem.headers)


async def read_json(request, schema):
    media_type = request.headers.get("content-type", "").split(";", 1)[0].lower()
    if media_type != "application/json":
        raise Problem(415, "UNSUPPORTED_MEDIA_TYPE")
    try:
        payload = await request.json()
    except (ValueError, UnicodeError, RecursionError) as exc:
        raise Problem(400, "INVALID_JSON") from exc
    return schema.model_validate(payload)


def idempotency_key(header):
    if header is None or re.fullmatch(IDEMPOTENCY_PATTERN, header) is None:
        raise Problem(400, "INVALID_IDEMPOTENCY_KEY")
    return header


def current_etag(value):
    match = re.fullmatch(r'"([0-9]{1,19})"|([0-9]{1,19})', value or "")
    if match is None:
        raise Problem(400, "INVALID_IF_MATCH")
    return int(match.group(1) or match.group(2))


def files_view(item):
    if item["kind"] == "directory":
        return {"kind": "directory", "directory_id": item["file_id"], "parent_id": item["parent_id"],
                "display_name": item["name"]}
    file_id = item["file_id"]
    version = item["version"]
    return {
        "kind": "file",
        "file_id": file_id,
        "filename": item["name"],
        "parent_id": item["parent_id"],
        "version": version,
        "sha256": item["sha256"],
        "media_type": item["mime"],
        "size_bytes": item["size"],
        "modified_at": item["modified_at"],
        "linked_lecture_ids": item["lecture_ids"],
        "text_index": "indexed" if item["text_searchable"] else "filename_only",
        "content_path": f"{API_PREFIX}/files/{file_id}/content?version={version}",
        "display_path": item["relative_path"].replace("\\", "/").split("/"),
    }


def inbox_view(item):
    return {
        "inbox_id": item["inbox_id"],
        "kind": "file" if item.get("filename") else "url" if item.get("source_url") else "text",
        "status": "pending_review" if item["status"] == "pending" else item["status"],
        "received_at": item["created_at"],
        "candidate_id": item.get("candidate_id"),
        "reason_codes": item.get("reason_codes", []),
    }


def byte_interval(value, size):
    match = re.fullmatch(r"bytes=([0-9]{0,19})-([0-9]{0,19})", value)
    if match is None or not any(match.groups()) or size == 0:
        raise Problem(416, "INVALID_BYTE_RANGE", headers={"Content-Range": f"bytes */{size}"})
    first, last = match.groups()
    if first:
        start = int(first)
        end = min(size - 1, int(last)) if last else size - 1
    else:
        start, end = max(0, size - int(last)), size - 1
    if start > end:
        raise Problem(416, "INVALID_BYTE_RANGE", headers={"Content-Range": f"bytes */{size}"})
    return start, end


def send_content(meta, contents, range_header=None, if_range=None, *, permit_ranges=True):
    size = meta["size"]
    etag = f'"{meta["sha256"]}"'
    headers = {"ETag": etag, "Content-Disposition": "attachment; filename*=UTF-8''" + quote(meta["name"], safe="")}
    start, end, status = 0, size - 1, 200
    if permit_ranges:
        headers["Accept-Ranges"] = "bytes"
        if range_header and (if_range is None or if_range == etag):
            try:
                start, end = byte_interval(range_header, size)
            except Problem:
                contents.close()
                raise
            headers["Content-Range"] = f"bytes {start}-{end}/{size}"
            status = 206
    length = max(0, end - start + 1)
    headers["Content-Length"] = str(length)

    def chunks():
        with contents:
            contents.seek(start)
            remaining = length
            while remaining:
                chunk = contents.read(min(remaining, 1024 * 1024))
                if not chunk:
                    raise OSError("Content became incomplete during download")
                remaining -= len(chunk)
                yield chunk

    return StreamingResponse(chunks(), status_code=status, media_type=meta["mime"], headers=headers,
                             background=BackgroundTask(contents.close))


def create_app(service, files, credentials):
    """Create the ASGI application. This factory does not start a listener or worker."""
    from .files import FileConflict, FileMissing
    from .service import ServiceConflict, ServiceCursorExpired, ServiceMissing

    all_credentials = tuple(credentials)
    if any(not re.fullmatch(r"[0-9a-f]{64}", item.token_sha256) for item in all_credentials):
        raise ValueError("Credentials must contain SHA-256 digests")
    if len({item.token_sha256 for item in all_credentials}) != len(all_credentials):
        raise ValueError("Duplicate token digest")

    app = FastAPI(title="Lecture Radar", version="1.0.0", docs_url=None, redoc_url=None, openapi_url=None)
    app.add_middleware(RequestLimits, inbox_limit=getattr(files, "max_upload_bytes", DEFAULT_INBOX_LIMIT))
    bearer = HTTPBearer(auto_error=False)

    def require(*scopes):
        expected = frozenset(scopes)

        def authenticate(candidate: HTTPAuthorizationCredentials | None = Depends(bearer)):
            if candidate is not None and 1 <= len(candidate.credentials) <= 512:
                digest = sha256(candidate.credentials.encode("utf-8")).hexdigest()
                for item in all_credentials:
                    if compare_digest(item.token_sha256, digest):
                        if expected <= item.scopes:
                            return item.principal_id
                        raise Problem(403, "INSUFFICIENT_SCOPE")
            raise Problem(401, "UNAUTHORIZED", headers={"WWW-Authenticate": "Bearer"})

        return Depends(authenticate)

    read_catalog = require("catalog:read")
    read_files = require("files:read")
    write_refresh = require("refresh:write")
    submit = require("inbox:submit")
    read_sync = require("catalog:read", "files:read")
    manage = require("manage:write")

    @app.exception_handler(Problem)
    async def handle_problem(request, problem):
        return problem_response(request, problem)

    @app.exception_handler(RequestTooLarge)
    async def handle_large(request, error):
        return problem_response(request, Problem(413, "REQUEST_TOO_LARGE"))

    @app.exception_handler(HTTPException)
    async def handle_http_exception(request, error):
        code = "RESOURCE_NOT_FOUND" if error.status_code == 404 else "HTTP_ERROR"
        return problem_response(request, Problem(error.status_code, code, headers=error.headers))

    @app.exception_handler(RequestValidationError)
    @app.exception_handler(ValidationError)
    async def handle_validation(request, error):
        return problem_response(request, Problem(422, "INVALID_REQUEST"))

    @app.exception_handler(ValueError)
    async def handle_value_error(request, error):
        if isinstance(error, (ServiceMissing, FileMissing)):
            return problem_response(request, Problem(404, "RESOURCE_NOT_FOUND"))
        if isinstance(error, ServiceCursorExpired):
            is_sync = request.url.path.startswith(f"{API_PREFIX}/sync")
            return problem_response(request, Problem(410, "SYNC_CURSOR_EXPIRED" if is_sync else "CURSOR_EXPIRED"))
        if isinstance(error, (ServiceConflict, FileConflict)):
            return problem_response(request, Problem(409, "CONFLICT"))
        return problem_response(request, Problem(422, "INVALID_REQUEST"))

    @app.get(f"{API_PREFIX}/health", dependencies=[read_catalog])
    def health():
        return service.health()

    @app.get(f"{API_PREFIX}/lectures", dependencies=[read_catalog])
    def lectures(window: str = Query("next_week", pattern=r"^(current_week|this_week|next_week|future_30d|future30|custom)$"),
                 from_date: date | None = Query(None, alias="from"), to_date: date | None = Query(None, alias="to"),
                 cursor: str | None = Query(None, max_length=2048), limit: int = Query(40, ge=1, le=MAX_PAGE_SIZE)):
        if (window == "custom" and (from_date is None or to_date is None or from_date >= to_date)
                or window != "custom" and (from_date is not None or to_date is not None)):
            raise Problem(400, "INVALID_WINDOW")
        service_window = {"current_week": "this_week", "future_30d": "future30"}.get(window, window)
        return service.lectures(service_window, from_date, to_date, limit, cursor)

    @app.get(f"{API_PREFIX}/lectures/history", dependencies=[read_catalog])
    def history(q: str | None = Query(None, max_length=160), cursor: str | None = Query(None, max_length=2048),
                limit: int = Query(40, ge=1, le=MAX_PAGE_SIZE)):
        return service.history(q, cursor, limit)

    @app.get(f"{API_PREFIX}/lectures/pending", dependencies=[read_catalog])
    def pending(cursor: str | None = Query(None, max_length=2048), limit: int = Query(40, ge=1, le=MAX_PAGE_SIZE)):
        return service.pending(cursor, limit)

    @app.get(f"{API_PREFIX}/lectures/{{lecture_id}}/revisions", dependencies=[read_catalog])
    def revisions(lecture_id: str, cursor: str | None = Query(None, max_length=2048),
                  limit: int = Query(40, ge=1, le=MAX_PAGE_SIZE)):
        return service.revisions(lecture_id, cursor, limit)

    @app.get(f"{API_PREFIX}/lectures/{{lecture_id}}", dependencies=[read_catalog])
    def lecture(lecture_id: str):
        return service.lecture(lecture_id)

    @app.get(f"{API_PREFIX}/sync/snapshot", dependencies=[read_sync])
    def snapshot(cursor: str | None = Query(None, max_length=2048), limit: int = Query(40, ge=1, le=MAX_PAGE_SIZE)):
        return service.snapshot(cursor=cursor, limit=limit)

    @app.get(f"{API_PREFIX}/sync", dependencies=[read_sync])
    def sync(cursor: str | None = Query(None, max_length=2048), limit: int = Query(40, ge=1, le=MAX_PAGE_SIZE)):
        if cursor is None:
            return service.snapshot(cursor=None, limit=limit)
        return service.sync(cursor=cursor, limit=limit)

    @app.post(f"{API_PREFIX}/refresh", status_code=202)
    async def refresh(request: Request, principal_id: str = write_refresh, key: str | None = Header(None, alias="Idempotency-Key")):
        key = sha256(f"{principal_id}\0{idempotency_key(key)}".encode("utf-8")).hexdigest()
        payload = await read_json(request, RefreshRequest)
        result = await run_in_threadpool(service.refresh, payload.mode, payload.source_ids, key)
        run_id = result.get("refresh_run_id") or result.get("run_id")
        location = f"{API_PREFIX}/refresh/{run_id}"
        return JSONResponse({**result, "refresh_run_id": run_id, "poll_path": location},
                            status_code=202, headers={"Location": location})

    @app.get(f"{API_PREFIX}/refresh/latest", dependencies=[read_catalog])
    def latest_refresh():
        return service.refresh_status(None)

    @app.get(f"{API_PREFIX}/refresh/{{refresh_run_id}}", dependencies=[read_catalog])
    def refresh_status(refresh_run_id: str):
        return service.refresh_status(refresh_run_id)

    @app.get(f"{API_PREFIX}/settings/refresh", dependencies=[read_catalog])
    def settings():
        value = service.settings()
        return JSONResponse({**value, "weekday": value["weekday"] + 1}, headers={"ETag": f'"{value["revision"]}"'})

    @app.put(f"{API_PREFIX}/settings/refresh", dependencies=[write_refresh])
    async def update_settings(request: Request, if_match: str | None = Header(None, alias="If-Match")):
        revision = current_etag(if_match)
        value = await read_json(request, WeeklySettingsRequest)
        try:
            result = await run_in_threadpool(service.update_settings, value.for_service(), revision)
        except ServiceConflict as exc:
            raise Problem(412, "SETTINGS_REVISION_MISMATCH") from exc
        return JSONResponse({**result, "weekday": result["weekday"] + 1}, headers={"ETag": f'"{result["revision"]}"'})

    @app.get(f"{API_PREFIX}/files", dependencies=[read_files])
    def browse_files(parent_id: str | None = Query(None, max_length=128), q: str | None = Query(None, max_length=160),
                     lecture_id: str | None = Query(None, max_length=128),
                     cursor: str | None = Query(None, max_length=2048), limit: int = Query(40, ge=1, le=MAX_PAGE_SIZE)):
        result = files.browse(parent_id=parent_id, q=q, cursor=cursor, limit=limit, lecture_id=lecture_id)
        return {**result, "items": [files_view(item) for item in result["items"]],
                "search_scope": "linked_lecture" if lecture_id else "all" if q else "requested_directory",
                "search_index": "metadata_and_available_text"}

    @app.get(f"{API_PREFIX}/files/{{file_id}}", dependencies=[read_files])
    def file_metadata(file_id: str):
        return files_view(files.get(file_id))

    @app.get(f"{API_PREFIX}/files/{{file_id}}/content", dependencies=[read_files])
    def file_content(file_id: str, version: int = Query(..., ge=1), range_header: str | None = Header(None, alias="Range"),
                     if_range: str | None = Header(None, alias="If-Range")):
        meta, contents = files.open_content(file_id)
        if meta["version"] != version:
            contents.close()
            raise Problem(410, "FILE_VERSION_UNAVAILABLE")
        return send_content(meta, contents, range_header, if_range)

    @app.get(f"{API_PREFIX}/evidence/{{evidence_id}}/content", dependencies=[read_catalog])
    def evidence_content(evidence_id: str):
        lookup = getattr(service, "evidence_content", None)
        if lookup is None:
            raise Problem(404, "RESOURCE_NOT_FOUND")
        meta, contents = lookup(evidence_id)
        return send_content(meta, contents, permit_ranges=False)

    @app.post(f"{API_PREFIX}/inbox", status_code=202)
    async def submit_inbox(request: Request, principal_id: str = submit, key: str | None = Header(None, alias="Idempotency-Key")):
        key = idempotency_key(key)
        media_type = request.headers.get("content-type", "").split(";", 1)[0].lower()
        if media_type == "application/json":
            value = await read_json(request, InboxRequest)
            result = await run_in_threadpool(files.submit_inbox, source_url=value.url, text=value.text,
                                             source_note=value.source_note, principal_id=principal_id, idempotency_key=key)
        elif media_type == "multipart/form-data":
            try:
                async with request.form(max_files=1, max_fields=2, max_part_size=4096) as form:
                    upload = form.get("file")
                    note = form.get("source_note")
                    source_url = form.get("source_url")
                    if (not isinstance(upload, UploadFile) or not upload.filename or not upload.size
                            or any(field not in {"file", "source_note", "source_url"} for field in form.keys())):
                        raise Problem(422, "INVALID_INBOX_UPLOAD")
                    if upload.content_type not in UPLOAD_MIME_TYPES:
                        raise Problem(415, "UNSUPPORTED_MEDIA_TYPE")
                    if upload.size > getattr(files, "max_upload_bytes", DEFAULT_INBOX_LIMIT):
                        raise Problem(413, "REQUEST_TOO_LARGE")
                    result = await run_in_threadpool(files.submit_inbox, source_url=source_url, stream=upload.file,
                                                     filename=upload.filename, source_note=note,
                                                     principal_id=principal_id, idempotency_key=key)
            except HTTPException as exc:
                raise Problem(400, "INVALID_MULTIPART") from exc
        else:
            raise Problem(415, "UNSUPPORTED_MEDIA_TYPE")
        return inbox_view(result)

    @app.get(f"{API_PREFIX}/inbox/{{inbox_id}}")
    def inbox_status(inbox_id: str, principal_id: str = submit):
        return inbox_view(files.inbox_status(inbox_id, principal_id=principal_id))

    @app.get(f"{API_PREFIX}/notifications", dependencies=[read_catalog])
    def notifications(cursor: str | None = Query(None, max_length=2048), limit: int = Query(40, ge=1, le=MAX_PAGE_SIZE)):
        return service.notifications(cursor=cursor, limit=limit)

    @app.post(f"{API_PREFIX}/admin/files/scan", dependencies=[manage])
    def scan_managed_roots():
        return {"files": files.scan(), "inbox": files.scan_inbox()}

    @app.post(f"{API_PREFIX}/admin/files", status_code=201, dependencies=[manage])
    async def admin_upload_file(request: Request):
        media_type = request.headers.get("content-type", "").split(";", 1)[0].lower()
        if media_type != "multipart/form-data":
            raise Problem(415, "UNSUPPORTED_MEDIA_TYPE")
        try:
            async with request.form(max_files=1, max_fields=1, max_part_size=4096) as form:
                upload = form.get("file")
                parent_id = form.get("parent_id") or None
                if (not isinstance(upload, UploadFile) or not upload.filename or not upload.size
                        or any(field not in {"file", "parent_id"} for field in form.keys())):
                    raise Problem(422, "INVALID_FILE_UPLOAD")
                if upload.size > getattr(files, "max_upload_bytes", DEFAULT_INBOX_LIMIT):
                    raise Problem(413, "REQUEST_TOO_LARGE")
                result = await run_in_threadpool(files.upload, upload.file, upload.filename, parent_id=parent_id)
        except HTTPException as exc:
            raise Problem(400, "INVALID_MULTIPART") from exc
        value = files_view(result)
        return JSONResponse(value, status_code=201, headers={"Location": f"{API_PREFIX}/files/{value['file_id']}"})

    @app.put(f"{API_PREFIX}/admin/files/{{file_id}}/association", dependencies=[manage])
    async def admin_file_association(file_id: str, request: Request):
        value = await read_json(request, FileAssociationRequest)
        result = await run_in_threadpool(files.associate, file_id, value.lecture_id, linked=value.linked)
        return files_view(result)

    @app.get(f"{API_PREFIX}/admin/sources", dependencies=[manage])
    def admin_sources():
        return service.source_status()

    @app.get(f"{API_PREFIX}/admin/backup", dependencies=[manage])
    def admin_backup():
        return service.backup_status()

    @app.get(f"{API_PREFIX}/admin/inbox", dependencies=[manage])
    def admin_inbox(cursor: str | None = Query(None, max_length=2048), limit: int = Query(40, ge=1, le=MAX_PAGE_SIZE)):
        return files.list_inbox(limit=limit, cursor=cursor)

    @app.get(f"{API_PREFIX}/admin/inbox/{{inbox_id}}/attachment", dependencies=[manage], include_in_schema=False)
    def admin_inbox_attachment(inbox_id: str):
        meta, contents = files.open_inbox_attachment(inbox_id)
        return send_content(meta, contents, permit_ranges=False)

    return app
