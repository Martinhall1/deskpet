# -*- coding: utf-8 -*-
"""Phase 9.2 小爱控制封装：SSH→fnOS→容器 mina_ctl / 播报桥。

所有函数只读复用容器 token，不登录、不写 token、不输出凭据。
"""
import base64
import json
import subprocess
import sys
import time

FNOS = "ander@fnos"
CONTAINER = "xiaogpt-l15a"
BRIDGE_URL_FNOS = "http://127.0.0.1:18791"


def ssh(script: str, timeout=90) -> str:
    b64 = base64.b64encode(script.encode("utf-8")).decode("ascii")
    r = subprocess.run(
        ["ssh", "-o", "BatchMode=yes", FNOS, f"echo {b64} | base64 -d | bash"],
        capture_output=True, text=True, timeout=timeout, encoding="utf-8", errors="replace",
    )
    return (r.stdout or "") + (r.stderr or "")


def mina(op: str, timeout=60, **kw) -> dict:
    """容器内 mina_ctl 调用。kw 含 did_tail/text/volume/url 等。"""
    req = json.dumps({"op": op, **kw}, ensure_ascii=False)
    req_b64 = base64.b64encode(req.encode("utf-8")).decode("ascii")
    script = (
        f'R=$(echo {req_b64} | base64 -d); '
        f"docker exec -i -w /app {CONTAINER} pdm run python /tmp/mina_ctl.py \"$R\""
    )
    out = ssh(script, timeout=timeout)
    for line in reversed(out.splitlines()):
        line = line.strip()
        if line.startswith("{"):
            try:
                return json.loads(line)
            except Exception:
                continue
    return {"ok": False, "error": "no_json", "raw": out[-200:]}


def bridge_health() -> dict:
    out = ssh(f"curl -s -m 6 {BRIDGE_URL_FNOS}/health")
    try:
        return json.loads(out.strip().splitlines()[-1])
    except Exception:
        return {"ok": False, "raw": out[-200:]}


def bridge_say(text: str, timeout=30) -> dict:
    body = json.dumps({"text": text}, ensure_ascii=False)
    body_b64 = base64.b64encode(body.encode("utf-8")).decode("ascii")
    script = (
        f'B=$(echo {body_b64} | base64 -d); '
        f'curl -s -m 20 -X POST {BRIDGE_URL_FNOS}/say -H "Content-Type: application/json" -d "$B"'
    )
    out = ssh(script, timeout=timeout)
    try:
        return json.loads(out.strip().splitlines()[-1])
    except Exception:
        return {"ok": False, "raw": out[-200:]}


if __name__ == "__main__":
    op = sys.argv[1] if len(sys.argv) > 1 else "list"
    kw = json.loads(sys.argv[2]) if len(sys.argv) > 2 else {}
    t0 = time.time()
    if op == "health":
        r = bridge_health()
    elif op == "say":
        r = bridge_say(str(kw.get("text", "")))
    else:
        r = mina(op, **kw)
    print(json.dumps({"ms": int((time.time() - t0) * 1000), **r}, ensure_ascii=False))
