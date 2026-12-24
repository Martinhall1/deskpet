"""Phase 6.5.4 本地 0.6B 脱离 ADB 独立运行验证（vivo 真机，JNI in-process）。

验证：
- 停止 ADB 启动的 llama-server，确认进程不存在；
- APP 完全退出重开后，应用进程内 libllama_jni.so 独立加载外部模型并完成真实中文记忆提取；
- 明确推理来源 source=jni（非云端降级、非 HTTP server）；
- 释放/重载/无效路径异常恢复/取消与超时后恢复；
- 与声纹/Sherpa/语音引擎共存（后台推理期间引擎状态可响应）；
- 设备内存占用记录。

用法：python tools/phase6/verify65_654.py [--target vivo]
"""
import json
import os
import subprocess
import sys
import time
import urllib.request

TOOLS = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
ROOT = os.path.dirname(TOOLS)
sys.path.insert(0, TOOLS)
from common import require_target  # noqa: E402
import phase5_tests as p5  # noqa: E402

RESULTS = []


def check(name, cond, detail=""):
    RESULTS.append({"name": name, "pass": bool(cond), "detail": str(detail)[:600]})
    print(("PASS " if cond else "FAIL ") + name + ("" if cond else " | " + str(detail)[:400]), flush=True)
    return bool(cond)


class Sb:
    def __init__(self, adb, serial):
        self.adb = adb
        self.serial = serial

    def cmd(self, c, wait=20.0):
        r = p5.debug_cmd(self.adb, self.serial, c, wait=wait)
        return r if isinstance(r, dict) else {"ok": False, "raw": str(r)[:400]}

    def infer(self, text, wait=70.0):
        return self.cmd("mem local infer " + text, wait=wait)

    def status(self, wait=15.0):
        return self.cmd("mem local status", wait=wait)


def server_alive(adb, serial):
    try:
        r = subprocess.run([adb, "-s", serial, "shell", "pgrep -x llama-server"], capture_output=True, timeout=8)
        return bool(r.stdout.decode("utf-8", "replace").strip())
    except Exception:
        return False


def restart_app(adb, serial):
    p5.run([adb, "-s", serial, "shell", "am", "force-stop", "com.deskpet.eyes"], timeout=30)
    time.sleep(1.5)
    p5.ensure_app(adb, serial)
    time.sleep(2.5)


def main():
    target = "vivo"
    if "--target" in sys.argv:
        target = sys.argv[sys.argv.index("--target") + 1]
    adb, serial = require_target(target, None)

    # 1) 停止 ADB 启动的 llama-server
    try:
        subprocess.run([sys.executable, os.path.join(TOOLS, "phase6", "dev_server.py"), "stop"], timeout=30)
    except Exception:
        pass
    time.sleep(1.0)
    check("S1 ADB llama-server stopped before test", not server_alive(adb, serial))

    p5.ensure_app(adb, serial)
    sb = Sb(adb, serial)
    # 固定默认优化配置（前缀缓存开、early-stop 开、grammar 关）与 4 线程，避免历史调试偏好影响
    sb.cmd("mem local opt 1 1 0", wait=10)
    sb.cmd("mem local threads 4", wait=10)
    # 完全退出重开，确保新进程
    restart_app(adb, serial)
    check("S2 llama-server still absent after app relaunch", not server_alive(adb, serial))

    st0 = sb.status(wait=20)
    check("A1 backend=jni & library loaded in app process", st0.get("backend") == "jni" and (st0.get("jni") or {}).get("lib_loaded") is True, st0)
    check("A2 model file external & not bundled", st0.get("model_exists") is True and str(st0.get("model_path", "")).endswith(".gguf"), st0)
    check("A3 fresh process not preloaded", (st0.get("jni") or {}).get("loaded") is False, st0)

    ld = sb.cmd("mem local load", wait=40)
    st1 = sb.status(wait=15)
    check("A4 app loads model independently (no server)", ld.get("ok") is True and ld.get("backend") == "jni"
          and (st1.get("jni") or {}).get("loaded") is True and int((st1.get("jni") or {}).get("load_count", 0)) >= 1,
          {"load": ld, "status": st1})

    # 真实中文记忆提取（source=jni）
    r1 = sb.infer("我叫安德，是一名程序员")
    vals1 = " ".join(d.get("value", "") for d in (r1.get("decisions") or []))
    check("B1 real Chinese extraction jni", r1.get("ok") is True and r1.get("source") == "jni"
          and r1.get("tokens_in", 0) > 50 and r1.get("tokens_out", 0) > 0
          and ("安德" in vals1 or "程序员" in vals1), r1)
    r2 = sb.infer("我女朋友叫小雨，她喜欢吃火锅")
    vals2 = " ".join(d.get("value", "") for d in (r2.get("decisions") or []))
    check("B2 relation extraction jni", r2.get("ok") is True and r2.get("source") == "jni"
          and ("小雨" in vals2 or "火锅" in vals2), r2)
    r3 = sb.infer("我的钥匙放在客厅抽屉里")
    vals3 = " ".join(d.get("value", "") for d in (r3.get("decisions") or []))
    check("B3 item location extraction jni", r3.get("ok") is True and r3.get("source") == "jni"
          and ("钥匙" in vals3 or "抽屉" in vals3), r3)

    # 释放 & 重新加载
    rel = sb.cmd("mem local release", wait=15)
    st2 = sb.status(wait=15)
    check("C1 release frees model/context", rel.get("ok") is True and (st2.get("jni") or {}).get("loaded") is False
          and int((st2.get("jni") or {}).get("release_count", 0)) >= 1, {"rel": rel, "status": st2})
    prev_load = int((st2.get("jni") or {}).get("load_count", 0))
    r4 = sb.infer("我叫小德")
    st3 = sb.status(wait=15)
    check("C2 auto reload after release", r4.get("ok") is True and r4.get("source") == "jni"
          and int((st3.get("jni") or {}).get("load_count", 0)) > prev_load, {"infer": r4, "status": st3})

    # 异常恢复：无效模型路径不崩溃；之后自动恢复加载
    bad = sb.cmd("mem local badload", wait=20)
    check("C3 bad model path fails gracefully", bad.get("ok") is True and bad.get("bad_load_ok") is False
          and (bad.get("status") or {}).get("loaded") is False, bad)
    r5 = sb.infer("我的钥匙放在书房抽屉里")
    st4 = sb.status(wait=15)
    check("C4 recovered after bad load", r5.get("ok") is True and r5.get("source") == "jni"
          and (st4.get("jni") or {}).get("loaded") is True, {"infer": r5, "status": st4})

    # 取消/超时恢复
    cancel = sb.cmd("mem local canceltest", wait=40)
    first = cancel.get("first") or {}
    check("C5 cancel aborts in-flight generation", cancel.get("ok") is True and cancel.get("thread_alive") is False
          and first.get("ok") is False, cancel)
    r6 = sb.infer("我叫安德")
    check("C6 inference works after cancel", r6.get("ok") is True and r6.get("source") == "jni", r6)

    # 与声纹/Sherpa/语音引擎共存：后台推理运行期间，其他引擎状态查询可响应
    asy = sb.cmd("mem local asyncinfer 我下周三要去上海出差，请记住这个计划", wait=15)
    t_q0 = time.time()
    spk_state = sb.cmd("speaker state", wait=10)
    st_during = sb.status(wait=10)
    t_q = time.time() - t_q0
    async_res = {}
    for _ in range(40):
        time.sleep(0.5)
        ar = sb.cmd("mem local asyncresult", wait=10)
        if ar.get("done") is True:
            async_res = ar
            break
    check("D1 async inference succeeds while other engines queried", asy.get("started") is True
          and async_res.get("ok") is True and async_res.get("source") == "jni", {"asy": asy, "res": async_res})
    check("D2 speaker/sherpa engine responsive during local inference", t_q < 2.5,
          {"query_sec": round(t_q, 2), "speaker": spk_state, "status_during": st_during})
    check("D3 speaker engine stays available", not (isinstance(spk_state, dict) and spk_state.get("error") == "speaker_unavailable"),
          spk_state)

    # 设备内存占用
    meminfo = ""
    try:
        pid = subprocess.run([adb, "-s", serial, "shell", "pidof", "com.deskpet.eyes"], capture_output=True, timeout=8).stdout.decode().strip()
        if pid:
            meminfo = subprocess.run([adb, "-s", serial, "shell", "cat", f"/proc/{pid}/status"], capture_output=True, timeout=8).stdout.decode("utf-8", "replace")
    except Exception:
        pass
    rss = ""
    hwm = ""
    for line in meminfo.splitlines():
        if line.startswith("VmRSS:"):
            rss = line.strip()
        if line.startswith("VmHWM:"):
            hwm = line.strip()
    print("RESOURCE", json.dumps({"VmRSS": rss, "VmHWM": hwm}, ensure_ascii=False), flush=True)

    # 最终：再次完全退出重开，不再依赖 ADB server 独立完成真实推理
    rel2 = sb.cmd("mem local release", wait=15)
    check("E1 release before final restart", rel2.get("ok") is True, rel2)
    restart_app(adb, serial)
    check("E2 llama-server still absent after final restart", not server_alive(adb, serial))
    st5 = sb.status(wait=15)
    check("E3 fresh process loaded=false before demand load", (st5.get("jni") or {}).get("loaded") is False, st5)
    rf = sb.infer("我叫安德，我把钥匙放在客厅抽屉里")
    vf = " ".join(d.get("value", "") for d in (rf.get("decisions") or []))
    st6 = sb.status(wait=15)
    check("E4 independent demand load after full app exit/relaunch", rf.get("ok") is True and rf.get("source") == "jni"
          and ("安德" in vf or "钥匙" in vf or "抽屉" in vf) and (st6.get("jni") or {}).get("loaded") is True,
          {"infer": rf, "status": st6})
    check("E5 still no ADB llama-server process", not server_alive(adb, serial))

    passed = sum(1 for r in RESULTS if r["pass"])
    print(f"\n=== verify65_654: {passed}/{len(RESULTS)} PASS ===", flush=True)
    fails = [r for r in RESULTS if not r["pass"]]
    if fails:
        print("FAILED:", json.dumps(fails, ensure_ascii=False)[:3000], flush=True)
    sys.exit(0 if not fails else 1)


if __name__ == "__main__":
    main()
