#!/usr/bin/env python3
"""小爱音箱主动播报轻量适配器（运行在 fnOS 主机，仅标准库）。

目标：
- 复用现有 XiaoGPT 容器内的小米认证（miservice MiAccount/MiNAService）与 token；
- 对外提供独立 HTTP 接口 POST /say {text}，供手机端朵朵调用；
- 诚实回执：accepted=已交给小爱服务；playing/done 无法确认时返回 unknown，不伪造。

设计：在 XiaoGPT 容器内以 `pdm run python -` 常驻一个 worker 子进程（JSON 行协议），
不在上游 XiaoGPT 源码里做任何改动，也不修改容器镜像。

用法：
  python3 tts_bridge.py --port 18791 --container xiaogpt-l15a --hardware L15A \
      [--mi-did <did>] [--bridge-token <token>]

接口：
  GET  /health   -> 桥接与 worker 状态（不含任何 token / 账号 / 设备完整 ID）
  POST /say      -> {"text": "...", "dedupe_key": "..."}  （可选 Header: X-Bridge-Token）
  POST /reload   -> 重新初始化 worker（小米重新认证后可手动重试）
"""
from __future__ import annotations

import argparse
import json
import select
import subprocess
import sys
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

WORKER_SRC = r'''
import asyncio, json, os, sys

async def main():
    from aiohttp import ClientSession
    from miservice import MiAccount, MiNAService
    init_line = sys.stdin.readline()
    try:
        init = json.loads(init_line or "{}")
    except Exception:
        init = {}
    hardware = str(init.get("hardware") or "LX06")
    mi_did = str(init.get("mi_did") or "")
    token_path = os.getenv("XIAOGPT_MI_TOKEN_PATH") or os.path.expanduser("~/.mi.token")

    def load_token():
        try:
            with open(token_path, encoding="utf-8") as f:
                d = json.load(f)
            return d if isinstance(d, dict) and "micoapi" in d else None
        except Exception:
            return None

    class NoWriteStore:
        async def load_token(self):
            return None
        async def save_token(self, token=None):
            # 只读复用主容器 token：绝不删除/覆盖 .mi.token，避免主实例被踢下线
            return None

    class ReadOnlyAccount(MiAccount):
        async def login(self, sid):
            # 禁止独立登录/发送 OTP 验证码；token 失效直接报错，由主 XiaoGPT 容器刷新
            self._login_error = "login_disabled_bridge_readonly"
            self.token = None
            return False

    session = ClientSession()
    try:
        account = ReadOnlyAccount(session, "", "", token_path)
        account.token_store = NoWriteStore()
        mina = MiNAService(account)

        async def refresh_token():
            t = load_token()
            account.token = t
            return t

        tok = await refresh_token()
        if not tok:
            print(json.dumps({"ready": False, "error": "token_missing_or_incomplete"}), flush=True)
            return
        try:
            devices = await asyncio.wait_for(mina.device_list(), timeout=12)
        except Exception as e:
            print(json.dumps({"ready": False, "error": (type(e).__name__ + ":" + str(e))[:160]}), flush=True)
            return
        device_id = ""
        for h in (devices or []):
            if mi_did:
                if str(h.get("miotDID", "")) == mi_did:
                    device_id = str(h.get("deviceID", ""))
                    break
            elif h.get("hardware", "") == hardware:
                device_id = str(h.get("deviceID", ""))
                break
        if not device_id:
            print(json.dumps({"ready": False, "error": "no_device_for_" + hardware}), flush=True)
            return
        print(json.dumps({"ready": True, "hardware": hardware, "device_tail": device_id[-4:]}), flush=True)
        for line in sys.stdin:
            line = line.strip()
            if not line:
                continue
            try:
                req = json.loads(line)
            except Exception:
                continue
            rid = req.get("id")
            text = str(req.get("text", "")).strip()
            if not text:
                print(json.dumps({"id": rid, "ok": False, "error": "empty_text"}), flush=True)
                continue
            await refresh_token()
            try:
                await asyncio.wait_for(mina.text_to_speech(device_id, text), timeout=12)
                print(json.dumps({"id": rid, "ok": True, "status": "accepted",
                                  "playing": "unknown", "done": "unknown"}), flush=True)
            except asyncio.TimeoutError:
                print(json.dumps({"id": rid, "ok": False, "error": "mi_timeout"}), flush=True)
            except Exception as e:
                print(json.dumps({"id": rid, "ok": False,
                                  "error": (type(e).__name__ + ":" + str(e))[:160]}), flush=True)
    finally:
        try:
            await session.close()
        except Exception:
            pass

asyncio.run(main())
'''


class Worker:
    def __init__(self, container: str, hardware: str, mi_did: str) -> None:
        self.container = container
        self.hardware = hardware
        self.mi_did = mi_did
        self.proc = None
        self.lock = threading.Lock()
        self.ready = False
        self.info = {}
        self.last_error = "not_started"
        self.seq = 0

    def start(self) -> None:
        with self.lock:
            self._start_locked()

    def _start_locked(self) -> None:
        self._kill_locked()
        self.ready = False
        self.info = {}
        cmd = ["docker", "exec", "-i", "-w", "/app", self.container, "pdm", "run", "python", "/tmp/duoduo_tts_worker.py"]
        try:
            # 先写入 worker 文件（不能把脚本和 JSON 请求混在 stdin：python - 会先读到 EOF）
            subprocess.run(
                ["docker", "exec", "-i", self.container, "sh", "-c", "cat > /tmp/duoduo_tts_worker.py"],
                input=WORKER_SRC, text=True, timeout=15, check=True,
                stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
            )
            self.proc = subprocess.Popen(
                cmd, stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                stderr=subprocess.DEVNULL, text=True, bufsize=1,
            )
        except Exception as e:
            self.last_error = f"spawn_fail:{type(e).__name__}"
            return
        assert self.proc.stdin is not None and self.proc.stdout is not None
        self.proc.stdin.write(json.dumps({"hardware": self.hardware, "mi_did": self.mi_did}) + "\n")
        self.proc.stdin.flush()
        line = self._read_line(25.0)
        if line is None:
            self.last_error = "worker_start_timeout"
            self._kill_locked()
            return
        try:
            o = json.loads(line)
        except Exception:
            self.last_error = "worker_bad_output"
            self._kill_locked()
            return
        if o.get("ready"):
            self.ready = True
            self.info = o
            self.last_error = ""
        else:
            self.last_error = str(o.get("error", "not_ready"))[:160]
            self._kill_locked()

    def _read_line(self, timeout_s: float) -> str | None:
        if self.proc is None or self.proc.stdout is None:
            return None
        end = time.time() + timeout_s
        while time.time() < end:
            remain = max(0.0, end - time.time())
            try:
                r, _, _ = select.select([self.proc.stdout], [], [], remain)
            except Exception:
                return None
            if r:
                line = self.proc.stdout.readline()
                if not line:
                    return None
                return line.strip()
        return None

    def _kill_locked(self) -> None:
        p = self.proc
        self.proc = None
        if p is not None:
            try:
                p.kill()
            except Exception:
                pass
            try:
                p.wait(timeout=3)
            except Exception:
                pass

    def say(self, text: str) -> dict:
        # worker 只读 token、不会触发登录：容器重启/worker 退出时可直接安全重启恢复
        if not self.ready or self.proc is None or self.proc.poll() is not None:
            self.start()
            if not self.ready:
                return {"ok": False, "error": self.last_error or "worker_not_ready"}
        self.seq += 1
        rid = f"r{self.seq}"
        with self.lock:
            try:
                self.proc.stdin.write(json.dumps({"id": rid, "text": text}) + "\n")
                self.proc.stdin.flush()
            except Exception as e:
                self.last_error = f"write_fail:{type(e).__name__}"
                return {"ok": False, "error": self.last_error}
            line = self._read_line(16.0)
        if line is None:
            self.last_error = "worker_no_response"
            self._kill_locked()
            self.ready = False
            return {"ok": False, "error": "worker_no_response"}
        try:
            o = json.loads(line)
        except Exception:
            return {"ok": False, "error": "worker_bad_output"}
        if o.get("ok"):
            return {"ok": True, "status": "accepted", "playing": "unknown", "done": "unknown"}
        return {"ok": False, "error": str(o.get("error", "say_failed"))[:160]}

    def state(self) -> dict:
        alive = bool(self.proc is not None and self.proc.poll() is None)
        return {
            "ready": self.ready, "worker_alive": alive,
            "hardware": self.info.get("hardware", self.hardware),
            "device_tail": self.info.get("device_tail", ""),
            "last_error": self.last_error,
        }


def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("--port", type=int, default=18791)
    ap.add_argument("--host", default="0.0.0.0")
    ap.add_argument("--container", default="xiaogpt-l15a")
    ap.add_argument("--hardware", default="L15A")
    ap.add_argument("--mi-did", default="")
    ap.add_argument("--bridge-token", default="")
    args = ap.parse_args()

    worker = Worker(args.container, args.hardware, args.mi_did)
    worker.start()
    print(json.dumps({"event": "bridge_start", "port": args.port, "container": args.container,
                      "state": worker.state()}, ensure_ascii=False), flush=True)

    def monitor() -> None:
        """容器重启/worker 退出后自动恢复（只读 token，不会触发登录或验证码）。"""
        while True:
            time.sleep(20)
            try:
                dead = worker.proc is None or worker.proc.poll() is not None
                if not worker.ready or dead:
                    worker.start()
                    print(json.dumps({"event": "bridge_worker_recover", "state": worker.state()},
                                     ensure_ascii=False), flush=True)
            except Exception:
                pass

    threading.Thread(target=monitor, daemon=True).start()

    class Handler(BaseHTTPRequestHandler):
        def log_message(self, fmt, *a):  # noqa: A003 - silence default stderr access log with tokens
            return

        def _send(self, code: int, obj: dict) -> None:
            data = json.dumps(obj, ensure_ascii=False).encode("utf-8")
            self.send_response(code)
            self.send_header("Content-Type", "application/json; charset=utf-8")
            self.send_header("Content-Length", str(len(data)))
            self.end_headers()
            self.wfile.write(data)

        def _auth_ok(self) -> bool:
            if not args.bridge_token:
                return True
            return self.headers.get("X-Bridge-Token", "") == args.bridge_token

        def do_GET(self):  # noqa: N802
            if self.path.split("?")[0] != "/health":
                self._send(404, {"ok": False, "error": "not_found"})
                return
            self._send(200, {"ok": True, "service": "duoduo-xiaomi-tts-bridge",
                             "container": args.container, "state": worker.state()})

        def do_POST(self):  # noqa: N802
            path = self.path.split("?")[0]
            if not self._auth_ok():
                self._send(401, {"ok": False, "error": "unauthorized"})
                return
            if path == "/reload":
                worker.start()
                self._send(200, {"ok": worker.ready, "state": worker.state()})
                return
            if path != "/say":
                self._send(404, {"ok": False, "error": "not_found"})
                return
            try:
                n = int(self.headers.get("Content-Length", "0"))
            except Exception:
                n = 0
            if n <= 0 or n > 8192:
                self._send(400, {"ok": False, "error": "bad_body"})
                return
            try:
                body = json.loads(self.rfile.read(n).decode("utf-8"))
            except Exception:
                self._send(400, {"ok": False, "error": "bad_json"})
                return
            text = str(body.get("text", "")).strip()
            if not text:
                self._send(400, {"ok": False, "error": "empty_text"})
                return
            if len(text) > 300:
                self._send(400, {"ok": False, "error": "text_too_long"})
                return
            r = worker.say(text)
            if r.get("ok"):
                self._send(200, {"ok": True, "status": "accepted", "accepted": True,
                                 "playing": "unknown", "done": "unknown",
                                 "device_tail": worker.info.get("device_tail", "")})
            else:
                self._send(503, {"ok": False, "status": "not_accepted", "error": r.get("error", "failed"),
                                 "playing": "unknown", "done": "unknown"})

    srv = ThreadingHTTPServer((args.host, args.port), Handler)
    try:
        srv.serve_forever()
    except KeyboardInterrupt:
        pass
    finally:
        worker._kill_locked()
        srv.server_close()


if __name__ == "__main__":
    main()
