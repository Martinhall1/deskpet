#!/usr/bin/env python3
"""XiaoGPT 认证冷却守卫（运行在 fnOS 主机，仅标准库）。

解决的问题：
- 同一个小米账号有多个 XiaoGPT 实例同时轮询/登录 → 反复触发密码登录与 OTP 验证码短信；
- 容器 token 失效后上游 `_retry` 会不断登录，每次登录失败还可能清空 `.mi.token`。

策略：
1. 启动时停止/禁用重复实例（只保留一个目标容器）；
2. 持续跟踪目标容器日志，一旦出现 Auth/OTP/Login failed 等认证失败特征，立即 `docker pause` 进入冷却，
   避免继续请求验证码；日志只记录事件与时间，不记录任何账号/口令/Token；
3. 冷却期间若检测到 `.mi.token` 被人工更新（mtime 变化），自动 `unpause` 恢复；
   否则保持暂停，等待人工处理一次即可。
"""
from __future__ import annotations

import argparse
import json
import os
import re
import subprocess
import sys
import threading
import time

AUTH_PATTERNS = re.compile(
    r"(Auth error|OTP|Login failed|Failed to send OTP|verification required|"
    r"Exception on login|Login auth failed|serviceLoginAuth2|验证码|登录取码)",
    re.IGNORECASE,
)


def sh(args, timeout=20):
    try:
        return subprocess.run(args, capture_output=True, text=True, timeout=timeout)
    except Exception as e:
        return subprocess.CompletedProcess(args, 1, "", str(e))


def log(event: str, **kw) -> None:
    rec = {"ts": time.strftime("%Y-%m-%d %H:%M:%S"), "event": event, **kw}
    line = json.dumps(rec, ensure_ascii=False)
    try:
        sys.stdout.write(line + "\n")
        sys.stdout.flush()
    except Exception:
        pass


class Guard:
    def __init__(self, args) -> None:
        self.args = args
        self.lock = threading.Lock()
        self.paused = False
        self.paused_at = 0.0
        self.token_mtime_at_pause = 0.0

    def token_mtime(self) -> float:
        try:
            return os.path.getmtime(self.args.token_file)
        except Exception:
            return 0.0

    def container_running(self) -> bool:
        r = sh(["docker", "inspect", "-f", "{{.State.Running}}", self.args.container])
        return r.returncode == 0 and r.stdout.strip() == "true"

    def container_paused(self) -> bool:
        r = sh(["docker", "inspect", "-f", "{{.State.Paused}}", self.args.container])
        return r.returncode == 0 and r.stdout.strip() == "true"

    def startup(self) -> None:
        # 只保留一个轮询实例，其他已暂停/历史实例全部停止并禁用自启
        for name in [x.strip() for x in self.args.stale_containers.split(",") if x.strip()]:
            if name == self.args.container:
                continue
            sh(["docker", "update", "--restart=no", name])
            r = sh(["docker", "inspect", "-f", "{{.State.Running}}", name])
            if r.returncode == 0 and r.stdout.strip() == "true":
                sh(["docker", "stop", "-t", "5", name])
                log("stop_stale_container", container=name)
            else:
                log("disable_stale_container", container=name)
        sh(["docker", "update", "--restart=unless-stopped", self.args.container])

    def pause_for_auth(self, sample: str) -> None:
        with self.lock:
            if self.paused:
                return
            m = self.token_mtime()
            if self.container_running() and not self.container_paused():
                sh(["docker", "pause", self.args.container], timeout=15)
                self.paused = True
                self.paused_at = time.time()
                self.token_mtime_at_pause = m
                log("auth_failure_pause", container=self.args.container,
                    token_mtime=m, reason=sample[:60])

    def maybe_resume(self) -> None:
        with self.lock:
            if not self.paused:
                return
            m = self.token_mtime()
            if m > self.token_mtime_at_pause + 0.5:
                sh(["docker", "unpause", self.args.container], timeout=15)
                self.paused = False
                log("token_updated_resume", container=self.args.container, token_mtime=m)
            elif self.args.max_pause_sec > 0 and time.time() - self.paused_at > self.args.max_pause_sec:
                sh(["docker", "unpause", self.args.container], timeout=15)
                self.paused = False
                log("cooldown_expired_resume_once", container=self.args.container)

    def follow_logs(self) -> None:
        since = time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime())
        cmd = ["docker", "logs", "--follow", "--since", since, "--tail", "0", self.args.container]
        while True:
            try:
                p = subprocess.Popen(cmd, stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                                     text=True, errors="replace", bufsize=1)
                assert p.stdout is not None
                for line in p.stdout:
                    if not self.paused and AUTH_PATTERNS.search(line or ""):
                        # 仅记录匹配类别，不落原始日志（避免包含账号等敏感信息）
                        self.pause_for_auth("auth_pattern")
                p.wait(timeout=5)
            except Exception as e:
                log("log_follow_error", err=type(e).__name__)
            time.sleep(3)

    def run(self) -> None:
        self.startup()
        threading.Thread(target=self.follow_logs, daemon=True).start()
        log("guard_started", container=self.args.container, stale=self.args.stale_containers)
        while True:
            try:
                self.maybe_resume()
                if self.paused:
                    pass
                else:
                    r = sh(["docker", "inspect", "-f", "{{.State.Running}}|{{.State.Paused}}", self.args.container])
                    if r.returncode == 0 and r.stdout.strip() == "false|false":
                        sh(["docker", "start", self.args.container])
                        log("restart_container", container=self.args.container)
            except Exception as e:
                log("loop_error", err=type(e).__name__)
            time.sleep(3)


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--container", default="xiaogpt-l15a")
    ap.add_argument("--stale-containers", default="xiaogpt-s12a,xiaogpt-l15a-deepseek")
    ap.add_argument("--token-file", default="/vol1/docker/volumes/xiaogpt-l15a-config/_data/.mi.token")
    ap.add_argument("--max-pause-sec", type=int, default=0,
                    help="0=认证失败后保持暂停直到人工更新 token；>0 冷却后允许再试一次")
    args = ap.parse_args()
    Guard(args).run()
    return 0


if __name__ == "__main__":
    sys.exit(main())
