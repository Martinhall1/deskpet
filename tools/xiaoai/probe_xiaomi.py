#!/usr/bin/env python3
"""只读探测小米 XiaoGPT 登录状态与会话轮询（在 XiaoGPT 容器内用 `pdm run python` 执行）。

- 不登录、不写/删 token、不触发 OTP；token 无效直接如实报错；
- 输出设备 hardware 列表（不回显 deviceID 全量）、会话轮询 HTTP 状态/记录数/是否“朵朵”关键词/时间新鲜度。
"""
from __future__ import annotations

import asyncio
import json
import os
import sys
import time
import urllib.parse

LATEST_ASK_API = (
    "https://userprofile.mina.mi.com/device_profile/v2/conversation"
    "?source=dialogu&hardware={hardware}&timestamp={timestamp}&limit=2"
)


async def main() -> int:
    target_hardware = sys.argv[1] if len(sys.argv) > 1 else "L15A"
    token_path = os.getenv("XIAOGPT_MI_TOKEN_PATH") or os.path.expanduser("~/.mi.token")
    try:
        with open(token_path, encoding="utf-8") as f:
            tok = json.load(f)
    except Exception as e:
        print(json.dumps({"ok": False, "error": "token_load:" + type(e).__name__}, ensure_ascii=False))
        return 1
    if not isinstance(tok, dict) or "micoapi" not in tok:
        print(json.dumps({"ok": False, "error": "token_incomplete"}, ensure_ascii=False))
        return 1

    from aiohttp import ClientSession
    from miservice import MiAccount, MiNAService

    class NoWriteStore:
        async def load_token(self):
            return None
        async def save_token(self, token=None):
            return None

    class ReadOnlyAccount(MiAccount):
        async def login(self, sid):
            self._login_error = "login_disabled_probe"
            self.token = None
            return False

    session = ClientSession()
    out = {"ok": False}
    try:
        account = ReadOnlyAccount(session, "", "", token_path)
        account.token_store = NoWriteStore()
        account.token = tok
        mina = MiNAService(account)
        try:
            devices = await asyncio.wait_for(mina.device_list(), timeout=12)
            out["device_list_ok"] = True
            out["hardwares"] = [str(h.get("hardware", "")) for h in (devices or [])]
        except Exception as e:
            out["device_list_ok"] = False
            out["device_list_error"] = (type(e).__name__ + ":" + str(e))[:120]

        service_token = tok["micoapi"][1] if isinstance(tok.get("micoapi"), list) and len(tok["micoapi"]) > 1 else ""
        cookies = {
            "deviceId": str(tok.get("deviceId", "")),
            "serviceToken": str(service_token),
            "userId": str(tok.get("userId", "")),
        }
        url = LATEST_ASK_API.format(hardware=target_hardware, timestamp=int(time.time() * 1000))
        async with session.get(url, cookies=cookies, headers={"User-Agent": "MICO/AndroidApp/@SHIELDS/1.0.0"}, timeout=12) as r:
            out["conversation_http"] = r.status
            txt = await r.text()
            if r.status == 200:
                try:
                    j = json.loads(txt)
                    data = j.get("data")
                    records = []
                    if isinstance(data, str):
                        records = (json.loads(data) or {}).get("records") or []
                    elif isinstance(data, dict):
                        records = data.get("records") or []
                    out["records"] = len(records)
                    if records:
                        rec = records[0]
                        q = str(rec.get("query", ""))
                        ts = rec.get("time", 0) or 0
                        out["latest_age_sec"] = max(0, int(time.time() - ts / 1000)) if ts else -1
                        out["latest_query_len"] = len(q)
                        out["latest_starts_duoduo"] = q.strip().lower().startswith("朵朵")
                        out["has_fake_answer"] = any(a.get("tts", {}).get("text") == "Fake Answer" for a in (rec.get("answers") or []))
                    out["ok"] = True
                except Exception as e:
                    out["parse_error"] = type(e).__name__
            else:
                out["conversation_body"] = txt[:120].replace("\n", " ")
    finally:
        try:
            await session.close()
        except Exception:
            pass
    print(json.dumps(out, ensure_ascii=False))
    return 0 if out.get("ok") else 1


if __name__ == "__main__":
    sys.exit(asyncio.run(main()))
