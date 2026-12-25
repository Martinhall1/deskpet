#!/usr/bin/env python3
"""XiaoGPT 认证冷却守卫（运行在 fnOS 主机，仅标准库）。

职责：
- 只保留一个目标 XiaoGPT 实例（停止并禁用重复实例）；
- 跟踪目标容器日志，发现 Auth/OTP/Login failed 等认证失败特征立即 `docker pause` 进入冷却，
  避免上游 `_retry` 反复触发密码登录与验证码短信；
- 守卫自身重启后通过持久化状态文件恢复暂停状态，保证状态一致：
  * 容器仍暂停且 token 未变化 → 继续保持暂停，不重复触发任何登录；
  * 暂停期间 token 已更新（人工重新认证/注入有效 token）→ 自动 unpause 恢复；
  * 容器已被外部恢复运行 → 清理陈旧状态，不强行再暂停。
- 守卫自身不执行任何登录、不调用小米 API、不主动启动已退出容器（避免触发登录/验证码）。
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
        self.token_fp_at_pause = ""

    # ---------------- token 指纹与状态持久化（不读取/不落盘 token 内容） ----------------

    def token_fp(self) -> str:
        try:
            st = os.stat(self.args.token_file)
            if st.st_size <= 0:
                return ""
            return f"{st.st_mtime_ns}:{st.st_size}"
        except Exception:
            return ""

    def _load_state(self) -> dict:
        try:
            with open(self.args.state_file, encoding="utf-8") as f:
                d = json.load(f)
            return d if isinstance(d, dict) else {}
        except Exception:
            return {}

    def _save_state(self) -> None:
        try:
            d = {
                "paused": bool(self.paused),
                "paused_at": float(self.paused_at),
                "token_fp": self.token_fp_at_pause,
                "container": self.args.container,
            }
            tmp = self.args.state_file + ".tmp"
            with open(tmp, "w", encoding="utf-8") as f:
                json.dump(d, f, ensure_ascii=False)
                f.flush()
                os.fsync(f.fileno())
            os.replace(tmp, self.args.state_file)
            try:
                os.chmod(self.args.state_file, 0o600)
            except Exception:
                pass
        except Exception as e:
            log("state_save_error", err=type(e).__name__)

    def _clear_state(self) -> None:
        try:
            if os.path.exists(self.args.state_file):
                os.remove(self.args.state_file)
        except Exception:
            pass

    # ---------------- docker 状态查询 ----------------

    def container_running(self) -> bool:
        r = sh(["docker", "inspect", "-f", "{{.State.Running}}", self.args.container])
        return r.returncode == 0 and r.stdout.strip() == "true"

    def container_paused(self) -> bool:
        r = sh(["docker", "inspect", "-f", "{{.State.Paused}}", self.args.container])
        return r.returncode == 0 and r.stdout.strip() == "true"

    def _unpause_locked(self, reason: str) -> bool:
        r = sh(["docker", "unpause", self.args.container], timeout=15)
        if r.returncode != 0:
            log("unpause_failed", container=self.args.container, err=(r.stderr or "")[:80])
            return False
        self.paused = False
        self.paused_at = 0.0
        self.token_fp_at_pause = ""
        self._clear_state()
        log(reason, container=self.args.container, token_fp=self.token_fp())
        return True

    # ---------------- 启动与状态恢复 ----------------

    def startup(self) -> None:
        # 只保留一个轮询实例，其他历史/重复实例全部停止并禁用自启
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
        self.reconcile_state()

    def reconcile_state(self) -> None:
        """守卫重启/周期对账：保证内存 paused 状态与容器真实状态、token 指纹一致。"""
        with self.lock:
            state = self._load_state()
            st_paused = bool(state.get("paused"))
            st_fp = str(state.get("token_fp") or "")
            st_at = float(state.get("paused_at") or 0.0)
            actual_paused = self.container_paused()
            actual_running = self.container_running()
            cur_fp = self.token_fp()
            if actual_paused:
                if st_paused and st_fp and cur_fp and cur_fp != st_fp:
                    # 守卫停机期间 token 已更新：恢复运行
                    self.paused = True
                    self.token_fp_at_pause = st_fp
                    self.paused_at = st_at
                    self._unpause_locked("guard_restart_token_updated_resume")
                else:
                    # 恢复暂停态（无状态文件则接管现有暂停，不自动恢复避免再次触发登录）
                    self.paused = True
                    self.paused_at = st_at or time.time()
                    self.token_fp_at_pause = st_fp or cur_fp
                    self._save_state()
                    log("guard_state_restored_paused" if st_paused else "guard_adopt_existing_pause",
                        container=self.args.container, token_fp=self.token_fp_at_pause)
            else:
                if self.paused or st_paused:
                    log("guard_state_cleared_external_running", container=self.args.container,
                        running=actual_running)
                self.paused = False
                self.paused_at = 0.0
                self.token_fp_at_pause = ""
                self._clear_state()

    # ---------------- 暂停 / 恢复 ----------------

    def pause_for_auth(self, sample: str) -> None:
        with self.lock:
            if self.paused:
                return
            fp = self.token_fp()
            if self.container_running() and not self.container_paused():
                r = sh(["docker", "pause", self.args.container], timeout=15)
                if r.returncode != 0:
                    log("pause_failed", container=self.args.container, err=(r.stderr or "")[:80])
                    return
                self.paused = True
                self.paused_at = time.time()
                self.token_fp_at_pause = fp
                self._save_state()
                log("auth_failure_pause", container=self.args.container,
                    token_fp=fp, reason=sample[:60])

    def maybe_resume(self) -> None:
        with self.lock:
            if not self.paused:
                return
            if not self.container_paused():
                # 外部已恢复运行：清理状态，不同步硬暂停
                self.paused = False
                self.paused_at = 0.0
                self.token_fp_at_pause = ""
                self._clear_state()
                log("state_cleared_after_external_resume", container=self.args.container)
                return
            cur_fp = self.token_fp()
            if cur_fp and self.token_fp_at_pause and cur_fp != self.token_fp_at_pause:
                self._unpause_locked("token_updated_resume")
            elif cur_fp and not self.token_fp_at_pause:
                self._unpause_locked("token_appeared_resume")
            elif self.args.max_pause_sec > 0 and time.time() - self.paused_at > self.args.max_pause_sec:
                self._unpause_locked("cooldown_expired_resume_once")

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
        log("guard_started", container=self.args.container, stale=self.args.stale_containers,
            paused=self.paused, token_fp=self.token_fp_at_pause)
        while True:
            try:
                self.maybe_resume()
                # 周期对账：若被外部暂停/恢复，保证状态一致；不主动 start 容器（避免触发登录/验证码）
                if not self.paused and self.container_paused():
                    self.reconcile_state()
            except Exception as e:
                log("loop_error", err=type(e).__name__)
            time.sleep(3)


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--container", default="xiaogpt-l15a")
    ap.add_argument("--stale-containers", default="xiaogpt-s12a,xiaogpt-l15a-deepseek")
    ap.add_argument("--token-file", default="/vol1/docker/volumes/xiaogpt-l15a-config/_data/.mi.token")
    ap.add_argument("--state-file", default="/home/ander/.xiaogpt_guard_state.json")
    ap.add_argument("--max-pause-sec", type=int, default=0,
                    help="0=认证失败后保持暂停直到 token 更新；>0 冷却后允许再试一次")
    args = ap.parse_args()
    Guard(args).run()
    return 0


if __name__ == "__main__":
    sys.exit(main())
