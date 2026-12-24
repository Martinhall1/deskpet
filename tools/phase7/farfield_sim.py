# -*- coding: utf-8 -*-
"""Phase 7.13 远场/低音量离线回放对比（真机执行同一套 VAD/KWS 代码）。

- 读取 16k/16bit/mono WAV，生成衰减(0,-6,-12,-18,-24dB)与加噪变体；
- VAD：调用真机 `voice desktop sim <wav> <threshold> <confirm> <rmsRatio>`，对比不同参数/条件的检出；
- KWS：按 DesktopListener 的软件增益逻辑模拟 AGC 后调用 `wake kws <wav> desk`，评估单次“朵朵”等召回；
- 结果写入 tools/phase7/results/farfield_sim.json 并打印汇总。

注意：离线衰减/加噪只是初筛，不能替代真实远距离拾音测试。
"""
import json
import math
import os
import random
import struct
import sys
import wave

TOOLS = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
sys.path.insert(0, TOOLS)
from common import require_target, run
import phase5_tests as p5

adb, serial = require_target('vivo', None)
p5.ensure_app(adb, serial)
HERE = os.path.dirname(os.path.abspath(__file__))
SRC = sys.argv[1] if len(sys.argv) > 1 and not sys.argv[1].startswith('--') else os.path.join(TOOLS, 'output', 'raw', 'p7b_wavs')
WORK = os.path.join(TOOLS, 'output', 'raw', 'p7b_sim')
os.makedirs(WORK, exist_ok=True)
RESULTS = os.path.join(HERE, 'results')
os.makedirs(RESULTS, exist_ok=True)


def read_wav(path):
    with wave.open(path, 'rb') as w:
        assert w.getframerate() == 16000 and w.getsampwidth() == 2 and w.getnchannels() == 1, \
            (path, w.getframerate(), w.getsampwidth(), w.getnchannels())
        data = w.readframes(w.getnframes())
    return list(struct.unpack('<%dh' % (len(data) // 2), data))


def write_wav(path, samples):
    with wave.open(path, 'wb') as w:
        w.setnchannels(1)
        w.setsampwidth(2)
        w.setframerate(16000)
        w.writeframes(struct.pack('<%dh' % len(samples), *samples))


def attenuate(samples, db):
    g = 10.0 ** (db / 20.0)
    return [max(-32768, min(32767, int(s * g))) for s in samples]


def add_noise(samples, snr_db, seed=7):
    rnd = random.Random(seed)
    rms = math.sqrt(sum(s * s for s in samples) / max(1, len(samples))) or 1.0
    nrms = rms / (10.0 ** (snr_db / 20.0))
    return [max(-32768, min(32767, int(s + rnd.gauss(0, nrms)))) for s in samples]


def agc_sim(samples):
    """近似 DesktopListener 软件增益（Phase 7.13：仅放大显著高于原始噪声底的帧，目标 9000，上限 40x）。"""
    out = []
    gain = 1.0
    floor = 0.0
    for i in range(0, len(samples), 320):  # 20ms 帧
        frame = samples[i:i + 320]
        if not frame:
            break
        peak = max(abs(x) for x in frame)
        if floor <= 0:
            floor = max(peak, 8.0)
        speech_like = peak > max(45.0, floor * 2.2) and peak <= 6000
        want = min(40.0, 9000.0 / peak) if speech_like else 1.0
        if not speech_like:
            floor = floor * 0.9 + peak * 0.1 if peak < floor else floor * 0.995 + peak * 0.005
            floor = max(floor, 8.0)
        alpha = 0.6 if want > gain else 0.15
        gain += (want - gain) * alpha
        g = gain if gain > 1.05 else 1.0
        for s in frame:
            out.append(max(-32768, min(32767, int(s * g))))
    return out


def main():
    files = sorted(f for f in os.listdir(SRC) if f.endswith('.wav'))
    variants = []  # (name, path_local)
    conds = [('orig', 0), ('att-6', -6), ('att-12', -12), ('att-18', -18), ('att-24', -24)]
    for f in files:
        base = f[:-4]
        sam = read_wav(os.path.join(SRC, f))
        for cname, db in conds:
            out = os.path.join(WORK, '%s_%s.wav' % (base, cname))
            write_wav(out, attenuate(sam, db) if db else sam)
            variants.append((base, cname, out))
        # 加噪（-12dB 语音 + 10dB SNR 白噪声）
        out = os.path.join(WORK, '%s_att12_snr10.wav' % base)
        write_wav(out, add_noise(attenuate(sam, -12), 10))
        variants.append((base, 'att-12+snr10', out))
        # KWS 近似输入：AGC 后（-12dB 衰减再放大）
        outk = os.path.join(WORK, '%s_att12_agc.wav' % base)
        write_wav(outk, agc_sim(attenuate(sam, -12)))
        variants.append((base, 'att-12+agc', outk))
        # KWS 近似输入：-12dB + 10dB SNR 噪声 + AGC
        outn = os.path.join(WORK, '%s_att12_snr10_agc.wav' % base)
        write_wav(outn, agc_sim(add_noise(attenuate(sam, -12), 10)))
        variants.append((base, 'att-12+snr10+agc', outn))

    # 推送全部变体
    remote = {}
    for base, cname, path in variants:
        remote[(base, cname)] = p5.push_wav(adb, serial, path)

    out = {'generated_at': int(__import__('time').time()), 'vad': [], 'kws': []}
    # ---------------- VAD 参数对比 ----------------
    vad_targets = [('chat_work', '正常长句'), ('ask_time', '短问句'), ('kws_duoduo', '单唤朵朵'), ('chat_breakfast', '长陈述')]
    # (label, threshold, confirm, rmsRatio)
    configs = [('new_default', 0.08, 300, 0.12), ('old_rms022', 0.08, 300, 0.22),
               ('recall_t006', 0.06, 300, 0.12), ('recall_t005_c250', 0.05, 250, 0.12)]
    print('== VAD 离线回放 ==')
    for base, desc in vad_targets:
        for cname in ['orig', 'att-6', 'att-12', 'att-18', 'att-24', 'att-12+snr10']:
            rp = remote.get((base, cname))
            if not rp:
                continue
            row = {'file': base, 'cond': cname}
            for label, t, c, rr in configs:
                r = p5.debug_cmd(adb, serial, 'voice desktop sim %s %.3f %d %.2f' % (rp, t, c, rr), wait=8)
                row[label] = {'confirmed': r.get('confirmed', 0), 'rejected': r.get('rejected', 0),
                              'peak': r.get('peak'), 'noise': r.get('noise')}
            out['vad'].append(row)
            print(base, cname, ' '.join('%s=%s' % (k, row[k]['confirmed']) for k, _, _, _ in configs))

    # ---------------- KWS 单次“朵朵”等召回（AGC 近似输入 + 原始/衰减） ----------------
    kws_files = ['kws_duoduo', 'kws_duoduo2', 'kws_nihao', 'kws_zaima', 'kws_weather']
    print('== KWS 离线回放（desk 词表）==')
    for base in kws_files:
        for cname in ['orig', 'att-6', 'att-12', 'att-18', 'att-12+agc', 'att-12+snr10+agc']:
            rp = remote.get((base, cname))
            if not rp:
                continue
            r = p5.debug_cmd(adb, serial, 'wake kws %s desk' % rp, wait=12)
            kw = r.get('keyword', '')
            out['kws'].append({'file': base, 'cond': cname, 'keyword': kw})
            print(base, cname, '->', kw or '(miss)')
    p = os.path.join(RESULTS, 'farfield_sim.json')
    json.dump(out, open(p, 'w', encoding='utf-8'), ensure_ascii=False, indent=1)
    print('saved', p)


if __name__ == '__main__':
    main()
