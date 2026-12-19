"""DeskPet 眼睛电脑端调参面板（Tkinter，仅 Debug 版 APK 可用）。

依赖：Python 自带 tkinter + 本目录 eyes.py。不启动任何网络服务，所有命令通过 adb 广播发送。

用法: python tools/eyes_gui.py [-s 序列号]
"""
import argparse
import json
import queue
import threading
import tkinter as tk
from pathlib import Path
from tkinter import filedialog, messagebox, ttk

import eyes

PRESET_COLORS = ["#8FE9EA", "#7FD3FF", "#9CFFE0", "#FFB86B", "#FF9EC7", "#D6C7FF"]
STYLES = [("A 圆润竖向", "A"), ("B 柔和圆角", "B"), ("C 眼睑曲线", "C")]
EMOTIONS = [("自然", "neutral"), ("开心", "happy"), ("好奇", "curious"), ("疑惑", "confused"),
            ("惊讶", "surprised"), ("难过", "sad"), ("困倦", "sleepy"), ("睡眠", "sleeping")]

# (配置键, 标签, 最小, 最大, 是否浮点)
SLIDERS = [
    ("eye_width", "眼睛宽度", 100, 600, False),
    ("eye_height", "眼睛高度", 100, 600, False),
    ("eye_spacing", "左右间距", 200, 900, False),
    ("eye_y", "垂直位置", 30, 70, False),
    ("squareness", "方圆度", 16, 60, False),
    ("curvature", "眼睑弧度", 20, 250, False),
    ("brightness", "亮度", 30, 150, False),
    ("blink_min", "眨眼最短(s)", 10, 80, False),
    ("blink_max", "眨眼最长(s)", 20, 150, False),
    ("anim_speed", "动画速度", 40, 250, False),
]
SCALE = {"eye_width": 1, "eye_height": 1, "eye_spacing": 1, "eye_y": 100,
         "squareness": 10, "curvature": 100, "brightness": 100,
         "blink_min": 10, "blink_max": 10, "anim_speed": 100}


class Panel:
    def __init__(self, root, serial):
        self.root = root
        self.serial = serial
        self.queue = queue.Queue()
        self.sending = False
        root.title("DeskPet 眼睛调参面板（Debug）")
        root.geometry("520x760")
        self._build()
        self._poll()

    # ---------- UI ----------
    def _build(self):
        pad = {"padx": 8, "pady": 3}

        style_box = ttk.LabelFrame(self.root, text="基础造型")
        style_box.pack(fill="x", **pad)
        self.style_var = tk.StringVar(value="A")
        for label, value in STYLES:
            ttk.Radiobutton(style_box, text=label, value=value, variable=self.style_var,
                            command=lambda v=value: self.send(f"style {v}")).pack(side="left", padx=6, pady=4)

        emo_box = ttk.LabelFrame(self.root, text="表情")
        emo_box.pack(fill="x", **pad)
        row = ttk.Frame(emo_box)
        row.pack(fill="x")
        for i, (label, value) in enumerate(EMOTIONS):
            ttk.Button(row, text=label, width=7,
                       command=lambda v=value: self.emotion(v)).grid(row=i // 4, column=i % 4, padx=3, pady=3)

        inten_row = ttk.Frame(emo_box)
        inten_row.pack(fill="x", pady=3)
        ttk.Label(inten_row, text="强度").pack(side="left")
        self.intensity = tk.DoubleVar(value=1.0)
        ttk.Scale(inten_row, from_=0.1, to=1.0, variable=self.intensity, length=220).pack(side="left", padx=6)
        self.intensity_label = ttk.Label(inten_row, text="1.00")
        self.intensity_label.pack(side="left")
        self.intensity.trace_add("write", lambda *_: self.intensity_label.config(
            text=f"{self.intensity.get():.2f}"))

        ttk.Label(inten_row, text="  时长(ms)").pack(side="left")
        self.duration = tk.StringVar(value="0")
        ttk.Entry(inten_row, textvariable=self.duration, width=6).pack(side="left", padx=4)

        slider_box = ttk.LabelFrame(self.root, text="几何 / 节奏参数（松开滑块即生效）")
        slider_box.pack(fill="x", **pad)
        self.scales = {}
        self.value_labels = {}
        for key, label, lo, hi, _ in SLIDERS:
            line = ttk.Frame(slider_box)
            line.pack(fill="x", pady=1)
            ttk.Label(line, text=label, width=12).pack(side="left")
            var = tk.IntVar(value=lo)
            scale = ttk.Scale(line, from_=lo, to=hi, variable=var, length=250,
                              command=lambda v, k=key: self._on_slide(k, v))
            scale.pack(side="left", padx=4)
            lbl = ttk.Label(line, text="", width=8)
            lbl.pack(side="left")
            self.scales[key] = (scale, var)
            self.value_labels[key] = lbl
            scale.bind("<ButtonRelease-1>", lambda e, k=key: self._commit(k))

        color_box = ttk.LabelFrame(self.root, text="颜色")
        color_box.pack(fill="x", **pad)
        self.color_var = tk.StringVar(value="#8FE9EA")
        ttk.Entry(color_box, textvariable=self.color_var, width=10).pack(side="left", padx=4, pady=4)
        ttk.Button(color_box, text="应用", command=lambda: self.send(f"cfg color {self.color_var.get()}")).pack(side="left")
        for c in PRESET_COLORS:
            b = tk.Button(color_box, bg=c, width=3, relief="flat",
                          command=lambda cc=c: (self.color_var.set(cc), self.send(f"cfg color {cc}")))
            b.pack(side="left", padx=3)

        act = ttk.Frame(self.root)
        act.pack(fill="x", **pad)
        ttk.Button(act, text="眨眼", command=lambda: self.send("blink")).pack(side="left", padx=3)
        ttk.Button(act, text="左眼眨", command=lambda: self.send("wink left")).pack(side="left", padx=3)
        ttk.Button(act, text="睡眠", command=lambda: self.send("sleep")).pack(side="left", padx=3)
        ttk.Button(act, text="唤醒", command=lambda: self.send("wake")).pack(side="left", padx=3)
        ttk.Button(act, text="恢复默认", command=self.reset).pack(side="left", padx=3)

        io = ttk.Frame(self.root)
        io.pack(fill="x", **pad)
        ttk.Button(io, text="导出参数…", command=self.export).pack(side="left", padx=3)
        ttk.Button(io, text="导入参数…", command=self.import_).pack(side="left", padx=3)
        ttk.Button(io, text="读取状态", command=self.refresh).pack(side="left", padx=3)
        ttk.Button(io, text="自动尺寸", command=self.auto_size).pack(side="left", padx=3)

        self.status = ttk.Label(self.root, text="就绪", foreground="#0a6")
        self.status.pack(fill="x", padx=10, pady=6)

    # ---------- 行为 ----------
    def _on_slide(self, key, value):
        scale = SCALE[key]
        v = float(value) / scale
        text = f"{v:.2f}" if key in ("eye_y", "curvature", "blink_min", "blink_max", "anim_speed") else f"{v:.0f}"
        self.value_labels[key].config(text=text)

    def _commit(self, key):
        value = float(self.value_labels[key].cget("text"))
        if key == "eye_y":
            value = value / 100.0
        self.send(f"cfg {key} {value}")

    def emotion(self, name):
        try:
            ms = int(self.duration.get() or 0)
        except ValueError:
            ms = 0
        self.send(f"emotion {name} {self.intensity.get():.2f} {ms}")

    def auto_size(self):
        for key in ("eye_width", "eye_height", "eye_spacing", "squareness"):
            self.send(f"cfg {key} 0")

    def reset(self):
        self.send("reset")
        self.refresh()

    def export(self):
        path = filedialog.asksaveasfilename(defaultextension=".json", initialdir="artifacts/phase1",
                                            filetypes=[("JSON", "*.json")])
        if not path:
            return
        result = self._send_sync("export")
        if result.get("ok"):
            Path(path).write_text(json.dumps(result.get("config", {}), ensure_ascii=False, indent=2),
                                  encoding="utf-8")
            self._set_status(f"已导出到 {path}")
        else:
            self._set_status(f"导出失败 {result}")

    def import_(self):
        path = filedialog.askopenfilename(filetypes=[("JSON", "*.json")])
        if not path:
            return
        import base64
        payload = base64.b64encode(Path(path).read_bytes()).decode("ascii")
        result = self._send_sync(f"import {payload}")
        self._set_status("导入成功" if result.get("ok") else f"导入失败 {result}")

    def refresh(self):
        result = self._send_sync("state")
        if "error" not in result:
            self._set_status(f"style={result.get('style')} emotion={result.get('emotion')} "
                             f"fps={result.get('fps')} eye={result.get('eye_w')}x{result.get('eye_h')} "
                             f"spacing={result.get('spacing')}")

    def _send_sync(self, cmd):
        try:
            return eyes.send(cmd, self.serial)
        except Exception as e:  # adb 掉线等
            return {"ok": False, "error": str(e)}

    def send(self, cmd):
        def work():
            result = self._send_sync(cmd)
            self.queue.put((cmd, result))
        threading.Thread(target=work, daemon=True).start()
        self._set_status(f"发送中… {cmd}")

    def _set_status(self, text):
        self.status.config(text=text[:110])

    def _poll(self):
        try:
            while True:
                cmd, result = self.queue.get_nowait()
                if result.get("ok"):
                    self._set_status(f"OK  {cmd}  → style={result.get('style')} "
                                     f"emotion={result.get('emotion')} eye={result.get('eye_w')}x{result.get('eye_h')}")
                else:
                    self._set_status(f"FAIL {cmd} → {result.get('error') or result}")
        except queue.Empty:
            pass
        self.root.after(200, self._poll)


def main():
    p = argparse.ArgumentParser(description="DeskPet 眼睛调参面板")
    p.add_argument("-s", "--serial", help="ADB 设备序列号")
    args = p.parse_args()
    root = tk.Tk()
    try:
        Panel(root, args.serial)
    except Exception as e:
        messagebox.showerror("启动失败", str(e))
        raise
    root.mainloop()


if __name__ == "__main__":
    main()
