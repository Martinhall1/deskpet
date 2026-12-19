"""开发环境深度探测：不只看 PATH/环境变量，还扫描常见安装目录、Gradle 缓存与历史工程配置。

用法: python tools/check_environment.py [--json] [--roots 目录1,目录2]（默认扫描项目所在父目录）
退出码: 0 必备项齐全; 3 缺必备项。
"""
import argparse
import json
import os
import re
import shutil
import subprocess
import sys
from pathlib import Path

PROJECT_ROOT = Path(__file__).resolve().parent.parent


def run_ver(cmd, timeout=20, first_line=True):
    try:
        p = subprocess.run(cmd, capture_output=True, text=True, timeout=timeout, errors="replace")
        lines = [l for l in ((p.stdout or "") + (p.stderr or "")).splitlines() if l.strip()]
        return lines[0].strip() if (first_line and lines) else "\n".join(lines)
    except Exception as e:
        return f"error: {e}"


def path_tools():
    rows = {}
    for name, cmd in {"git": ["git", "--version"], "python": ["python", "--version"],
                      "node": ["node", "--version"], "npm": ["npm.cmd", "--version"],
                      "adb": ["adb", "version"]}.items():
        p = shutil.which(name) or shutil.which(cmd[0])
        rows[name] = {"path": p, "version": run_ver(cmd) if p else None}
    return rows


def find_javas():
    cands = []
    env_jh = os.environ.get("JAVA_HOME")
    if env_jh:
        cands.append(Path(env_jh) / "bin" / "java.exe")
    base = Path.home()
    for d in [base / ".jdks", Path(os.environ.get("LOCALAPPDATA", "")) / "Android" / "jdk-17",
              Path(os.environ.get("LOCALAPPDATA", "")) / "Temp" / "android-build" / "jdk",
              Path("C:/Program Files/Android/Android Studio/jbr"),
              Path("C:/Program Files/Java"), Path("C:/Program Files/Eclipse Adoptium")]:
        if d.is_dir():
            if d.name == "bin":
                cands.append(d / "java.exe")
            elif (d / "bin" / "java.exe").exists():
                cands.append(d / "bin" / "java.exe")
            else:
                for sub in d.iterdir():
                    j = sub / "bin" / "java.exe"
                    if j.exists():
                        cands.append(j)
    seen, out = set(), []
    for c in cands:
        if c.exists():
            key = str(c.parent.parent).lower()
            if key in seen:
                continue
            seen.add(key)
            out.append({"home": str(c.parent.parent), "version": run_ver([str(c), "-version"])})
    return out


def sdk_info():
    dirs = []
    for k in ("ANDROID_HOME", "ANDROID_SDK_ROOT"):
        if os.environ.get(k):
            dirs.append((k, Path(os.environ[k])))
    dirs.append(("LOCALAPPDATA/Android/Sdk", Path(os.environ.get("LOCALAPPDATA", "")) / "Android" / "Sdk"))
    dirs.append(("Temp/android-build/sdk", Path(os.environ.get("LOCALAPPDATA", "")) / "Temp" / "android-build" / "sdk"))
    result = []
    for name, d in dirs:
        if not d.is_dir():
            continue
        info = {"source": name, "path": str(d)}
        for sub in ("platforms", "build-tools", "cmdline-tools", "platform-tools", "emulator", "system-images"):
            p = d / sub
            info[sub] = sorted(x.name for x in p.iterdir()) if p.is_dir() else []
        result.append(info)
    return result


def gradle_info():
    gh = Path(os.environ.get("GRADLE_USER_HOME", Path.home() / ".gradle"))
    info = {"gradle_user_home": str(gh), "exists": gh.is_dir()}
    dists = gh / "wrapper" / "dists"
    info["wrapper_dists"] = sorted(x.name for x in dists.iterdir()) if dists.is_dir() else []
    mods = gh / "caches" / "modules-2" / "files-2.1"
    for label, rel in {"agp": "com.android.tools.build/gradle",
                       "kotlin_plugin": "org.jetbrains.kotlin/kotlin-gradle-plugin",
                       "kotlin_compiler": "org.jetbrains.kotlin/kotlin-compiler-embeddable"}.items():
        p = mods / rel
        info[label] = sorted(x.name for x in p.iterdir()) if p.is_dir() else []
    gp = gh / "gradle.properties"
    info["global_gradle_properties"] = gp.read_text(encoding="utf-8", errors="replace").strip() if gp.exists() else None
    return info


def gradle_env_value(text, key):
    m = re.search(rf"^\s*{re.escape(key)}\s*=\s*(.+)$", text, re.M)
    return m.group(1).strip() if m else None


def old_projects(roots):
    found = []
    for root in roots:
        rp = Path(root)
        if not rp.is_dir():
            continue
        for gradlew in rp.glob("*/gradlew"):
            proj = gradlew.parent
            if proj == PROJECT_ROOT:
                continue
            item = {"path": str(proj)}
            lp = proj / "local.properties"
            if lp.exists():
                item["sdk_dir"] = gradle_env_value(lp.read_text(encoding="utf-8", errors="replace"), "sdk.dir")
            wp = proj / "gradle" / "wrapper" / "gradle-wrapper.properties"
            if wp.exists():
                m = re.search(r"gradle-([\d.]+)-", wp.read_text(encoding="utf-8", errors="replace"))
                item["gradle"] = m.group(1) if m else None
            for bf in (proj / "build.gradle", proj / "build.gradle.kts"):
                if bf.exists():
                    t = bf.read_text(encoding="utf-8", errors="replace")
                    item["agp"] = re.search(r"com\.android\.application['\"]?\s*(?:version)?\s*['\"]([\d.]+)", t) and \
                        re.search(r"com\.android\.application['\"]?\s*(?:version)?\s*['\"]([\d.]+)", t).group(1)
                    item["kotlin"] = re.search(r"kotlin\.android['\"]?\s*(?:version)?\s*['\"]([\d.]+)", t) and \
                        re.search(r"kotlin\.android['\"]?\s*(?:version)?\s*['\"]([\d.]+)", t).group(1)
            tv = proj / "gradle" / "libs.versions.toml"
            if tv.exists():
                item["versions_toml"] = True
            found.append(item)
    return found


def android_studio():
    dirs = [Path("C:/Program Files/Android/Android Studio"), Path("D:/Program Files/Android/Android Studio"),
            Path(os.environ.get("LOCALAPPDATA", "")) / "Programs" / "Android Studio"]
    hits = [str(d) for d in dirs if d.is_dir()]
    recent = Path(os.environ.get("APPDATA", "")) / "Google"
    recent_files = [str(p) for p in recent.glob("AndroidStudio*/options/recentProjects.xml")] if recent.is_dir() else []
    return {"installed_dirs": hits, "recent_project_files": recent_files}


def main():
    ap = argparse.ArgumentParser(description="深度探测 Android 开发环境")
    ap.add_argument("--json", action="store_true")
    ap.add_argument("--roots", default=str(PROJECT_ROOT.parent), help="历史工程扫描根目录，逗号分隔（默认项目父目录）")
    args = ap.parse_args()

    data = {
        "os": {"platform": sys.platform, "release": os.uname().release if hasattr(os, "uname") else "windows"},
        "path_tools": path_tools(),
        "javas": find_javas(),
        "android_sdk": sdk_info(),
        "gradle": gradle_info(),
        "android_studio": android_studio(),
        "old_projects": old_projects(args.roots.split(",")),
    }

    if args.json:
        print(json.dumps(data, ensure_ascii=False, indent=2, default=str))
        return

    print("== PATH 工具 ==")
    for k, v in data["path_tools"].items():
        print(f"  {k:8s} {v['version'] or 'MISSING'}")
    print("== Java (非 PATH 扫描) ==")
    for j in data["javas"] or [{"home": "未发现", "version": ""}]:
        print(f"  {j['home']}  {j['version']}")
    print("== Android SDK ==")
    for s in data["android_sdk"]:
        print(f"  [{s['source']}] {s['path']}")
        print(f"     platforms={s['platforms']} build-tools={s['build-tools']} cmdline-tools={s['cmdline-tools']}")
    print("== Gradle ==")
    g = data["gradle"]
    print(f"  GRADLE_USER_HOME={g['gradle_user_home']} dists={g['wrapper_dists']}")
    print(f"  cached agp={g['agp']} kotlin={g['kotlin_plugin']}")
    print("== Android Studio ==")
    print(f"  dirs={data['android_studio']['installed_dirs'] or '未发现'}")
    print("== 历史 Android 工程 ==")
    for p in data["old_projects"]:
        print(f"  {p['path']} gradle={p.get('gradle')} agp={p.get('agp')} kotlin={p.get('kotlin')} sdk_dir={p.get('sdk_dir')}")

    missing = []
    if not data["path_tools"]["adb"]["path"]:
        missing.append("adb")
    if not data["javas"]:
        missing.append("jdk17")
    if not any("platforms" in s and s["platforms"] for s in data["android_sdk"]):
        missing.append("android-sdk-platform")
    if not data["gradle"]["wrapper_dists"]:
        missing.append("gradle-wrapper-dist")
    if missing:
        print(f"\n缺少必备项: {missing}")
        sys.exit(3)
    print("\n环境探测完成：必备 Android 开发组件齐全。")


if __name__ == "__main__":
    main()
