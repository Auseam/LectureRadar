"""Import a local, operator-maintained JSON feed. No network access."""
from datetime import date, datetime, timedelta, timezone
from hashlib import sha256
import json
from pathlib import Path
from time import monotonic
from urllib.parse import urlsplit

SHANGHAI = timezone(timedelta(hours=8), "Asia/Shanghai")
LIMIT = 3 * 1024 * 1024
SOURCE_FILE = Path(__file__).with_name("sources.json")


def _text(item, key, *, optional=False, limit=250):
    value = item.get(key)
    if optional and value is None:
        return None
    if not isinstance(value, str) or not value.strip() or len(value) > limit:
        raise ValueError(f"Invalid {key}")
    return value.strip()


def normalize(item):
    if not isinstance(item, dict):
        raise ValueError("Each event must be a JSON object")
    url = _text(item, "source_url", limit=2048)
    parsed = urlsplit(url)
    if (parsed.scheme != "https" or not parsed.hostname or parsed.username is not None
            or not parsed.path.strip("/") or any(ch.isspace() or ch == "\\" for ch in url)):
        raise ValueError("Use an HTTPS announcement URL with a unique path and no login")
    institution = _text(item, "institution")
    key = sha256(f"{institution}\n{url}".encode()).hexdigest()[:24]
    day = date.fromisoformat(_text(item, "activity_date"))
    state = item.get("verification", "pending")
    if state not in ("verified", "pending"):
        raise ValueError("verification must be pending or verified")
    start = _text(item, "start_time", optional=True)
    end = _text(item, "end_time", optional=True)
    for value in (start, end):
        if value and datetime.strptime(value, "%H:%M").strftime("%H:%M") != value:
            raise ValueError("Expected HH:MM in local time")
    if end and (not start or end <= start):
        raise ValueError("End time must follow the start on the same day")
    return dict(lecture_id=key, title=_text(item, "title"), institution=institution,
                source_id="local", source_url=url, activity_date=day.isoformat(),
                start_time=start, end_time=end, timezone="Asia/Shanghai",
                location=_text(item, "location", optional=True),
                speaker=_text(item, "speaker", optional=True),
                announcement_summary=_text(item, "announcement_summary", optional=True, limit=4000),
                scope="inside", event_status="announced", verification=state, documents=[])


def run(day, output, *, source_ids=None, events):
    if source_ids and set(source_ids) != {"local"}:
        raise ValueError("Unknown feed")
    started = monotonic()
    with Path(events).open("rb") as handle:
        raw = handle.read(LIMIT + 1)
    if len(raw) > LIMIT:
        raise ValueError("Local feed exceeds 3 MiB")
    entries = json.loads(raw.decode("utf-8-sig"))
    if not isinstance(entries, list) or len(entries) > 5000:
        raise ValueError("Expected a list of at most 5000 events")
    rows = [normalize(item) for item in entries]
    if len({x["lecture_id"] for x in rows}) != len(rows):
        raise ValueError("Duplicate institution and announcement URL")
    counts = {k: sum(r["verification"] == k for r in rows) for k in ("verified", "pending")}
    source = dict(source_id="local", status="success", counts=counts, errors=[], list_pages=[])
    snapshot = dict(rows=rows, business_date=day.isoformat(), source_runs=[source],
                    seconds=monotonic() - started, ai_calls=0)
    output.mkdir(parents=True, exist_ok=False)
    with (output / "snapshot.json").open("x", encoding="utf-8") as stream:
        json.dump(snapshot, stream, ensure_ascii=False, indent=2)
