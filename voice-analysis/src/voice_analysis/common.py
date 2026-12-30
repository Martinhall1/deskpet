from __future__ import annotations

import csv
import hashlib
import json
import os
from pathlib import Path
from typing import Iterable

AUDIO_SUFFIXES = {".wav", ".m4a", ".mp3", ".flac", ".ogg", ".opus", ".pcm"}
SKIP_PARTS = {".git", ".gradle", ".venv", "build", "node_modules", "__pycache__", "models", "voice-analysis"}


def project_root() -> Path:
    return Path(__file__).resolve().parents[3]


def default_output() -> Path:
    return project_root().parent / "22-手机宠物-data" / "voice-analysis" / "run"


def iter_audio_files(roots: Iterable[Path]) -> Iterable[Path]:
    seen: set[str] = set()
    for root in roots:
        root = root.expanduser().resolve()
        if root.is_file():
            candidates = [root] if root.suffix.lower() in AUDIO_SUFFIXES else []
        elif root.is_dir():
            candidates = (
                p for p in root.rglob("*")
                if p.is_file() and p.suffix.lower() in AUDIO_SUFFIXES
                and not any(part.lower() in SKIP_PARTS for part in p.parts)
            )
        else:
            continue
        for path in candidates:
            key = os.path.normcase(str(path.resolve()))
            if key not in seen:
                seen.add(key)
                yield path.resolve()


def sha256_file(path: Path, chunk_size: int = 1024 * 1024) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as handle:
        while chunk := handle.read(chunk_size):
            digest.update(chunk)
    return digest.hexdigest()


def stable_id(prefix: str, value: str) -> str:
    return f"{prefix}_{hashlib.sha256(value.encode('utf-8')).hexdigest()[:20]}"


def write_csv(path: Path, rows: list[dict], fieldnames: list[str] | None = None) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    if fieldnames is None:
        fieldnames = list(dict.fromkeys(key for row in rows for key in row))
    with path.open("w", encoding="utf-8-sig", newline="") as handle:
        writer = csv.DictWriter(handle, fieldnames=fieldnames, extrasaction="ignore")
        writer.writeheader()
        writer.writerows(rows)


def read_csv(path: Path) -> list[dict[str, str]]:
    with path.open("r", encoding="utf-8-sig", newline="") as handle:
        return list(csv.DictReader(handle))


def _json_default(value: object) -> object:
    if isinstance(value, Path):
        return str(value)
    item = getattr(value, "item", None)
    if callable(item):
        return item()
    raise TypeError(f"Object of type {value.__class__.__name__} is not JSON serializable")


def write_json(path: Path, value: object) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps(value, ensure_ascii=False, indent=2, default=_json_default), encoding="utf-8")


def append_jsonl(path: Path, value: dict) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    with path.open("a", encoding="utf-8") as handle:
        handle.write(json.dumps(value, ensure_ascii=False, default=_json_default) + "\n")
        handle.flush()


def read_jsonl(path: Path) -> list[dict]:
    if not path.exists():
        return []
    rows = []
    with path.open("r", encoding="utf-8") as handle:
        for line in handle:
            try:
                rows.append(json.loads(line))
            except (json.JSONDecodeError, ValueError):
                continue
    return rows
