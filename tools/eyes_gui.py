"""DeskPet 眼睛电脑端调参面板（Tkinter，仅 Debug 版 APK 可用）。

Phase 1.5 升级：A/B/C/D 造型、四套颜色预设、渲染模式、眼睑曲率/非对称、
渐变与柔光强度、五种眨眼预览、自主小动作与意图预览、14 种情绪、语音状态模拟、
动画速度 / 随机行为频率、参数 JSON 保存恢复。

所有命令通过 adb 广播发送（tools/eyes.py），不需要重新编译安装。
用法: python tools/eyes_gui.py [--target wsa|vivo] [-s 序列号]
"""
import argparse
import base64
import json
import queue
import threading
import tkinter as tk
from pathlib import Path
from tkinter import filedialog, ttk

import eyes

STYLES = [("A 圆润竖向", "A"), ("B 柔和圆角", "B"), ("C 眼睑曲线", "C"), ("D 主视觉", "D")]
COLORS = [("Ice Blue", "ice_blue", "#83E8FF"), ("Cyan", "cyan", "#63E6F4"),
          ("Mint", "mint", "#8EF5D2"), ("Warm White", "warm_white", "#FFF1D6")]
MODES = [("纯色", "solid"), ("极轻渐变", "gradient"), ("渐变+柔光", "glow")]
EMOTIONS = [
    ("自然", "neutral"), ("开心", "happy"), ("好奇", "curious"), ("疑惑", "confused"),
    ("惊讶", "surprised"), ("难过", "sad"), ("困倦", "sleepy"), ("睡眠", "sleeping"),
    ("兴奋", "excited"), ("害羞", "shy"), ("关心", "concerned"), ("生气", "angry"),
    ("调皮", "playful"), ("放松", "relaxed"),
]
BLINKS = [("正常", "normal"), ("慢眨", "slow"), ("双眨", "double"), ("半眨", "half")]
WINK_SIDES = [("左眼眨", "left"), ("右眼眨", "right")]
MICROS = [("突然想到", "idea"), ("无聊眯眼", "bored"), ("瞥向旁边", "glance"),
          ("双眼靠拢", "cross"), ("单眼变大", "one_big"), ("困倦睁眼", "struggle"),
          ("瞌睡后清醒", "doze_wake"), ("专注看你", "focus_user"), ("放松慢眨", "relax_blink")]
INTENTS = [("观察左", "observe_left"), ("观察右", "observe_right"), ("观察四周", "observe_around"),
           ("发现新东西", "notice"), ("思考", "think"), ("发呆", "daze")]
VOICE_STATES = [("连接中", "CONNECTING"), ("聆听", "LISTENING"), ("思考", "THINKING"),
                ("说话", "SPEAKING"), ("出错", "ERROR"), ("结束", "NONE")]

# (配置键, 标签, 最小, 最大, 小数位)
SLIDERS = [
    ("lid_curve", "眼睑曲率", 0.3, 2.5, 2),
    ("lid_asym", "眼睑非对称", 0.0, 2.0, 2),
    ("gradient", "渐变强度", 0.0, 1.0, 2),
    ("glow", "柔光强度", 0.0, 1.0, 2),
    ("curvature", "轮廓弧度", 0.4, 2.0, 2),
    ("brightness", "亮度(夜间)", 0.15, 1.0, 2),
    ("gaze_scale", "视线幅度", 0.3, 2.0, 2),
    ("anim_speed", "动画速度", 0.4, 2.5, 2),
    ("behavior_rate", "随机行为频率", 0.2, 2.5, 2),
    ("blink_min", "眨眼最短(s)", 0.8, 8.0, 1),
    ("blink_max", "眨眼最长(s)", 1.5, 15.0, 1),
    # Phase 1.6 面部表情系统
    ("pupil_size", "瞳孔大小", 0.10, 0.80, 2),
    ("pupil_gain", "瞳孔移动幅度", 0.0, 2.0, 2),
    ("pupil_alpha", "瞳孔可见度", 0.0, 1.0, 2),
    ("highlight", "高光大小", 0.0, 0.80, 2),
    ("mouth_scale", "嘴巴宽度", 0.4, 1.6, 2),
    ("mouth_gap", "嘴眼间距", 0.6, 1.6, 2),
    ("nose_show", "鼻子可见度", 0.0, 1.0, 2),
    ("nose_gap", "鼻子位置", 0.5, 1.6, 2),
    ("cheek_show", "脸颊强度", 0.0, 1.0, 2),
    ("brow_show", "眉毛可见度", 0.0, 1.0, 2),
    ("brow_gap", "眉毛高度", 0.6, 1.6, 2),
    ("eye_gap", "五官间距", 0.7, 1.4, 2),
    ("face_scale", "面部比例", 0.7, 1.4, 2),
    ("motion_scale", "动作幅度", 0.0, 2.0, 2),
    ("aux_show", "辅助元素强度", 0.0, 1.0, 2),
    ("lip_sync", "口型幅度", 0.0, 1.5, 2),
]


CHARACTERS = [("A 眼睛", "a"), ("B 面部", "b"), ("C 小狗", "c")]
PUPILS = [("B1 无瞳孔", "none"), ("B2 负瞳孔", "negative"), ("B3 灵动", "lively")]
MOUTHS = [
    ("小嘴", "soft"), ("微笑", "smile"), ("大笑", "grin"), ("W嘴", "w"), ("O嘴", "o"),
    ("委屈", "frown"), ("撅嘴", "pout"), ("抿嘴", "press"), ("哈欠", "yawn"),
]
NOSES = [("三角鼻", "tri"), ("椭圆鼻", "oval"), ("曲线鼻", "curve")]
AUXES = [("无", "none"), ("泪", "tear"), ("汗", "sweat"), ("心", "heart"), ("星", "star"), ("泡", "bubble")]


class Panel:
    def __init__(self, root, serial, target):
        self.root = root
        self.serial = serial
        self.target = target
        self.queue = queue.Queue()
        root.title("DeskPet 面部表情调参面板 · Phase 1.6")
        root.geometry("660x1040")
        self._build()
        self._poll()

    # ---------- UI ----------
    def _build(self):
        pad = {"padx": 8, "pady": 4}
        outer = ttk.Frame(self.root)
        outer.pack(fill="both", expand=True)

        style_box = ttk.LabelFrame(outer, text="造型")
        style_box.pack(fill="x", **pad)
        self.style_var = tk.StringVar(value="D")
        for label, value in STYLES:
            ttk.Radiobutton(style_box, text=label, value=value, variable=self.style_var,
                            command=lambda v=value: self.send(f"style {v}")).pack(side="left", padx=5)

        color_box = ttk.LabelFrame(outer, text="颜色预设（默认 Ice Blue）")
        color_box.pack(fill="x", **pad)
        for label, pid, hexv in COLORS:
            b = tk.Button(color_box, text=f"{label}\n{hexv}", bg=hexv, width=12, relief="flat",
                          command=lambda p=pid: self.send(f"color {p}"))
            b.pack(side="left", padx=4, pady=3)

        mode_box = ttk.LabelFrame(outer, text="渲染模式")
        mode_box.pack(fill="x", **pad)
        self.mode_var = tk.StringVar(value="glow")
        for label, mid in MODES:
            ttk.Radiobutton(mode_box, text=label, value=mid, variable=self.mode_var,
                            command=lambda m=mid: self.send(f"render {m}")).pack(side="left", padx=5)

        emo_box = ttk.LabelFrame(outer, text="表情（14 种）")
        emo_box.pack(fill="x", **pad)
        for i, (label, value) in enumerate(EMOTIONS):
            ttk.Button(emo_box, text=label, width=7,
                       command=lambda v=value: self.emotion(v)).grid(row=i // 7, column=i % 7, padx=2, pady=2)
        inten = ttk.Frame(emo_box)
        inten.grid(row=2, column=0, columnspan=7, sticky="w", pady=2)
        ttk.Label(inten, text="强度").pack(side="left")
        self.intensity = tk.DoubleVar(value=1.0)
        ttk.Scale(inten, from_=0.1, to=1.0, variable=self.intensity, length=180).pack(side="left", padx=4)
        self.intensity_label = ttk.Label(inten, text="1.00")
        self.intensity_label.pack(side="left")
        self.intensity.trace_add("write", lambda *_: self.intensity_label.config(
            text=f"{self.intensity.get():.2f}"))
        ttk.Label(inten, text="  保持(ms，0=一直)").pack(side="left")
        self.duration = tk.StringVar(value="0")
        ttk.Entry(inten, textvariable=self.duration, width=6).pack(side="left", padx=4)

        blink_box = ttk.LabelFrame(outer, text="眨眼预览")
        blink_box.pack(fill="x", **pad)
        for label, bid in BLINKS:
            ttk.Button(blink_box, text=label, width=8,
                       command=lambda b=bid: self.send(f"blink {b}")).pack(side="left", padx=3, pady=3)
        for label, side in WINK_SIDES:
            ttk.Button(blink_box, text=label, width=8,
                       command=lambda s=side: self.send(f"wink {s}")).pack(side="left", padx=3, pady=3)

        act_box = ttk.LabelFrame(outer, text="自主小动作 / 视线意图预览")
        act_box.pack(fill="x", **pad)
        for i, (label, mid) in enumerate(MICROS):
            ttk.Button(act_box, text=label, width=11,
                       command=lambda m=mid: self.send(f"micro {m}")).grid(row=i // 5, column=i % 5, padx=2, pady=2)
        for i, (label, iid) in enumerate(INTENTS):
            ttk.Button(act_box, text=label, width=11,
                       command=lambda v=iid: self.send(f"intent {v}")).grid(row=2, column=i, padx=2, pady=2)

        voice_box = ttk.LabelFrame(outer, text="语音状态模拟（Mock，零付费）")
        voice_box.pack(fill="x", **pad)
        for label, st in VOICE_STATES:
            ttk.Button(voice_box, text=label, width=8,
                       command=lambda s=st: self.send(f"voice_state {s}")).pack(side="left", padx=2, pady=3)
        ttk.Button(voice_box, text="Mock 会话", command=lambda: self.send("voice mock")).pack(side="left", padx=6)
        ttk.Button(voice_box, text="结束", command=lambda: self.send("voice stop")).pack(side="left")

        face_box = ttk.LabelFrame(outer, text="角色方向 / 瞳孔 / 嘴型 / 鼻子 / 辅助元素")
        face_box.pack(fill="x", **pad)
        row0 = ttk.Frame(face_box)
        row0.pack(fill="x")
        for label, cid in CHARACTERS:
            ttk.Button(row0, text=label, width=8,
                       command=lambda v=cid: self.send(f"char {v}")).pack(side="left", padx=2, pady=2)
        ttk.Button(row0, text="口型演示", width=9,
                   command=lambda: self.send("lipdemo 8000")).pack(side="left", padx=6)
        row1 = ttk.Frame(face_box)
        row1.pack(fill="x")
        for label, pid in PUPILS:
            ttk.Button(row1, text=label, width=10,
                       command=lambda v=pid: self.send(f"pupil {v}")).pack(side="left", padx=2, pady=2)
        row2 = ttk.Frame(face_box)
        row2.pack(fill="x")
        for label, mid in MOUTHS:
            ttk.Button(row2, text=label, width=6,
                       command=lambda v=mid: self.send(f"mouth {v}")).pack(side="left", padx=1, pady=2)
        ttk.Button(row2, text="自动", width=6,
                   command=lambda: self.send("mouth auto")).pack(side="left", padx=1)
        row3 = ttk.Frame(face_box)
        row3.pack(fill="x")
        for label, nid in NOSES:
            ttk.Button(row3, text=label, width=6,
                       command=lambda v=nid: self.send(f"nose {v}")).pack(side="left", padx=2, pady=2)
        for label, aid in AUXES:
            ttk.Button(row3, text=label, width=6,
                       command=lambda v=aid: self.send(f"aux {v}")).pack(side="left", padx=1, pady=2)

        slider_box = ttk.LabelFrame(outer, text="参数（松开滑块即生效）")
        slider_box.pack(fill="x", **pad)
        self.scales = {}
        self.value_labels = {}
        for key, label, lo, hi, digits in SLIDERS:
            line = ttk.Frame(slider_box)
            line.pack(fill="x", pady=1)
            ttk.Label(line, text=label, width=12).pack(side="left")
            var = tk.DoubleVar(value=lo)
            scale = ttk.Scale(line, from_=lo, to=hi, variable=var, length=330,
                              command=lambda v, k=key, d=digits: self._on_slide(k, v, d))
            scale.pack(side="left", padx=4)
            lbl = ttk.Label(line, text=f"{lo:.{digits}f}", width=7)
            lbl.pack(side="left")
            self.scales[key] = (scale, var)
            self.value_labels[key] = (lbl, digits)
            scale.bind("<ButtonRelease-1>", lambda e, k=key: self._commit(k))

        io = ttk.Frame(outer)
        io.pack(fill="x", **pad)
        ttk.Button(io, text="睡眠", command=lambda: self.send("sleep")).pack(side="left", padx=3)
        ttk.Button(io, text="唤醒", command=lambda: self.send("wake")).pack(side="left", padx=3)
        ttk.Button(io, text="恢复默认", command=self.reset).pack(side="left", padx=3)
        ttk.Button(io, text="读取状态", command=self.refresh).pack(side="left", padx=3)
        ttk.Button(io, text="眨眼统计", command=self.blink_stats).pack(side="left", padx=3)
        ttk.Button(io, text="导出参数…", command=self.export).pack(side="left", padx=3)
        ttk.Button(io, text="导入参数…", command=self.import_).pack(side="left", padx=3)

        self.status = ttk.Label(outer, text="就绪", foreground="#0a6", wraplength=590)
        self.status.pack(fill="x", padx=10, pady=6)

    # ---------- 行为 ----------
    def _on_slide(self, key, value, digits):
        lbl, _ = self.value_labels[key]
        lbl.config(text=f"{float(value):.{digits}f}")

    def _commit(self, key):
        lbl, digits = self.value_labels[key]
        self.send(f"cfg {key} {lbl.cget('text')}")

    def emotion(self, name):
        try:
            ms = int(self.duration.get() or 0)
        except ValueError:
            ms = 0
        self.send(f"emotion {name} {self.intensity.get():.2f} {ms}")

    def reset(self):
        self.send("reset")
        self.refresh()

    def blink_stats(self):
        def work():
            r = self._send_sync("blinklog 60000 20")
            self.queue.put(("blinklog", r))
        threading.Thread(target=work, daemon=True).start()

    def export(self):
        path = filedialog.asksaveasfilename(defaultextension=".json",
                                            initialdir="artifacts/phase1_5",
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
        payload = base64.b64encode(Path(path).read_bytes()).decode("ascii")
        result = self._send_sync(f"import {payload}")
        self._set_status("导入成功" if result.get("ok") else f"导入失败 {result}")

    def refresh(self):
        result = self._send_sync("state")
        if "error" not in result:
            self._set_status(f"style={result.get('style')} emotion={result.get('emotion')} "
                             f"behavior={result.get('behavior')} fps={result.get('fps')} "
                             f"eye={result.get('eye_w')}x{result.get('eye_h')} spacing={result.get('spacing')} "
                             f"intent={result.get('intent')} micro={result.get('micro')} "
                             f"voice={result.get('voice')}")
            fr = result.get("frames") or {}
            if fr.get("n"):
                self.status.config(text=self.status.cget("text") +
                                   f"\n帧耗时 p50={fr.get('p50_ms')}ms p95={fr.get('p95_ms')}ms "
                                   f"p99={fr.get('p99_ms')}ms max={fr.get('max_ms')}ms")

    def _send_sync(self, cmd):
        try:
            return eyes.send(cmd, self.serial)
        except Exception as e:  # adb 掉线等
            return {"ok": False, "error": str(e)}

    def send(self, cmd):
        def work():
            self.queue.put((cmd, self._send_sync(cmd)))
        threading.Thread(target=work, daemon=True).start()
        self._set_status(f"发送中… {cmd}")

    def _set_status(self, text):
        self.status.config(text=text[:220])

    def _poll(self):
        try:
            while True:
                cmd, result = self.queue.get_nowait()
                if cmd == "blinklog":
                    b = (result or {}).get("blink") or {}
                    if b:
                        self._set_status(
                            f"眨眼 60s：共 {b.get('count')} 次  平均 {b.get('avg_duration_ms')}ms  "
                            f"类型 {b.get('types')}")
                    else:
                        self._set_status(f"眨眼统计失败 {result}")
                    continue
                if result.get("ok"):
                    self._set_status(f"OK  {cmd}  → style={result.get('style')} "
                                     f"emotion={result.get('emotion')} "
                                     f"eye={result.get('eye_w')}x{result.get('eye_h')} "
                                     f"intent={result.get('intent')} micro={result.get('micro')}")
                else:
                    self._set_status(f"FAIL {cmd} → {result.get('error') or result}")
        except queue.Empty:
            pass
        self.root.after(160, self._poll)


def main():
    p = argparse.ArgumentParser(description="DeskPet 眼睛调参面板")
    p.add_argument("-s", "--serial", help="ADB 设备序列号")
    p.add_argument("--target", choices=["wsa", "vivo"], default="wsa")
    args = p.parse_args()
    eyes._TARGET["value"] = args.target
    root = tk.Tk()
    Panel(root, args.serial, args.target)
    root.mainloop()


if __name__ == "__main__":
    main()
