from __future__ import annotations

import json
import logging
import re
from typing import Any, Protocol

from .clock import Clock
from .db import Database, new_id, row_to_dict

log = logging.getLogger("xiaoqi.memory")

SENSITIVE_PATTERN = re.compile(
    r"(密码|验证码|银行卡|信用卡|身份证|护照号|社保号|api[\s_-]?key|密钥|token|私钥|助记词|密码是|密码为)",
    re.IGNORECASE,
)

VALID_TYPES = {
    "BASIC_INFO", "PREFERENCE", "HABIT", "INTEREST", "RELATIONSHIP",
    "PROJECT", "EVENT", "GOAL", "EXPLICIT_MEMORY",
}


class MemoryProvider(Protocol):
    """统一记忆提供者接口：当前 SQLite 实现，未来可替换 NAS 数据库。"""

    def search(self, user_id: str, query: str, limit: int = 8) -> list[dict]: ...
    def list_recent(self, user_id: str, limit: int = 20) -> list[dict]: ...
    def save(self, user_id: str, content: str, *, memory_type: str = "EXPLICIT_MEMORY", source_device_id: str = "", household_id: str = "", memory_id: str | None = None, keywords: str = "", importance: float = 0.6) -> dict: ...
    def sync_records(self, user_id: str, household_id: str, memories: list[dict], profile: dict | None = None) -> dict: ...
    def profile(self, user_id: str) -> dict[str, str]: ...


class SqliteMemoryProvider:
    def __init__(self, db: Database, clock: Clock):
        self.db = db
        self.clock = clock

    def _map(self, row) -> dict:
        d = row_to_dict(row)
        return {
            "id": d["id"],
            "type": d["type"],
            "content": d["content"],
            "keywords": d.get("keywords") or "",
            "importance": d.get("importance", 0.5),
            "confidence": d.get("confidence", 1.0),
            "confirmed": bool(d.get("confirmed", 1)),
            "status": d.get("status", "ACTIVE"),
            "updated_at": d.get("updated_at"),
            "created_at": d.get("created_at"),
        }

    def profile(self, user_id: str) -> dict[str, str]:
        rows = self.db.query(
            "SELECT key,value FROM profile_facts WHERE user_id=? AND deleted_at IS NULL AND confirmed=1 ORDER BY updated_at DESC",
            (user_id,),
        )
        return {r["key"]: r["value"] for r in rows}

    def list_recent(self, user_id: str, limit: int = 20) -> list[dict]:
        now = self.clock.now_ms()
        rows = self.db.query(
            """SELECT * FROM memories WHERE user_id=? AND status='ACTIVE' AND deleted_at IS NULL AND confirmed=1
               AND (expires_at IS NULL OR expires_at > ?) ORDER BY updated_at DESC LIMIT ?""",
            (user_id, now, max(1, min(100, limit))),
        )
        return [self._map(r) for r in rows]

    def search(self, user_id: str, query: str, limit: int = 8) -> list[dict]:
        q = (query or "").strip().lower()
        items = self.list_recent(user_id, 500)
        if not q:
            return items[:limit]
        tokens = {q}
        for t in re.split(r"[\s,，。.!！?？、;；:：]+", q):
            if t:
                tokens.add(t)
        cjk = [ch for ch in q if "\u4e00" <= ch <= "\u9fff"]
        for i in range(len(cjk) - 1):
            tokens.add("".join(cjk[i:i + 2]))
        now = self.clock.now_ms()
        scored: list[tuple[float, dict]] = []
        for m in items:
            hay = (m["content"] + " " + (m.get("keywords") or "")).lower()
            hits = sum(1 for t in tokens if t and t in hay)
            if hits == 0:
                continue
            age_days = max(0, (now - int(m.get("updated_at") or now)) / 86_400_000)
            recency = 1.0 / (1.0 + age_days * 0.15)
            score = hits * 2.0 + float(m.get("importance") or 0.5) * 1.5 + recency + (0.5 if m.get("confirmed") else 0.0)
            scored.append((score, m))
        scored.sort(key=lambda x: x[0], reverse=True)
        return [m for _, m in scored[:limit]]

    def save(
        self,
        user_id: str,
        content: str,
        *,
        memory_type: str = "EXPLICIT_MEMORY",
        source_device_id: str = "",
        household_id: str = "",
        memory_id: str | None = None,
        keywords: str = "",
        importance: float = 0.6,
    ) -> dict:
        content = (content or "").strip()
        if not content:
            return {"ok": False, "error": "invalid_content", "message": "记忆内容不能为空"}
        if len(content) > 300:
            content = content[:300]
        if SENSITIVE_PATTERN.search(content):
            return {"ok": False, "error": "sensitive_rejected", "message": "包含敏感信息（密码/验证码/证件/密钥等），已拒绝保存"}
        mtype = memory_type.upper() if memory_type else "EXPLICIT_MEMORY"
        if mtype not in VALID_TYPES:
            mtype = "EXPLICIT_MEMORY"
        now = self.clock.now_ms()
        mid = memory_id or new_id()
        with self.db.tx() as c:
            if memory_id:
                existing = c.execute("SELECT * FROM memories WHERE id=?", (memory_id,)).fetchone()
                if existing is not None:
                    # 按版本更新（幂等同步）
                    incoming_version = 1
                    if existing["status"] == "DELETED":
                        return {"ok": False, "error": "blocked_tombstone", "id": memory_id}
                    c.execute(
                        "UPDATE memories SET content=?, type=?, keywords=?, importance=?, updated_at=?, version=version+1 WHERE id=?",
                        (content, mtype, keywords, importance, now, memory_id),
                    )
                    return {"ok": True, "status": "updated", "id": memory_id}
            dup = c.execute(
                "SELECT id,status FROM memories WHERE user_id=? AND content=? ORDER BY created_at DESC LIMIT 1",
                (user_id, content),
            ).fetchone()
            if dup is not None:
                if dup["status"] == "DELETED":
                    return {"ok": False, "error": "blocked_tombstone", "id": dup["id"]}
                return {"ok": True, "status": "duplicate", "id": dup["id"]}
            c.execute(
                """INSERT INTO memories(id,user_id,household_id,source_device_id,type,content,keywords,importance,confidence,
                   confirmed,status,visibility,created_at,updated_at,version)
                   VALUES(?,?,?,?,?,?,?,?,?,1,'ACTIVE','USER_SHARED',?,?,1)""",
                (mid, user_id, household_id, source_device_id, mtype, content, keywords, importance, 1.0, now, now),
            )
        return {"ok": True, "status": "created", "id": mid}

    def sync_records(self, user_id: str, household_id: str, memories: list[dict], profile: dict | None = None) -> dict:
        """设备本地记忆同步到服务器（幂等：按 id 更新；墓碑不可复活）。"""
        now = self.clock.now_ms()
        created = updated = skipped = 0
        with self.db.tx() as c:
            for raw in memories or []:
                if not isinstance(raw, dict):
                    skipped += 1
                    continue
                content = str(raw.get("content") or "").strip()
                if not content or SENSITIVE_PATTERN.search(content):
                    skipped += 1
                    continue
                mid = str(raw.get("id") or "").strip() or new_id()
                status = str(raw.get("status") or "ACTIVE").upper()
                deleted_at = raw.get("deleted_at")
                if status == "DELETED" or deleted_at:
                    c.execute(
                        "UPDATE memories SET status='DELETED', deleted_at=COALESCE(deleted_at, ?), updated_at=?, version=version+1 WHERE id=?",
                        (deleted_at or now, now, mid),
                    )
                    updated += 1
                    continue
                existing = c.execute("SELECT * FROM memories WHERE id=?", (mid,)).fetchone()
                if existing is not None:
                    if existing["status"] == "DELETED":
                        skipped += 1
                        continue
                    c.execute(
                        "UPDATE memories SET content=?, type=?, keywords=?, importance=?, updated_at=?, version=version+1 WHERE id=?",
                        (
                            content[:300], str(raw.get("type") or "EXPLICIT_MEMORY").upper(), str(raw.get("keywords") or ""),
                            float(raw.get("importance") or 0.5), int(raw.get("updated_at") or now), mid,
                        ),
                    )
                    updated += 1
                else:
                    dup = c.execute(
                        "SELECT id,status FROM memories WHERE user_id=? AND content=? LIMIT 1",
                        (user_id, content[:300]),
                    ).fetchone()
                    if dup is not None:
                        skipped += 1
                        continue
                    c.execute(
                        """INSERT INTO memories(id,user_id,household_id,source_device_id,type,content,keywords,importance,confidence,
                           confirmed,status,visibility,created_at,updated_at,version)
                           VALUES(?,?,?,?,?,?,?,?,?,?, 'ACTIVE','USER_SHARED',?,?,1)""",
                        (
                            mid, user_id, household_id, str(raw.get("source_device_id") or ""),
                            str(raw.get("type") or "EXPLICIT_MEMORY").upper(), content[:300],
                            str(raw.get("keywords") or ""), float(raw.get("importance") or 0.5),
                            1.0, 1 if raw.get("confirmed", True) else 0,
                            int(raw.get("created_at") or now), int(raw.get("updated_at") or now),
                        ),
                    )
                    created += 1
            if isinstance(profile, dict):
                for key, value in profile.items():
                    if not key or value is None:
                        continue
                    c.execute(
                        """INSERT INTO profile_facts(user_id,key,value,confidence,confirmed,updated_at,version,deleted_at)
                           VALUES(?,?,?,1.0,1,?,1,NULL)
                           ON CONFLICT(user_id,key) DO UPDATE SET value=excluded.value, updated_at=excluded.updated_at,
                           version=profile_facts.version+1, deleted_at=NULL""",
                        (user_id, str(key)[:64], str(value)[:200], now),
                    )
        return {"ok": True, "created": created, "updated": updated, "skipped": skipped}
