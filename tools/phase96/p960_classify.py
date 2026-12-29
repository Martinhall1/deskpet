# -*- coding: utf-8 -*-
"""Phase 9.6 A：三类用户意图分类离线测试（≥30 案例，零费用）。

通过 debug 命令 `voice quiet test <text>` 走真实 Kotlin 分类器
（QUIET/PAUSE/END/NONE），覆盖：持续安静(A类区分)/普通暂停/正常结束/
否定/转述/引用/讨论/翻译语境防护。
"""
import json
import os
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
TOOLS = os.path.abspath(os.path.join(HERE, ".."))
sys.path.insert(0, TOOLS)
sys.path.insert(0, os.path.join(TOOLS, "phase92"))
from common import require_target  # noqa: E402
import phase5_tests as p5  # noqa: E402
from p920_accept import dbg_fire_and_forget, dbg_wait_result  # noqa: E402

CASES = [
    # —— C 类：明确要求持续安静 ——
    ("闭嘴", "quiet"), ("你闭嘴", "quiet"), ("闭嘴吧", "quiet"), ("闭嘴啊", "quiet"),
    ("别说了", "quiet"), ("先别说了", "quiet"), ("你先别说话", "quiet"),
    ("别打扰我", "quiet"), ("你先安静一会儿", "quiet"), ("不要再说了", "quiet"),
    ("你先别插嘴", "quiet"), ("我在看电视，你先别说话", "quiet"),
    ("我们在聊天，你别打扰我们", "quiet"), ("我现在不想跟你聊天", "quiet"),
    ("朵朵，闭嘴", "quiet"), ("小朵，安静一下", "quiet"), ("安静", "quiet"),
    ("你安静点", "quiet"), ("别烦我", "quiet"), ("住口", "quiet"),
    # —— A 类：普通暂停，不进入安静 ——
    ("停一下", "pause"), ("等一下", "pause"), ("先等等", "pause"),
    ("让我想想", "pause"), ("你先闭嘴吧", "quiet"), ("不要打扰我", "quiet"),
    ("我在看电视你别插嘴", "quiet"), ("朵朵，你先别说了，我想安静看会儿电视", "quiet"),
    ("我还没说完", "none"), ("你先听我说", "none"),
    # —— B 类：正常结束会话 ——
    ("拜拜", "end"), ("晚安", "end"), ("没事了", "end"), ("不用了", "end"),
    ("先这样吧", "end"), ("下次再聊", "end"), ("好了，谢谢", "end"), ("好了", "pause"), ("可以了", "pause"),
    # —— 否定/转述/引用/讨论/翻译：绝不进入安静 ——
    ("他说让我闭嘴", "none"), ("电视剧里那个人为什么让他闭嘴", "none"),
    ("你不要闭嘴", "none"), ("不用安静", "none"), ("我没有让你别说话", "none"),
    ("这个地方很安静", "none"), ("不要打扰我睡觉这句话怎么翻译", "none"),
    ("她说别说了", "none"), ("书里写着，闭嘴是粗鲁的", "none"), ("安静一下怎么翻译", "none"),
    ("刚才那句不是让你闭嘴", "none"), ("他跟我说等一下再出发", "none"),
    ("别说了这句话用英语怎么说", "none"), ("好了谢谢，你去休息吧", "end"),
    # —— Round-2 反例：场景描述单独出现是正常交流，只有“场景+明确安静意图”才进安静 ——
    ("我在看电视，你推荐个节目。", "none"), ("我们在聊天，你也参与一下。", "none"),
    ("我在看剧，你知道这部剧吗？", "none"), ("我们在说话，你听到了吗？", "none"),
    ("我在看电影，你帮我查查演员。", "none"),
    ("我在看电视，你别打扰我。", "quiet"), ("我在看电影，你别打扰我", "quiet"),
    # —— Phase 9.9 Review：宽泛“你先别/不想再/别再”不得误进安静 ——
    ("我不想再吃牛肉面了", "none"), ("你先别急，帮我查一下", "none"),
    ("别再提醒我吃药了", "none"), ("闭嘴用英语怎么说", "none"),
    ("他说让我闭嘴", "none"),
    ("你给我闭嘴", "quiet"), ("闭嘴闭嘴", "quiet"),
    ("我在看视频，你先闭嘴吧", "quiet"), ("你不要再说话了", "quiet"),
    # —— 普通聊天：不受影响 ——
    ("今天天气怎么样", "none"), ("三加五等于多少", "none"),
    ("晚上吃什么", "none"), ("朵朵，今天天气怎么样", "none"),
]


def main():
    adb, serial = require_target("vivo", None)
    p5.ensure_app(adb, serial)
    results = []
    fails = 0
    for text, expect in CASES:
        prev = p5._read_result(adb, serial)
        dbg_fire_and_forget(adb, serial, "voice quiet test " + text)
        r = dbg_wait_result(adb, serial, "voice quiet test " + text, timeout=15, prev=prev)
        got = r.get("cmd") if r.get("ok") else "error:" + str(r.get("error"))
        ok = got == expect
        if not ok:
            fails += 1
        print(("PASS " if ok else "FAIL ") + f"[{expect}] {text} -> {got}", flush=True)
        results.append({"text": text, "expect": expect, "got": got, "pass": ok})
    out = os.path.join(TOOLS, "output", "p96")
    os.makedirs(out, exist_ok=True)
    path = os.path.join(out, "p960_classify.json")
    with open(path, "w", encoding="utf-8") as f:
        json.dump({"total": len(CASES), "fails": fails, "results": results}, f, ensure_ascii=False, indent=1)
    print(f"SUMMARY {len(CASES) - fails}/{len(CASES)} PASS, fails={fails}, saved={path}")
    return 1 if fails else 0


if __name__ == "__main__":
    raise SystemExit(main())
