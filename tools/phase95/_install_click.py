# -*- coding: utf-8 -*-
"""后台 adb install + 轮询点击 vivo 安装弹窗（重新安装/继续安装/完成）。"""
import re, subprocess, os, time, threading

serial = "10AD141NKB0011G"
apk = r"D:\Codex\22-手机宠物\app\build\outputs\apk\debug\app-arm64-v8a-debug.apk"
result = {}

def install():
    r = subprocess.run(["adb", "-s", serial, "install", "-r", apk], capture_output=True, text=True, timeout=280)
    result["out"] = r.stdout + r.stderr
    result["code"] = r.returncode

t = threading.Thread(target=install, daemon=True)
t.start()
time.sleep(4)

def dump():
    subprocess.run(["adb", "-s", serial, "shell", "uiautomator", "dump", "/sdcard/ui.xml"], capture_output=True)
    out = os.path.join(os.environ["TEMP"], "ui95.xml")
    subprocess.run(["adb", "-s", serial, "pull", "/sdcard/ui.xml", out], capture_output=True)
    return open(out, encoding="utf-8", errors="replace").read()

def click_text(xml, label):
    m = re.search(r'text="' + label + r'"[^>]*bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"', xml)
    if not m:
        return False
    x = (int(m.group(1)) + int(m.group(3))) // 2
    y = (int(m.group(2)) + int(m.group(4))) // 2
    subprocess.run(["adb", "-s", serial, "shell", "input", "tap", str(x), str(y)], capture_output=True)
    print(f"[click] {label} @ ({x},{y})", flush=True)
    return True

t0 = time.time()
clicked = set()
while t.is_alive() and time.time() - t0 < 270:
    time.sleep(3)
    try:
        xml = dump()
    except Exception:
        continue
    for label in ("重新安装", "继续安装", "仍然安装", "确定"):
        if label in xml and label not in clicked:
            click_text(xml, label)
            clicked.add(label)
    if "安装完成" in xml or "完成" in xml:
        if "完成" in xml and "重新安装" not in xml:
            click_text(xml, "完成")
            break

t.join(timeout=20)
print("install rc:", result.get("code"))
print((result.get("out") or "")[-300:])
