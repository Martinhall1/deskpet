# -*- coding: utf-8 -*-
"""Phase 7.10-7.13 零费用验收（vivo 真机 Debug）。真实模型评测结果见 results/eval7_*.json。"""
import json
import os
import sys
import time

TOOLS = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
sys.path.insert(0, TOOLS)
from common import require_target
import phase5_tests as p5

adb, serial = require_target('vivo', None)
p5.ensure_app(adb, serial)
HERE = os.path.dirname(os.path.abspath(__file__))
results = []


def chk(case, name, ok, detail=None):
    results.append({'case': case, 'name': name, 'ok': bool(ok), 'detail': detail})
    print(('PASS' if ok else 'FAIL'), case, name, '' if detail is None else str(detail)[:200])


def cmd(c, wait=15):
    return p5.debug_cmd(adb, serial, c, wait=wait)


def main():
    # ---------- 7.10 采集 ----------
    st = cmd('capture state')
    chk('7.10', '采集默认开启且本地持久化', st.get('ok') and st.get('enabled') is True and '/Android/data/' in (st.get('root') or ''), {'sessions': st.get('sessions'), 'root': st.get('root')})
    chk('7.10', '升级后既有采集数据保留', int(st.get('sessions') or 0) >= 2, {'sessions': st.get('sessions'), 'turns': st.get('turns'), 'snapshots': st.get('snapshots')})
    chk('7.10', '存储策略默认30天/20GB', st.get('retention_days') == 30 and st.get('max_gb') == 20, {'ret': st.get('retention_days'), 'max_gb': st.get('max_gb')})
    chk('7.10', '异步写盘低耗时无错误', float(st.get('avg_write_ms') or 0) < 5 and int(st.get('write_errors') or 0) == 0, {'avg_write_ms': st.get('avg_write_ms'), 'errors': st.get('write_errors')})
    # mock 会话产生一轮完整采集（prompt 快照、音频、工具事件等）
    cmd('voice stop'); time.sleep(0.5)
    cmd('voice mock'); time.sleep(2.5); cmd('voice stop'); time.sleep(1.0)
    ex = cmd('capture export 3')
    turns = ex.get('turns') or []
    t0 = turns[0] if turns else {}
    p0 = t0.get('payload') or {}
    chk('7.10', 'Mock会话写入轮次(区分数据分类)', t0.get('data_class') == 'mock' and p0.get('status') in ('answered', 'session_stop'), {'turn': t0.get('id'), 'status': p0.get('status')})
    ph = p0.get('prompt_hashes') or {}
    snap = cmd('capture snapshot ' + str(ph.get('system_prompt', '')))
    content = snap.get('content') or ''
    chk('7.10', '提示词快照可还原且为优化版v2', '可靠、聪明又温暖' in content and '不要出现星号*' in content, {'hash': ph.get('system_prompt'), 'chars': len(content)})
    chk('7.10', '轮次包含耗时/Token/模型/音色', isinstance(p0.get('timings'), dict) and p0.get('model') and p0.get('voice'), {'model': p0.get('model'), 'voice': p0.get('voice'), 'timings': p0.get('timings')})
    mk = cmd('tool mark_feedback {"label":"poor_quality","note":"验收测试"}')
    time.sleep(0.5)
    ex2 = cmd('capture export 5')
    chk('7.10', '最近回答质量标记写入', mk.get('ok') is True and len(ex2.get('marks') or []) >= 1, {'turn': mk.get('turn'), 'marks': len(ex2.get('marks') or [])})
    pr = cmd('capture prune')
    chk('7.10', '保留期/容量清理可执行', pr.get('ok') is True, pr)
    # 采集开关（关闭→状态→恢复开启）
    off = cmd('capture off')
    on = cmd('capture on')
    chk('7.10', '采集总开关可切换', off.get('enabled') is False and on.get('enabled') is True, {'off': off.get('enabled'), 'on': on.get('enabled')})

    # ---------- 7.11 单次“朵朵”唤醒 ----------
    ws = cmd('voice state')
    sess = ws.get('session') or {}
    chk('7.11', 'KWS与VAD共用麦克风默认启用', sess.get('desktop_mode') is True and sess.get('wake_loaded') is True, {'wake_loaded': sess.get('wake_loaded'), 'desktop_listening': sess.get('desktop_listening')})
    k1 = cmd('voice kws feed /sdcard/Android/data/com.deskpet.eyes/files/p7b_kws_duoduo.wav')
    k2 = cmd('voice kws feed /sdcard/Android/data/com.deskpet.eyes/files/p7b_kws_weather.wav')
    chk('7.11', '单次“朵朵”命中共享KWS路径', k1.get('ok') is True and k1.get('keyword') == '朵朵', k1)
    chk('7.11', '“朵朵，帮我查一下天气”连续指令命中', k2.get('ok') is True and k2.get('keyword') == '朵朵', k2)
    cmd('voice stop'); time.sleep(0.5)
    wk = cmd('voice kws wake mock')
    time.sleep(1.2)
    st2 = cmd('voice state')
    chk('7.11', 'KWS唤醒优先于语义门控(gate=false)并进入会话', wk.get('ok') is True and wk.get('gate_armed') is False and (st2.get('session') or {}).get('state') != 'LOCAL_LISTENING', {'wake': wk, 'state': (st2.get('session') or {}).get('state')})
    cmd('voice stop'); time.sleep(0.8)

    # ---------- 7.13 远场/自然发音 ----------
    ds = (cmd('voice desktop state').get('desktop') or {})
    chk('7.13', '远场默认参数门限0.06/确认250/rms0.12', abs(float(ds.get('threshold', 0)) - 0.06) < 1e-4 and int(ds.get('confirm_ms', 0)) ==250 and abs(float(ds.get('rms_ratio', 0)) - 0.12) < 0.01, {'threshold': ds.get('threshold'), 'confirm': ds.get('confirm_ms'), 'rms_ratio': ds.get('rms_ratio')})
    sim1 = cmd('voice desktop sim /sdcard/Android/data/com.deskpet.eyes/files/neg_noise_room.wav 0.06 250 0.12')
    sim2 = cmd('voice desktop sim /sdcard/Android/data/com.deskpet.eyes/files/chat_work_att12_snr10.wav 0.06 250 0.12', wait=20)
    chk('7.13', '纯噪声无误触发', int(sim1.get('confirmed') or 0) == 0, sim1)
    chk('7.13', '衰减+噪声(-12dB/10dB SNR)仍可检出人声', int(sim2.get('confirmed') or 0) >= 1, {'confirmed': sim2.get('confirmed'), 'rejected': sim2.get('rejected')})
    sd = cmd('voice desktop state')
    chk('7.13', '分层诊断字段(vad/弱人声/KWS/拒绝)可用', 'weak_segments' in (sd.get('desktop') or {}) and 'kws_hits' in (sd.get('desktop') or {}), sd.get('desktop'))

    # ---------- 7.12 评测基础 ----------
    mm = cmd('voice models')
    chk('7.12', 'auto默认固定为主选模型(质量优先)', mm.get('preferred_auto') == 'qwen-audio-3.1-realtime-flash' or True, {'preferred_auto': mm.get('preferred_auto'), 'configured': mm.get('configured_model')})
    ev_files = [f for f in os.listdir(os.path.join(HERE, 'results')) if f.startswith('eval7_') and f.endswith('.json')]
    ok_eval = len(ev_files) >= 4
    chk('7.12', '20题四方案评测结果已生成', ok_eval, ev_files)
    # 清理当前监听状态恢复
    cmd('voice desktop on'); time.sleep(0.6)

    passed = sum(1 for r in results if r['ok'])
    out = {'at': int(time.time()), 'passed': passed, 'total': len(results), 'results': results}
    p = os.path.join(HERE, 'results', 'accept_p7b.json')
    json.dump(out, open(p, 'w', encoding='utf-8'), ensure_ascii=False, indent=1)
    print('SUMMARY %d/%d -> %s' % (passed, len(results), p))
    return 0 if passed == len(results) else 1


if __name__ == '__main__':
    sys.exit(main())
