#!/usr/bin/env python3
"""mina_ctl — XiaoGPT 容器内小爱设备控制（只读复用 token，绝不登录/写 token）。

用法（容器内）：pdm run python /tmp/mina_ctl.py '<json>'
请求：{"op": "...", "did_tail": "1569", ...}
  ops:
    list                          -> 设备清单（ID 打码、在线状态、音量）
    tts       {did_tail, text}    -> text_to_speech
    volume    {did_tail, volume}  -> player_set_volume (0-100)
    status    {did_tail}          -> player_get_status
    stop      {did_tail}          -> player_stop
    play_url  {did_tail, url}     -> play_by_url
输出单行 JSON。任何错误如实返回，不伪造播放成功。
"""
import asyncio, json, os, sys


async def main():
    req = json.loads(sys.argv[1]) if len(sys.argv) > 1 else {}
    op = str(req.get("op", ""))
    did_tail = str(req.get("did_tail", ""))
    from aiohttp import ClientSession
    from miservice import MiAccount, MiNAService

    token_path = os.getenv("XIAOGPT_MI_TOKEN_PATH") or os.path.expanduser("~/.mi.token")
    with open(token_path, encoding="utf-8") as f:
        tok = json.load(f)

    class NoWriteStore:
        async def load_token(self): return None
        async def save_token(self, token=None): return None

    class ReadOnlyAccount(MiAccount):
        async def login(self, sid):
            self._login_error = "login_disabled_mina_ctl"
            self.token = None
            return False

    session = ClientSession()
    out = {"ok": False, "op": op}
    try:
        account = ReadOnlyAccount(session, "", "", token_path)
        account.token_store = NoWriteStore()
        account.token = tok
        mina = MiNAService(account)
        devices = await asyncio.wait_for(mina.device_list(), timeout=15)

        def mask(x):
            return str(x)[-4:]

        if op == "list":
            out["devices"] = [{
                "did_tail": mask(h.get("deviceID", "")),
                "hardware": h.get("hardware", ""),
                "alias": h.get("alias", "") or h.get("name", ""),
                "presence": h.get("presence", ""),
            } for h in (devices or [])]
            for ddev in out["devices"]:
                full = next((str(h.get("deviceID", "")) for h in devices if mask(h.get("deviceID", "")) == ddev["did_tail"]), "")
                if full and str(ddev["presence"]).lower() == "online":
                    try:
                        st = await asyncio.wait_for(mina.player_get_status(full), timeout=10)
                        ddev["volume"] = st.get("volume") if isinstance(st, dict) else st
                        ddev["player_status"] = st.get("status") if isinstance(st, dict) else None
                    except Exception as e:
                        ddev["status_error"] = (type(e).__name__ + ":" + str(e))[:80]
            out["ok"] = True
            print(json.dumps(out, ensure_ascii=False))
            return

        did = next((str(h.get("deviceID", "")) for h in (devices or []) if mask(h.get("deviceID", "")) == did_tail), "")
        if not did:
            out["error"] = "device_not_found:" + did_tail
            print(json.dumps(out, ensure_ascii=False))
            return
        out["did_tail"] = did_tail

        async def run():
            if op == "tts":
                await mina.text_to_speech(did, str(req.get("text", "")))
                return "accepted"
            if op == "volume":
                v = int(req.get("volume", 0))
                await mina.player_set_volume(did, v)
                return v
            if op == "status":
                return await mina.player_get_status(did)
            if op == "stop":
                await mina.player_stop(did)
                return "stopped"
            if op == "play_url":
                await mina.play_by_url(did, str(req.get("url", "")))
                return "accepted"
            raise ValueError("unknown_op")

        res = await asyncio.wait_for(run(), timeout=15)
        out.update(ok=True, result=res, note="accepted 仅代表小爱服务受理，实际播放需声学验证")
    except asyncio.TimeoutError:
        out["error"] = "mi_timeout"
    except Exception as e:
        out["error"] = (type(e).__name__ + ":" + str(e))[:160]
    finally:
        try:
            await session.close()
        except Exception:
            pass
    print(json.dumps(out, ensure_ascii=False))


asyncio.run(main())
