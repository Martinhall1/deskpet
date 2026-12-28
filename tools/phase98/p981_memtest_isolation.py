"""Phase 9.8.1 Review 零费用回归：memory_test 隔离与 sandbox 保护。

不调用任何云端模型/API；仅通过 Debug 广播验证：
1. 沙盒关闭时禁止开启 memory_test（requires_sandbox）。
2. 沙盒开启后 memory_test 才可生效（effective=true）。
3. 退出沙盒自动关闭 memory_test（effective=false，memory_test=false）。
4. 非沙盒状态下 `mem sandbox clear` 被拒绝，真实偏好整理游标保持不变。
5. `mem sandbox clear`（沙盒内）正常工作。
结束后保持沙盒关闭、memory_test 关闭，不改动音频/唤醒/预算。
"""
import re
import subprocess
import sys

sys.path[:0] = ["tools", "tools/phase92", "tools/phase94", "tools/phase95", "tools/phase98"]
from common import require_target  # noqa: E402
import phase5_tests as p5  # noqa: E402

PKG = "com.deskpet.eyes"
checks = []


def check(name, ok, detail=""):
    checks.append((name, bool(ok), detail))
    print(("PASS " if ok else "FAIL ") + name + (" | " + detail if detail else ""))


def prefs_xml(adb, serial):
    r = subprocess.run([adb, "-s", serial, "exec-out", "run-as", PKG, "cat", "shared_prefs/deskpet_memory.xml"],
                       capture_output=True, timeout=30)
    return r.stdout.decode("utf-8", "replace")


def cursor(xml):
    a = re.search(r'consolidated_until_ts" value="(\d+)"', xml)
    b = re.search(r'consolidated_until_rowid" value="(\d+)"', xml)
    return (a.group(1) if a else None, b.group(1) if b else None)


def main():
    adb, serial = require_target("vivo", None)
    p5.ensure_app(adb, serial)
    p5.debug_cmd(adb, serial, "voice stop", wait=15)
    p5.debug_cmd(adb, serial, "mem sandbox off", wait=20)
    p5.debug_cmd(adb, serial, "voice memorytest off", wait=15)

    st = p5.debug_cmd(adb, serial, "mem sandbox status", wait=15)
    check("初始沙盒关闭", isinstance(st, dict) and st.get("sandbox") is False, str(st))
    mt = p5.debug_cmd(adb, serial, "voice memorytest status", wait=15)
    check("初始 memory_test 关闭", isinstance(mt, dict) and not mt.get("memory_test") and not mt.get("effective"), str(mt))

    r = p5.debug_cmd(adb, serial, "voice memorytest on", wait=15)
    check("沙盒关闭时拒绝开启 memory_test",
          isinstance(r, dict) and r.get("ok") is False and r.get("error") == "requires_sandbox"
          and not r.get("memory_test") and not r.get("effective"), str(r))
    mt = p5.debug_cmd(adb, serial, "voice memorytest status", wait=15)
    check("拒绝后 effective=false", isinstance(mt, dict) and not mt.get("effective"), str(mt))

    r = p5.debug_cmd(adb, serial, "mem sandbox on", wait=20)
    check("开启沙盒", isinstance(r, dict) and r.get("ok") and r.get("sandbox"), str(r))
    r = p5.debug_cmd(adb, serial, "voice memorytest on", wait=15)
    check("沙盒内允许 memory_test 生效",
          isinstance(r, dict) and r.get("ok") and r.get("memory_test") and r.get("effective") and r.get("sandbox"), str(r))
    r = p5.debug_cmd(adb, serial, "mem sandbox clear", wait=20)
    check("沙盒内 clear 正常", isinstance(r, dict) and r.get("ok") is True and r.get("sandbox") is True, str(r))

    r = p5.debug_cmd(adb, serial, "mem sandbox off", wait=20)
    check("关闭沙盒", isinstance(r, dict) and r.get("ok") and r.get("sandbox") is False, str(r))
    mt = p5.debug_cmd(adb, serial, "voice memorytest status", wait=15)
    check("退出沙盒自动关闭 memory_test",
          isinstance(mt, dict) and mt.get("memory_test") is False and mt.get("effective") is False
          and mt.get("sandbox") is False, str(mt))

    # 非沙盒状态下 mem sandbox clear 必须拒绝且不改真实偏好游标
    before = cursor(prefs_xml(adb, serial))
    r = p5.debug_cmd(adb, serial, "mem sandbox clear", wait=15)
    after = cursor(prefs_xml(adb, serial))
    check("非沙盒 clear 被拒绝",
          isinstance(r, dict) and r.get("ok") is False and r.get("error") == "sandbox_not_active", str(r))
    check("非沙盒 clear 未改动真实整理游标", before == after and before[0] is not None,
          f"before={before} after={after}")

    # 收尾：确保沙盒关闭/memory_test 关闭
    p5.debug_cmd(adb, serial, "voice memorytest off", wait=15)
    p5.debug_cmd(adb, serial, "mem sandbox off", wait=20)
    fails = [c for c in checks if not c[1]]
    print(f"RESULT: {len(checks)-len(fails)}/{len(checks)} PASS")
    return 0 if not fails else 1


if __name__ == "__main__":
    sys.exit(main())
