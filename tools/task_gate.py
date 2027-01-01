#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""任务契约与证据门禁；PASS 只能由本模块执行命令后产生。"""
from __future__ import annotations

import argparse
import hashlib
import json
import os
import re
import subprocess
import sys
import time
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
PHASE_TARGET = {"red": "REPRODUCED", "local": "LOCAL_PASS", "physical": "PHYSICAL_PASS", "final": "ACCEPTED"}
STATE_RANK = {"DEFINED": 0, "REPRODUCED": 1, "LOCAL_PASS": 2, "PHYSICAL_PASS": 3, "ACCEPTED": 4}
PASS_STATES = {"LOCAL_PASS", "PHYSICAL_PASS", "ACCEPTED"}


class GateError(RuntimeError):
    def __init__(self, code, message):
        super().__init__(message)
        self.code = code


def _canonical(value):
    return json.dumps(value, ensure_ascii=False, sort_keys=True, separators=(",", ":"))


def _write_json(path, value):
    path.parent.mkdir(parents=True, exist_ok=True)
    tmp = path.with_suffix(path.suffix + ".tmp")
    tmp.write_text(json.dumps(value, ensure_ascii=False, indent=2), encoding="utf-8")
    os.replace(tmp, path)


class TaskGate:
    def __init__(self, root=ROOT):
        self.root = Path(root).resolve()

    def _validate_task_id(self, task_id):
        if not re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9_-]*", task_id or ""):
            raise GateError("invalid_task_id", "task_id 只能包含字母、数字、下划线和连字符")

    def _contract_path(self, task_id, attempt):
        self._validate_task_id(task_id)
        if not isinstance(attempt, int) or isinstance(attempt, bool) or attempt < 1:
            raise GateError("invalid_attempt", "attempt 必须是正整数")
        return self.root / "task_contracts" / f"{task_id}.attempt-{attempt}.json"

    def _state_path(self, task_id, attempt):
        return self.root / ".dev" / "task_gate" / task_id / f"attempt-{attempt}.json"

    def _evidence_dir(self, task_id, attempt):
        return self.root / "tools" / "output" / "task_gate" / task_id / f"attempt-{attempt}"

    def _safe_path(self, relative):
        if not isinstance(relative, str) or not relative or Path(relative).is_absolute():
            raise GateError("invalid_contract", f"路径必须是仓库内相对路径: {relative}")
        path = (self.root / relative).resolve()
        try:
            path.relative_to(self.root)
        except ValueError:
            raise GateError("invalid_contract", f"路径越出仓库: {relative}")
        return path

    def _digest(self, relative):
        path = self._safe_path(relative)
        if not path.exists():
            return None
        h = hashlib.sha256()
        if path.is_file():
            h.update(path.read_bytes())
        else:
            for item in sorted(p for p in path.rglob("*") if p.is_file()):
                h.update(item.relative_to(path).as_posix().encode("utf-8"))
                h.update(b"\0")
                h.update(item.read_bytes())
        return h.hexdigest()

    def _snapshot(self, contract):
        return {
            "production": {p: self._digest(p) for p in contract["allowed_changes"]},
            "config": {p: self._digest(p) for p in contract["fixed_config_paths"]},
            "acceptance": {p: self._digest(p) for p in contract["acceptance"]["test_paths"]},
        }

    def _load_contract(self, task_id, attempt):
        path = self._contract_path(task_id, attempt)
        try:
            contract = json.loads(path.read_text(encoding="utf-8"))
        except Exception as exc:
            raise GateError("contract_missing", f"任务契约不存在或不可读: {path}") from exc
        self._validate_contract(contract, task_id, attempt)
        return contract

    def _validate_contract(self, c, task_id, attempt):
        if c.get("task_id") != task_id or c.get("attempt") != attempt:
            raise GateError("invalid_contract", "契约文件名与 task_id/attempt 不一致")
        for key in ("user_problem", "observable_goal", "current_evidence", "hypothesis", "restore"):
            if not isinstance(c.get(key), str) or not c[key].strip():
                raise GateError("invalid_contract", f"缺少必填字段 {key}")
        for key in ("non_goals", "allowed_changes"):
            if not isinstance(c.get(key), list) or not c[key] or not all(isinstance(v, str) and v for v in c[key]):
                raise GateError("invalid_contract", f"{key} 必须是非空路径/文本列表")
        if not isinstance(c.get("fixed_config"), dict) or not isinstance(c.get("fixed_config_paths"), list):
            raise GateError("invalid_contract", "fixed_config/fixed_config_paths 格式错误")
        acceptance = c.get("acceptance")
        if not isinstance(acceptance, dict):
            raise GateError("invalid_contract", "缺少 acceptance")
        if not acceptance.get("red_pattern") or not isinstance(acceptance.get("test_paths"), list) or not acceptance["test_paths"]:
            raise GateError("invalid_contract", "acceptance.red_pattern/test_paths 必填")
        self._validate_command(acceptance.get("command"), "command")
        for key in ("physical_command", "final_command"):
            if key in acceptance:
                self._validate_command(acceptance[key], key)
        timeout = acceptance.get("timeout_seconds", 300)
        if not isinstance(timeout, (int, float)) or isinstance(timeout, bool) or not 0 < timeout <= 3600:
            raise GateError("invalid_contract", "acceptance.timeout_seconds 必须在 (0, 3600] 内")
        for command in acceptance.get("regression_commands", []):
            self._validate_command(command, "regression_commands")
        expected_evidence = f"tools/output/task_gate/{task_id}/attempt-{attempt}"
        if c.get("evidence_root") != expected_evidence:
            raise GateError("invalid_contract", f"evidence_root 必须为 {expected_evidence}")
        budget = c.get("budget")
        if not isinstance(budget, dict) or not isinstance(budget.get("cloud_calls"), bool):
            raise GateError("invalid_contract", "budget.cloud_calls 必须是布尔值")
        cap = budget.get("cap_cny")
        if not isinstance(cap, (int, float)) or isinstance(cap, bool) or cap < 0:
            raise GateError("invalid_contract", "budget.cap_cny 必须是非负数")
        if budget["cloud_calls"] != (cap > 0) or c["fixed_config"].get("cloud_calls", budget["cloud_calls"]) != budget["cloud_calls"]:
            raise GateError("invalid_contract", "fixed_config 与 budget 的云端授权/预算不一致")
        requires = c.get("requires")
        if not isinstance(requires, dict):
            raise GateError("invalid_contract", "requires 必须是对象")
        for required_task, requirement in requires.items():
            self._validate_task_id(required_task)
            if required_task == task_id or not isinstance(requirement, dict):
                raise GateError("invalid_contract", "依赖任务不能是自身且格式必须为对象")
            if requirement.get("attempt", 0) < 1 or requirement.get("state") not in STATE_RANK:
                raise GateError("invalid_contract", "依赖任务 attempt/state 无效")
        groups = [c["allowed_changes"], c["fixed_config_paths"], acceptance["test_paths"]]
        flattened = [p for group in groups for p in group]
        if len(flattened) != len(set(flattened)):
            raise GateError("invalid_contract", "生产、配置、验收路径不能重叠")
        for path in flattened:
            self._safe_path(path)

    def _validate_command(self, command, label):
        if not isinstance(command, list) or not command or not all(isinstance(v, str) and v for v in command):
            raise GateError("invalid_contract", f"{label} 必须是参数数组，禁止 shell 字符串")
        if command[0] != "{python}":
            raise GateError("invalid_contract", f"{label} 当前仅允许 {{python}} 启动的本地测试入口")

    def _load_state(self, task_id, attempt):
        path = self._state_path(task_id, attempt)
        try:
            return json.loads(path.read_text(encoding="utf-8"))
        except FileNotFoundError:
            return None
        except Exception as exc:
            raise GateError("state_unreadable", f"门禁状态不可读: {path}") from exc

    def start(self, task_id, attempt):
        if self._state_path(task_id, attempt).exists():
            raise GateError("duplicate_attempt", "该 attempt 已开始，禁止覆盖；请使用新 attempt")
        evidence = self._evidence_dir(task_id, attempt)
        if evidence.exists() and any(evidence.iterdir()):
            raise GateError("duplicate_attempt", "该 attempt 已有证据，禁止覆盖；请使用新 attempt")
        contract = self._load_contract(task_id, attempt)
        now = time.strftime("%Y-%m-%d %H:%M:%S")
        state = {
            "task_id": task_id,
            "attempt": attempt,
            "contract_sha256": hashlib.sha256(_canonical(contract).encode("utf-8")).hexdigest(),
            "initial_snapshot": self._snapshot(contract),
            "state": "DEFINED",
            "consecutive_failures": 0,
            "events": [],
            "created_at": now,
            "updated_at": now,
        }
        evidence.mkdir(parents=True, exist_ok=True)
        _write_json(self._state_path(task_id, attempt), state)
        return self.verdict(task_id, attempt)

    def _contract_and_state(self, task_id, attempt, require_started=True):
        state = self._load_state(task_id, attempt)
        if state is None:
            if require_started:
                raise GateError("contract_not_started", "先执行 gate start；没有契约状态不能执行受保护操作")
            return None, None
        contract = self._load_contract(task_id, attempt)
        return contract, state

    def _check_fresh(self, contract, state):
        current_hash = hashlib.sha256(_canonical(contract).encode("utf-8")).hexdigest()
        if current_hash != state["contract_sha256"]:
            raise GateError("contract_changed_new_attempt_required", "契约已变化，当前 attempt 失效")
        current = self._snapshot(contract)
        status = state["state"]
        if status == "DEFINED":
            for key in ("production", "config"):
                if current[key] != state["initial_snapshot"][key]:
                    raise GateError("change_before_red", "红测前生产代码或固定配置已变化")
        elif status == "REPRODUCED":
            if current["acceptance"] != state["red_snapshot"]["acceptance"]:
                raise GateError("acceptance_changed", "红测后验收测试发生变化，当前 attempt 失效")
            if current["config"] != state["red_snapshot"]["config"]:
                raise GateError("fixed_config_changed", "红测后固定配置发生变化，当前 attempt 失效")
        elif status in PASS_STATES and current != state["pass_snapshot"]:
            raise GateError("evidence_stale_new_attempt_required", "代码/配置/验收已变化，PASS 失效，必须使用新 attempt")
        return current

    def verdict(self, task_id, attempt):
        contract, state = self._contract_and_state(task_id, attempt, require_started=False)
        if state is None:
            return self._public(task_id, attempt, "DEFINED", "NOT_TESTED", ["red_reproduction_not_recorded"], 0, [])
        reasons = []
        effective = state["state"]
        try:
            self._check_fresh(contract, state)
        except GateError as exc:
            effective = "BLOCKED"
            reasons.append(exc.code)
        if effective == "BLOCKED" and not reasons:
            reasons.append("hypothesis_blocked")
        if effective == "DEFINED" and not reasons:
            reasons.append("red_reproduction_not_recorded")
        if effective == "REPRODUCED" and not state["consecutive_failures"] and not reasons:
            reasons.append("local_pass_not_recorded")
        if effective in PASS_STATES:
            result = "PASS"
        elif effective == "BLOCKED":
            result = "BLOCKED"
        elif state["consecutive_failures"]:
            result = "FAIL"
        else:
            result = "NOT_TESTED"
        return self._public(task_id, attempt, effective, result, reasons,
                            state["consecutive_failures"], state["events"],
                            physical=effective in {"PHYSICAL_PASS", "ACCEPTED"}, accepted=effective == "ACCEPTED")

    def _public(self, task_id, attempt, state, verdict, reasons, failures, events, physical=False, accepted=False):
        return {
            "task_id": task_id,
            "attempt": attempt,
            "state": state,
            "verdict": verdict,
            "reasons": reasons,
            "physical_pass": physical,
            "accepted": accepted,
            "consecutive_failures": failures,
            "events": events,
        }

    def _commands(self, contract, phase):
        acceptance = contract["acceptance"]
        if phase in ("red", "local"):
            commands = [acceptance["command"]]
            if phase == "local":
                commands += acceptance.get("regression_commands", [])
            return commands
        key = "physical_command" if phase == "physical" else "final_command"
        command = acceptance.get(key)
        if not command:
            raise GateError(f"{phase}_command_required", f"契约未定义 {key}，不能人工声明通过")
        return [command]

    def _execute(self, task_id, attempt, phase, commands, timeout):
        evidence = self._evidence_dir(task_id, attempt)
        evidence.mkdir(parents=True, exist_ok=True)
        state = self._load_state(task_id, attempt)
        index = len(state["events"])
        stdout_path = evidence / f"{index:02d}_{phase}.stdout.txt"
        stderr_path = evidence / f"{index:02d}_{phase}.stderr.txt"
        stdout_parts, stderr_parts, runs = [], [], []
        env = os.environ.copy()
        env.update({"DESKPET_GATE_TASK": task_id, "DESKPET_GATE_ATTEMPT": str(attempt),
                    "DESKPET_GATE_PHASE": phase, "DESKPET_GATE_ACTIVE": "1"})
        started = time.monotonic()
        for command in commands:
            actual = [sys.executable if part == "{python}" else part for part in command]
            stdout_parts.append("$ " + " ".join(actual) + "\n")
            try:
                result = subprocess.run(actual, cwd=self.root, text=True, capture_output=True,
                                        errors="replace", timeout=timeout, env=env)
                code = result.returncode
                out, err = result.stdout or "", result.stderr or ""
            except subprocess.TimeoutExpired as exc:
                code = 124
                out = (exc.stdout or b"").decode(errors="replace") if isinstance(exc.stdout, bytes) else (exc.stdout or "")
                err = f"TIMEOUT after {timeout}s"
            except OSError as exc:
                code, out, err = 127, "", str(exc)
            stdout_parts.append(out)
            stderr_parts.append(err)
            runs.append({"command": command, "exit_code": code})
            if code != 0:
                break
        stdout_path.write_text("".join(stdout_parts), encoding="utf-8")
        stderr_path.write_text("".join(stderr_parts), encoding="utf-8")
        return {
            "phase": phase,
            "at": time.strftime("%Y-%m-%d %H:%M:%S"),
            "duration_s": round(time.monotonic() - started, 3),
            "commands": runs,
            "stdout_path": str(stdout_path),
            "stderr_path": str(stderr_path),
        }

    def _finish_event(self, task_id, attempt, record, event, **updates):
        record["events"].append(event)
        record.update(updates)
        record["updated_at"] = time.strftime("%Y-%m-%d %H:%M:%S")
        _write_json(self._state_path(task_id, attempt), record)

    def run_phase(self, task_id, attempt, phase):
        if phase not in PHASE_TARGET:
            raise GateError("invalid_phase", "只允许 red/local/physical/final；没有人工 PASS 入口")
        contract, state = self._contract_and_state(task_id, attempt)
        if state["state"] == "BLOCKED":
            raise GateError("hypothesis_blocked", "同一假设已连续失败三次，必须更换假设并使用新 attempt")
        expected_previous = {"red": "DEFINED", "local": "REPRODUCED", "physical": "LOCAL_PASS", "final": "PHYSICAL_PASS"}
        if state["state"] != expected_previous[phase]:
            code = {"local": "red_required", "physical": "local_pass_required", "final": "physical_pass_required"}.get(phase, "invalid_transition")
            raise GateError(code, f"{phase} 不允许从 {state['state']} 跃迁")
        current = self._check_fresh(contract, state)
        if phase == "physical":
            self._check_prerequisites(contract)
        if phase == "red":
            for path in contract["acceptance"]["test_paths"]:
                if not self._safe_path(path).is_file():
                    raise GateError("test_evidence_missing", f"红测文件不存在: {path}")
        commands = self._commands(contract, phase)
        event = self._execute(task_id, attempt, phase, commands, contract["acceptance"].get("timeout_seconds", 300))
        combined = Path(event["stdout_path"]).read_text(encoding="utf-8") + Path(event["stderr_path"]).read_text(encoding="utf-8")
        codes = [run["exit_code"] for run in event["commands"]]
        if phase == "red":
            if codes == [0]:
                self._finish_event(task_id, attempt, state, event, verdict_reason="red_not_reproduced")
                raise GateError("red_not_reproduced", "测试已经通过，不能作为修复前红测")
            if not re.search(contract["acceptance"]["red_pattern"], combined, re.MULTILINE):
                self._finish_event(task_id, attempt, state, event, verdict_reason="red_mechanism_mismatch")
                raise GateError("red_mechanism_mismatch", "失败输出不符合契约指定的故障机制")
            self._finish_event(task_id, attempt, state, event, state="REPRODUCED", red_snapshot=current,
                               consecutive_failures=0, verdict_reason=None)
            return self.verdict(task_id, attempt)
        if any(code != 0 for code in codes):
            failures = state["consecutive_failures"] + 1
            next_state = "BLOCKED" if failures >= 3 else state["state"]
            reason = "hypothesis_blocked" if failures >= 3 else f"{phase}_failed"
            self._finish_event(task_id, attempt, state, event, state=next_state,
                               consecutive_failures=failures, verdict_reason=reason)
            raise GateError(reason, f"{phase} 命令失败；原始输出已保留，连续失败 {failures}/3")
        if phase == "local" and current["production"] == state["red_snapshot"]["production"]:
            failures = state["consecutive_failures"] + 1
            self._finish_event(task_id, attempt, state, event, consecutive_failures=failures,
                               verdict_reason="no_production_change")
            raise GateError("no_production_change", "生产代码未变化，禁止把偶然转绿当作修复")
        self._finish_event(task_id, attempt, state, event, state=PHASE_TARGET[phase],
                           pass_snapshot=current, consecutive_failures=0, verdict_reason=None)
        return self.verdict(task_id, attempt)

    def _check_prerequisites(self, contract):
        for task_id, requirement in contract["requires"].items():
            verdict = self.verdict(task_id, requirement["attempt"])
            if STATE_RANK.get(verdict["state"], -1) < STATE_RANK[requirement["state"]]:
                raise GateError("prerequisite_not_met",
                                f"依赖 {task_id}@{requirement['attempt']} 未达到 {requirement['state']}")

    def authorize(self, task_id, attempt, operation, phase=None):
        verdict = self.verdict(task_id, attempt)
        if verdict["state"] == "BLOCKED":
            raise GateError(verdict["reasons"][0], "当前 attempt 已失效或被阻断")
        state = verdict["state"]
        if operation == "build":
            pass
        elif operation == "device":
            if STATE_RANK[state] < STATE_RANK["LOCAL_PASS"] and not (phase == "red" and state == "DEFINED"):
                raise GateError("local_pass_required", "设备操作前必须 LOCAL_PASS；物理红测只能由 gate red 启动")
        elif operation == "cloud":
            if state != "LOCAL_PASS":
                raise GateError("local_pass_required", "真实云端只能作为 LOCAL_PASS 后的物理测量阶段执行")
            contract = self._load_contract(task_id, attempt)
            if not contract["budget"]["cloud_calls"] or contract["budget"]["cap_cny"] <= 0:
                raise GateError("cloud_not_authorized", "任务契约未授权真实云端或预算为零")
            self._check_prerequisites(contract)
        else:
            raise GateError("invalid_operation", "受保护操作仅支持 build/device/cloud")
        return {"allowed": True, "task_id": task_id, "attempt": attempt, "operation": operation, "state": state}

    def authorize_from_env(self, operation):
        task_id = os.environ.get("DESKPET_GATE_TASK")
        raw_attempt = os.environ.get("DESKPET_GATE_ATTEMPT")
        if os.environ.get("DESKPET_GATE_ACTIVE") != "1" or not task_id or not raw_attempt:
            raise GateError("gate_context_required", "真实受保护操作必须由 gate 命令启动，禁止直接调用")
        try:
            attempt = int(raw_attempt)
        except ValueError as exc:
            raise GateError("gate_context_required", "门禁 attempt 环境变量无效") from exc
        return self.authorize(task_id, attempt, operation, os.environ.get("DESKPET_GATE_PHASE"))


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    sub = parser.add_subparsers(dest="cmd", required=True)
    for name in ("start", "red", "local", "physical", "final", "verdict"):
        p = sub.add_parser(name)
        p.add_argument("task_id")
        p.add_argument("--attempt", type=int, default=1)
    p = sub.add_parser("authorize")
    p.add_argument("task_id")
    p.add_argument("--attempt", type=int, default=1)
    p.add_argument("--operation", choices=["build", "device", "cloud"], required=True)
    p.add_argument("--phase", choices=list(PHASE_TARGET))
    args = parser.parse_args(argv)
    gate = TaskGate()
    try:
        if args.cmd == "start":
            result = gate.start(args.task_id, args.attempt)
        elif args.cmd == "verdict":
            result = gate.verdict(args.task_id, args.attempt)
        elif args.cmd == "authorize":
            result = gate.authorize(args.task_id, args.attempt, args.operation, args.phase)
        else:
            result = gate.run_phase(args.task_id, args.attempt, args.cmd)
        print(json.dumps({"ok": True, **result}, ensure_ascii=False, indent=2))
        return 0
    except GateError as exc:
        print(json.dumps({"ok": False, "error": exc.code, "message": str(exc)}, ensure_ascii=False, indent=2))
        return 3


if __name__ == "__main__":
    sys.exit(main())
