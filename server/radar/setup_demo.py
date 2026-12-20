"""Create a fresh private directory with sample lectures and local access keys."""
from datetime import timedelta
import json
import os
from pathlib import Path
import secrets

from .api import ANDROID_SCOPES, MANAGER_SCOPES, ApiCredential
from .service import Service, now_china


def initialize(folder, *, empty=False):
    folder = Path(folder)
    folder.mkdir(mode=0o700, parents=True, exist_ok=False)
    day = now_china().date()
    monday = day + timedelta(days=7 - day.weekday())
    rows = []
    for i, title in enumerate(("科学可视化入门", "城市与公共空间", "古典音乐导赏")):
        rows.append(dict(title=title, institution="示例讲堂",
                         source_url=f"https://example.org/events/{i + 1}",
                         activity_date=(monday + timedelta(days=i)).isoformat(),
                         start_time="14:00", end_time="15:00", location=f"示例厅 {i + 1}",
                         announcement_summary="虚构日程，仅供功能演示。",
                         verification="pending" if i == 2 else "verified"))
    with (folder / "events.json").open("x", encoding="utf-8") as stream:
        json.dump([] if empty else rows, stream, indent=2, ensure_ascii=False)
    service = Service(folder / "data")
    service.refresh()
    result = service.work_once()
    if not result or result["status"] != "success":
        raise RuntimeError("Could not initialize sample events")
    tokens = {}
    credentials = []
    for label, scopes in (("device", ANDROID_SCOPES), ("manager", MANAGER_SCOPES)):
        tokens[label] = secrets.token_urlsafe(32)
        cred = ApiCredential.from_token(label, tokens[label], scopes)
        credentials.append(dict(principal_id=label, token_sha256=cred.token_sha256,
                                scopes=sorted(cred.scopes)))
    with open(folder / "credentials.json", "x", encoding="utf-8",
            opener=lambda path, flags: os.open(path, flags, 0o600)) as stream:
        json.dump(credentials, stream, indent=2)
    return tokens


if __name__ == "__main__":
    # Keys are generated on this machine only. Do not pipe them to logs.
    import argparse
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--empty", action="store_true", help="Start with an empty event list")
    parser.add_argument("--directory", type=Path, default=Path("private"))
    args = parser.parse_args()
    for label, value in initialize(args.directory, empty=args.empty).items():
        print(f"{label} (save securely): {value}")
