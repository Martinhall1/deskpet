"""Phase 6.5 正式业务路径验收总入口（隔离沙盒 + 真实模型 + vivo 真机 JNI）。

分层说明（禁止互相冒充）：
- 单元/机制测试：verify65_657（审计/备份/修复/回滚）、verify65_651（规则/关系/一致性）
- 沙盒业务测试：verify65_652_653（未整理即时回忆/跨重启/身份归属，含真实云端模型回答）
- 真实模型测试：eval65_jni.py / eval65_collab.py / perf65.py（真实 0.6B JNI 与真实云端 Flash）
- 设备能力测试：verify65_654（脱离 ADB 的应用内 JNI 加载/释放/取消/恢复/共存）
- L1 只读回归：dev.py test speaker/household/memory/persona
- 音频注入/真人测试：本脚本不伪造；真实语音声纹乱序、回声、动画流畅度需真人（见报告 NOT TESTED 清单）

用法：python tools/phase6/accept65.py
"""
import json
import os
import subprocess
import sys
import time

TOOLS = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
HERE = os.path.dirname(os.path.abspath(__file__))
PY = sys.executable

STEPS = [
    ("6.5.1 确定性与一致性（沙盒注入）", [PY, os.path.join(HERE, "verify65_651.py")]),
    ("6.5.2/6.5.3 即时记忆与双人身份（真实云端回答）", [PY, os.path.join(HERE, "verify65_652_653.py")]),
    ("6.5.4 本地0.6B独立运行（JNI/无ADB/恢复）", [PY, os.path.join(HERE, "verify65_654.py")]),
    ("6.5.7 历史一致性审计/备份/修复/回滚", [PY, os.path.join(HERE, "verify65_657.py")]),
    ("K1 声纹 L1 只读回归", [PY, os.path.join(TOOLS, "dev.py"), "test", "speaker"]),
    ("K2 家庭留言 L1 只读回归", [PY, os.path.join(TOOLS, "dev.py"), "test", "household"]),
    ("K3 记忆 L1 只读回归", [PY, os.path.join(TOOLS, "dev.py"), "test", "memory"]),
    ("K4 人格 L1 只读回归", [PY, os.path.join(TOOLS, "dev.py"), "test", "persona"]),
]


def main():
    results = []
    t_all = time.time()
    for name, cmd in STEPS:
        t0 = time.time()
        print(f"\n===== {name} =====", flush=True)
        try:
            r = subprocess.run(cmd, cwd=os.path.dirname(TOOLS), timeout=900)
            rc = r.returncode
        except subprocess.TimeoutExpired:
            rc = 124
        except Exception:
            rc = 1
        dt = round(time.time() - t0, 1)
        results.append({"step": name, "exit": rc, "ok": rc == 0, "sec": dt})
        print(f"----- {name}: exit={rc} ({dt}s) -----", flush=True)
    failed = [r for r in results if not r["ok"]]
    report = {
        "time": time.strftime("%Y-%m-%d %H:%M:%S"),
        "wall_s": round(time.time() - t_all, 1),
        "steps": results,
        "passed": len(results) - len(failed),
        "total": len(results),
        "not_tested_manual": [
            "真实语音声纹迟到/乱序/双人交替拾音",
            "Realtime 语音对话中本地推理并发（打断/回声/AEC/动画流畅）",
            "真人自然表达泛化与口音/噪声场景",
        ],
    }
    out = os.path.join(HERE, "results", "accept65_summary.json")
    json.dump(report, open(out, "w", encoding="utf-8"), ensure_ascii=False, indent=1)
    print("\n=== ACCEPT65 SUMMARY ===")
    print(json.dumps(report, ensure_ascii=False, indent=1))
    print("saved", out)
    sys.exit(0 if not failed else 1)


if __name__ == "__main__":
    main()
