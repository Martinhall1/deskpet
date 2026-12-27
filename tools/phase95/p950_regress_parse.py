# -*- coding: utf-8 -*-
"""Phase 9.5 P0-1 离线回归：验证修复后的 p943 turn 解析器能正确提取历史 capture 数据。

证据数据（非新模型调用）：
  - tools/output/p95_capture_export.json：vivo 真机 capture export（含 14 条
    qwen-audio-3.1-realtime-flash 真实云端 turn，业务字段嵌套在 payload 内）
  - tools/output/p943/turns.json：Phase 9.4 p943 当时收集的原始 turn 列表

判定：能提取此前存在的实际用户问题、回复内容、状态和费用即 PASS。
"""
import json
import os
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
TOOLS = os.path.dirname(HERE)
sys.path.insert(0, TOOLS)
sys.path.insert(0, os.path.join(TOOLS, "phase94"))
sys.path.insert(0, os.path.join(TOOLS, "phase92"))

from p943_realtime_e2e import _extract_turns, _turn_key, judge  # noqa: E402

EXPORT = os.path.join(TOOLS, "output", "p95_capture_export.json")
OLD_TURNS = os.path.join(TOOLS, "output", "p943", "turns.json")


def main():
    fails = []

    # 1) 真机 export：必须解析出 14 条真实模型 turn 的文本/状态/费用
    exp = json.load(open(EXPORT, encoding="utf-8"))
    turns = _extract_turns(exp)
    real = [t for t in turns if str(t.get("model", "")).startswith("qwen")]
    print(f"[1] export 总 turn={len(turns)} 真实模型 turn={len(real)}")
    if len(real) != 14:
        fails.append(f"真实模型 turn 数 {len(real)} != 14")

    keys = [_turn_key(t) for t in turns]
    if len(set(keys)) != len(keys):
        fails.append("turn 唯一键存在重复")
    if not all(k and k != "None" for k in keys):
        fails.append("存在空 turn 键")

    total_cost = 0.0
    answered = 0
    for t in real:
        ut, at, us, cost, status = (t.get("user_text"), t.get("assistant_text"),
                                    t.get("usage"), t.get("cost_est_cny"), t.get("status"))
        if not ut:
            fails.append(f"{_turn_key(t)} 缺 user_text")
        if not isinstance(us, dict):
            fails.append(f"{_turn_key(t)} usage 非 dict: {type(us)}")
        if not isinstance(cost, (int, float)):
            fails.append(f"{_turn_key(t)} 费用缺失: {cost!r}")
        else:
            total_cost += cost
        if status == "answered":
            answered += 1
            if not at:
                fails.append(f"{_turn_key(t)} answered 但无回复文本")
        print(f"  {_turn_key(t)} status={status} user={str(ut)[:24]!r} "
              f"reply={str(at)[:32]!r} tokens={(us or {}).get('total_tokens')} cost={cost}")
    print(f"[1] 可核实真实费用合计={total_cost:.6f} 元，answered={answered}")

    # 2) 旧 turns.json：模拟 p943 wait_new_turns/judge 的读取路径
    old = json.load(open(OLD_TURNS, encoding="utf-8"))
    norm = _extract_turns({"turns": old})
    with_text = [t for t in norm if t.get("user_text")]
    print(f"[2] 旧 turns.json n={len(old)} 归一化后可读 user_text={len(with_text)}")
    if not with_text:
        fails.append("旧 turns.json 归一化后仍读不到 user_text")
    for t in with_text[:3]:
        ver, why = judge(t.get("_case", ""), t.get("assistant_text", ""))
        print(f"  {_turn_key(t)} case={t.get('_case')} user={str(t.get('user_text'))[:24]!r} rule={ver}({why})")

    if fails:
        print("FAIL:")
        for f in fails:
            print("  -", f)
        sys.exit(1)
    print("PASS：解析器可正确提取历史 capture 的用户问题、回复、状态与费用")


if __name__ == "__main__":
    main()
