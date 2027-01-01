# -*- coding: utf-8 -*-
"""Phase 10.8 独立云端预算账本；只管理本地 JSON，不发起云端请求。"""
import argparse
import json
import math
import os
import sys
import threading
import time
import uuid
from contextlib import contextmanager
from pathlib import Path

TOOLS = Path(__file__).resolve().parents[1]
if str(TOOLS) not in sys.path:
    sys.path.insert(0, str(TOOLS))
from phase94 import budget as budget94  # noqa: E402

LEDGER = TOOLS / "output" / "p108" / "budget.json"
CAP_CNY = 20.0
FIRST_RESERVE_CNY = 0.60
FIRST_RUN = {
    "max_sessions": 1,
    "max_turns": 2,
    "max_input_audio_s": 8,
    "max_output_audio_s": 16,
    "max_total_audio_s": 24,
    "session_wall_s": 60,
    "first_reserve_cny": FIRST_RESERVE_CNY,
}

# 同一路径的多个实例共用线程锁；文件锁同时保护多个 CLI 进程。
_locks = {}
_locks_guard = threading.Lock()


class BudgetError(Exception):
    def __init__(self, code, message):
        super().__init__(message)
        self.code = code


def _thread_lock(path):
    key = os.path.normcase(str(path.resolve()))
    with _locks_guard:
        return _locks.setdefault(key, threading.Lock())


def _new_ledger():
    return {
        "version": 1,
        "phase": "10.8",
        "budget_total_cny": CAP_CNY,
        "cap_cny": CAP_CNY,
        "spent_cny": 0.0,
        "reserved_cny": 0.0,
        "reservations": [],
        "calls": [],
        "moves": [],
        "free_quota_applied": False,
    }


def _amount(value, name, positive=False):
    try:
        number = float(value)
    except (TypeError, ValueError):
        raise BudgetError("invalid_argument", "%s 必须是数字" % name)
    if not math.isfinite(number) or number < 0 or (positive and number <= 0):
        raise BudgetError("invalid_argument", "%s 超出有效范围" % name)
    return round(number, 6)


def _run_spent(d):
    return round(sum(float(c.get("est_cny", 0.0)) for c in d["calls"]), 6)


def _validate(d):
    if d.get("version") != 1 or abs(float(d.get("cap_cny", 0)) - CAP_CNY) > 1e-9:
        raise BudgetError("ledger_invalid", "账本版本或 20 元固定上限不符")
    for key in ("reservations", "calls", "moves"):
        if not isinstance(d.get(key), list):
            raise BudgetError("ledger_invalid", "账本字段 %s 损坏" % key)
    run_spent = _run_spent(d)
    reserved = round(float(d.get("reserved_cny", 0.0)), 6)
    replay = budget94._reserved_from_moves(d)
    if (reserved < 0 or abs(reserved - replay) > 1e-6 or
            abs(float(d.get("spent_cny", -1)) - run_spent) > 1e-6 or
            run_spent + reserved > CAP_CNY + 1e-9):
        raise BudgetError("ledger_invalid", "账本对账失败或已经透支，停止新增调用")
    return run_spent, reserved


def _status(d):
    run_spent, reserved = _validate(d)
    committed_plus_reserved = budget94.spent_cny(d)
    return {
        "cap_cny": CAP_CNY,
        "spent_cny": run_spent,
        "run_spent_cny": run_spent,
        "reserved_cny": reserved,
        "committed_plus_reserved_cny": committed_plus_reserved,
        "remaining_cny": round(CAP_CNY - committed_plus_reserved, 6),
        "reserved_replay_cny": budget94._reserved_from_moves(d),
        "n_calls": len(d["calls"]),
        "n_moves": len(d["moves"]),
        "active_reservations": sum(r.get("status") == "reserved" for r in d["reservations"]),
        "stop_new_calls": committed_plus_reserved >= CAP_CNY - 1e-9,
        "free_quota_applied": False,
        "pricing_basis": "paid_list_price",
        "first_run": dict(FIRST_RUN),
    }


class P108Budget:
    def __init__(self, path=LEDGER):
        self.path = Path(path)
        self.lock_path = Path(str(self.path) + ".lock")

    @contextmanager
    def _locked(self):
        with _thread_lock(self.path):
            self.path.parent.mkdir(parents=True, exist_ok=True)
            with self.lock_path.open("a+b") as lock_file:
                if os.name == "nt":
                    import msvcrt
                    lock_file.seek(0, os.SEEK_END)
                    if lock_file.tell() == 0:
                        lock_file.write(b"\0")
                        lock_file.flush()
                    lock_file.seek(0)
                    msvcrt.locking(lock_file.fileno(), msvcrt.LK_LOCK, 1)
                else:
                    import fcntl
                    fcntl.flock(lock_file.fileno(), fcntl.LOCK_EX)
                try:
                    yield
                finally:
                    lock_file.seek(0)
                    if os.name == "nt":
                        msvcrt.locking(lock_file.fileno(), msvcrt.LK_UNLCK, 1)
                    else:
                        fcntl.flock(lock_file.fileno(), fcntl.LOCK_UN)

    def _load(self):
        if not self.path.exists():
            return _new_ledger()
        try:
            with self.path.open(encoding="utf-8") as f:
                d = json.load(f)
        except (OSError, ValueError) as exc:
            raise BudgetError("ledger_invalid", "账本不可读：%s" % exc)
        _validate(d)
        return d

    def _save(self, d):
        _validate(d)
        tmp = self.path.with_name(self.path.name + ".%d.tmp" % os.getpid())
        try:
            with tmp.open("w", encoding="utf-8") as f:
                json.dump(d, f, ensure_ascii=False, indent=1, allow_nan=False)
                f.flush()
                os.fsync(f.fileno())
            os.replace(tmp, self.path)
        finally:
            if tmp.exists():
                tmp.unlink()

    @staticmethod
    def _find(d, reserve_id):
        for reservation in d["reservations"]:
            if reservation.get("id") == reserve_id:
                return reservation
        raise BudgetError("reservation_not_found", "预留 ID 不存在：%s" % reserve_id)

    @staticmethod
    def _move(d, etype, amount, note, reserve_id, model):
        budget94._move(d, etype, amount, note)
        d["moves"][-1].update({"reserve_id": reserve_id, "model": model})

    def status(self):
        with self._locked():
            is_new = not self.path.exists()
            d = self._load()
            if is_new:
                self._save(d)
            return _status(d)

    def reserve(self, est_cny, model, input_audio_s, output_audio_s, note):
        amount = _amount(est_cny, "估算费用", positive=True)
        input_s = _amount(input_audio_s, "输入音频秒数")
        output_s = _amount(output_audio_s, "输出音频秒数")
        model = str(model).strip()
        if not model:
            raise BudgetError("invalid_argument", "模型不能为空")
        with self._locked():
            d = self._load()
            run_spent, reserved = _validate(d)
            if run_spent + reserved + amount > CAP_CNY + 1e-9:
                raise BudgetError(
                    "budget_exceeded",
                    "预留拒绝：已结算 %.6f + 已预留 %.6f + 本次 %.6f > %.2f 元" %
                    (run_spent, reserved, amount, CAP_CNY),
                )
            reserve_id = "p108-" + uuid.uuid4().hex
            reservation = {
                "id": reserve_id,
                "ts": int(time.time()),
                "model": model,
                "est_cny": amount,
                "input_audio_s": input_s,
                "output_audio_s": output_s,
                "note": str(note)[:160],
                "status": "reserved",
                "actual_cny": None,
                "usage": {},
                "free_quota_applied": False,
            }
            d["reservations"].append(reservation)
            d["reserved_cny"] = round(reserved + amount, 6)
            self._move(d, "reserve", amount, "Phase10.8/%s" % note, reserve_id, model)
            self._save(d)
            return dict(reservation)

    def commit(self, reserve_id, actual_cny=None, usage=None):
        if usage is not None and not isinstance(usage, dict):
            raise BudgetError("invalid_argument", "usage 必须是 JSON 对象")
        actual = None if actual_cny is None else _amount(actual_cny, "实际费用")
        with self._locked():
            d = self._load()
            reservation = self._find(d, reserve_id)
            if reservation["status"] == "committed":
                for call in d["calls"]:
                    if call.get("reserve_id") == reserve_id:
                        result = dict(call)
                        result["idempotent"] = True
                        return result
                raise BudgetError("ledger_invalid", "已提交预留缺少对应 calls 记录")
            if reservation["status"] != "reserved":
                raise BudgetError("reservation_closed", "已中止预留不能结算")

            # 实际费用未知时按整笔预留结算，绝不当作 0 元。
            charge = reservation["est_cny"] if actual is None else actual
            reserved = float(d["reserved_cny"])
            next_spent = round(_run_spent(d) + charge, 6)
            other_reserved = round(reserved - reservation["est_cny"], 6)
            if next_spent + other_reserved > CAP_CNY + 1e-9:
                raise BudgetError(
                    "actual_exceeds_cap",
                    "实际费用会突破 20 元；已拒绝结算并保留原预留，停止新增调用",
                )
            d["reserved_cny"] = round(reserved - reservation["est_cny"], 6)
            self._move(d, "release", reservation["est_cny"], "commit Phase10.8",
                       reserve_id, reservation["model"])
            call = {
                "ts": int(time.time()),
                "kind": "realtime",
                "reserve_id": reserve_id,
                "model": reservation["model"],
                "note": reservation["note"],
                "input_audio_s": reservation["input_audio_s"],
                "output_audio_s": reservation["output_audio_s"],
                "audio_sec": round(reservation["input_audio_s"] + reservation["output_audio_s"], 6),
                "usage": usage or {},
                "reserved_cny": reservation["est_cny"],
                "actual_cny": actual,
                "actual_known": actual is not None,
                "est_cny": charge,
                "cost_source": "provided_actual" if actual is not None else "reserved_conservative",
                "free_quota": "not_applied",
            }
            d["calls"].append(call)
            reservation.update({
                "status": "committed",
                "committed_ts": call["ts"],
                "actual_cny": actual,
                "settled_cny": charge,
                "usage": usage or {},
                "cost_source": call["cost_source"],
            })
            d["spent_cny"] = next_spent
            call["remaining_cny"] = round(CAP_CNY - budget94.spent_cny(d), 6)
            self._save(d)
            return dict(call)

    def abort(self, reserve_id, note="调用未发起或已取消"):
        with self._locked():
            d = self._load()
            reservation = self._find(d, reserve_id)
            if reservation["status"] == "aborted":
                result = dict(reservation)
                result["idempotent"] = True
                return result
            if reservation["status"] != "reserved":
                raise BudgetError("reservation_closed", "已结算预留不能中止")
            d["reserved_cny"] = round(float(d["reserved_cny"]) - reservation["est_cny"], 6)
            self._move(d, "release", reservation["est_cny"], "abort %s" % note,
                       reserve_id, reservation["model"])
            reservation.update({"status": "aborted", "aborted_ts": int(time.time()),
                                "abort_note": str(note)[:160]})
            self._save(d)
            return dict(reservation)


def _usage_json(text):
    if not text:
        return {}
    try:
        value = json.loads(text)
    except ValueError as exc:
        raise BudgetError("invalid_argument", "usage JSON 无效：%s" % exc)
    if not isinstance(value, dict):
        raise BudgetError("invalid_argument", "usage 必须是 JSON 对象")
    return value


def main(argv=None):
    parser = argparse.ArgumentParser(description="Phase10.8 独立 20 元硬预算账本（零云端调用）")
    parser.add_argument("--ledger", default=str(LEDGER), help="账本路径；测试应指向临时目录")
    sub = parser.add_subparsers(dest="command", required=True)
    sub.add_parser("status")
    reserve = sub.add_parser("reserve")
    reserve.add_argument("--est-cny", required=True)
    reserve.add_argument("--model", required=True)
    reserve.add_argument("--input-audio-s", required=True)
    reserve.add_argument("--output-audio-s", required=True)
    reserve.add_argument("--note", required=True)
    commit = sub.add_parser("commit")
    commit.add_argument("--id", required=True)
    commit.add_argument("--actual-cny", default=None)
    commit.add_argument("--usage", default="{}")
    abort = sub.add_parser("abort")
    abort.add_argument("--id", required=True)
    abort.add_argument("--note", default="调用未发起或已取消")
    args = parser.parse_args(argv)
    ledger = P108Budget(args.ledger)
    try:
        if args.command == "status":
            result = {"ok": True, "status": ledger.status()}
        elif args.command == "reserve":
            reservation = ledger.reserve(args.est_cny, args.model, args.input_audio_s,
                                         args.output_audio_s, args.note)
            result = {"ok": True, "id": reservation["id"], "reservation": reservation,
                      "status": ledger.status()}
        elif args.command == "commit":
            call = ledger.commit(args.id, args.actual_cny, _usage_json(args.usage))
            result = {"ok": True, "id": args.id, "call": call, "status": ledger.status()}
        else:
            reservation = ledger.abort(args.id, args.note)
            result = {"ok": True, "id": args.id, "reservation": reservation,
                      "status": ledger.status()}
    except BudgetError as exc:
        result = {"ok": False, "error": exc.code, "message": str(exc)}
        print(json.dumps(result, ensure_ascii=False, indent=1))
        return 2
    print(json.dumps(result, ensure_ascii=False, indent=1))
    return 0


if __name__ == "__main__":
    sys.exit(main())
