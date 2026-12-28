"""Phase 9.8 §七 历史积压补处理驱动（PC 侧）。

流程：备份（数据库+记忆配置）→ 拉取候选清单离线审查 → 小批量 backfill（每批一次云端模型调用）
→ 逐轮输出处理统计，失败即停并保留剩余队列。

用法：
  python tools/phase98/p98_backfill.py backup          # 仅备份+清单
  python tools/phase98/p98_backfill.py run [批次]       # 备份后执行 N 批（默认 3 批=36 条消息）
  python tools/phase98/p98_backfill.py stats           # 查看当前积压统计
"""
import json
import os
import subprocess
import sys
import time

ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
TOOLS = os.path.join(ROOT, "tools")
sys.path.insert(0, TOOLS)
import phase5_tests as p5  # noqa: E402

SERIAL = "10AD141NKB0011G"
PKG = "com.deskpet.eyes"
OUT = os.path.join(TOOLS, "output", "p98")
SUSPICIOUS = ("测试", "test", "TEST", "DEBUG", "debug语音", "audio_test", "注入")


ADB = "adb"


def adb(*args):
    r = subprocess.run([ADB, "-s", SERIAL, *args], capture_output=True)
    return r.returncode, r.stdout, r.stderr


def backup(tag):
    bdir = os.path.join(OUT, f"backup_{tag}")
    os.makedirs(bdir, exist_ok=True)
    for f in ["databases/deskpet_chat.db", "shared_prefs/deskpet_memory.xml"]:
        dst = os.path.join(bdir, os.path.basename(f))
        r = subprocess.run(
            ["adb", "-s", SERIAL, "exec-out", "run-as", PKG, "cat", f], capture_output=True
        )
        if r.returncode == 0 and len(r.stdout) > 100:
            open(dst, "wb").write(r.stdout)
            print(f"backup ok: {os.path.basename(dst)} {len(r.stdout)} bytes")
        else:
            print(f"backup FAIL: {f} rc={r.returncode} len={len(r.stdout)}")
            return None
    return bdir


def candidate_report():
    j = p5.debug_cmd(ADB, SERIAL, "mem consolidate backfill list", wait=10)
    if not isinstance(j, dict) or not j.get("ok"):
        print("candidates raw:", str(j)[:300])
        return None
    items = j.get("items", [])
    flagged = [it for it in items if any(s in it.get("text", "") for s in SUSPICIOUS)]
    rep = {"count": j.get("count"), "flagged_suspicious": len(flagged), "flagged_items": flagged[:50]}
    with open(os.path.join(OUT, "backfill_candidates.json"), "w", encoding="utf-8") as fp:
        json.dump(j, fp, ensure_ascii=False, indent=1)
    with open(os.path.join(OUT, "backfill_flagged.json"), "w", encoding="utf-8") as fp:
        json.dump(rep, fp, ensure_ascii=False, indent=1)
    print(f"candidates={j.get('count')} flagged_suspicious={len(flagged)}")
    return rep


def stats():
    r = p5.debug_cmd(ADB, SERIAL, "mem consolidate stats", wait=10)
    print(json.dumps(r, ensure_ascii=False) if isinstance(r, dict) else r)
    return r


def run(batches):
    tag = time.strftime("%Y%m%d_%H%M%S")
    bdir = backup(tag)
    if not bdir:
        print("备份失败，中止"); return
    rep = candidate_report()
    if rep is None:
        print("候选清单获取失败，中止"); return
    before = stats()
    all_results = []
    for i in range(batches):
        j = p5.debug_cmd(ADB, SERIAL, "mem consolidate backfill 1", wait=120)
        print(f"--- batch {i + 1} ---")
        print(json.dumps(j, ensure_ascii=False)[:1500] if isinstance(j, dict) else str(j)[:1500])
        if not isinstance(j, dict):
            j = {"ok": False, "reason": "parse_fail", "raw": str(j)[:300]}
        all_results.append(j)
        if not j.get("ok", False):
            print("批次失败，停止（保留剩余队列）")
            break
        if j.get("remaining", 0) == 0:
            break
        time.sleep(2)
    after = stats()
    summary = {
        "backup_dir": bdir, "before": before, "after": after,
        "candidate_report": rep, "batches": all_results,
    }
    with open(os.path.join(OUT, f"backfill_run_{tag}.json"), "w", encoding="utf-8") as fp:
        json.dump(summary, fp, ensure_ascii=False, indent=1)
    print("summary saved.")


if __name__ == "__main__":
    cmd = sys.argv[1] if len(sys.argv) > 1 else "stats"
    if cmd == "backup":
        bdir = backup(time.strftime("%Y%m%d_%H%M%S"))
        if bdir:
            candidate_report()
    elif cmd == "run":
        run(int(sys.argv[2]) if len(sys.argv) > 2 else 3)
    else:
        stats()

