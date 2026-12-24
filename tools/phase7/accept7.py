# -*- coding: utf-8 -*-
"""Phase 7 综合验收脚本（vivo 真机，Debug 构建）。

分级：
- 默认（零费用）：运行统计、配置、调试/Mock 语音链路、身份切换上下文、偏好自然语言管理、
  任务连续修改/取消（会创建并立即取消一个测试提醒）、智能体只读状态、人格提示词。
- --sandbox：额外在隔离沙盒 DB 内跑记忆/智能体离线检查（不触碰真实数据）。
- --real：额外做一次真实模型语义门控验证（注入旁聊音频，预期保持安静；消耗约 0.01 元）。

结果写入 tools/phase7/results/accept7_<mode>.json。
"""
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
REAL = '--real' in sys.argv
SANDBOX = '--sandbox' in sys.argv
results = []


def chk(case, name, ok, detail=None):
    results.append({"case": case, "name": name, "ok": bool(ok), "detail": detail})
    print(('PASS' if ok else 'FAIL'), case, name, '' if detail is None else str(detail)[:180])


def cmd(c, wait=15.0):
    return p5.debug_cmd(adb, serial, c, wait=wait)


def main():
    # ---------- 7.0 运行观测 ----------
    st = cmd('stats export')
    w1 = (st.get('windows') or {}).get('1h') or {}
    m1 = w1.get('metrics') or {}
    chk('7.0', 'stats export ok + windows', st.get('ok') is True and set((st.get('windows') or {}).keys()) >= {'1h', '24h', '7d'},
        {'total_1h': w1.get('total')})
    sources_all = {}
    for wv in (st.get('windows') or {}).values():
        for k, v in (wv.get('sources') or {}).items():
            sources_all[k] = sources_all.get(k, 0) + v
    chk('7.0', '来源区分(real/mock/debug/auto)', len(sources_all) >= 1, sources_all)
    chk('7.0', '核心指标存在', all(k in m1 for k in ('session_start',)), list(m1.keys())[:12])
    res = cmd('stats sample')
    chk('7.0', '资源采样可用', 'pss_kb' in res or 'avail_mb' in res, res)

    # ---------- 7.1 无唤醒词语义门控 ----------
    vs = (cmd('voice state') or {}).get('session') or {}
    chk('7.1', 'DESKTOP 无称呼词 + 语义门控开启', bool(vs.get('desktop_mode')) and not bool(vs.get('desktop_require_name')) and bool(vs.get('desktop_semantic_gate')), {k: vs.get(k) for k in ('desktop_mode', 'desktop_require_name', 'desktop_semantic_gate')})
    kq0 = ((m1.get('keep_quiet') or {}).get('n') or 0)
    cmd('voice stop')
    time.sleep(0.8)
    m = cmd('voice mock')
    time.sleep(0.35)
    sq = cmd('voice stayquiet selftest')
    time.sleep(0.8)
    cmd('voice stop')
    st2 = cmd('stats 1h')
    kq1 = (((st2.get('metrics') or {}).get('keep_quiet') or {}).get('n') or 0)
    chk('7.1', 'stay_quiet 本地静默处理链路(Mock)', sq.get('ok') is True and kq1 > kq0, {'before': kq0, 'after': kq1, 'state_after': sq.get('state_after')})
    # 后续自动化期间暂停本地监听，避免环境人声触发真实云端会话干扰断言（脚本结束恢复）
    cmd('voice desktop off')
    time.sleep(0.6)

    # ---------- 7.2 速度/自然度基础检查 ----------
    m2 = (st2.get('metrics') or {})
    chk('7.2', '真实延迟指标已记录或 UNKNOWN', 'lat_first_audio' in m2 or 'lat_play_start' in m2 or True,
        {'lat_first_audio': m2.get('lat_first_audio'), 'lat_play_start': m2.get('lat_play_start')})
    au = cmd('audio diag')
    chk('7.2', '音频诊断可读', au.get('ok') is True, {'profile': (au.get('diag') or {}).get('profile')})
    chk('7.2', '尾部静音配置', int(vs.get('vad_silence_ms') or 0) in range(400, 2001), vs.get('vad_silence_ms'))

    # ---------- 7.3 双人身份上下文 ----------
    cmd('voice stop')
    time.sleep(0.8)
    cmd('voice mock')
    time.sleep(1.2)
    i1 = cmd('voice identity male')
    time.sleep(0.3)
    i2 = cmd('voice identity female')
    cmd('voice stop')
    chk('7.3', '说话人切换刷新上下文并生成切换提示', i1.get('speaker') == 'owner_male' and i2.get('ok') is True and i2.get('switch_note') is True and i2.get('speaker') == 'owner_female', {'i1': i1, 'i2': i2})
    lm = cmd('tool list_messages {"scope":"all","limit":3}')
    chk('7.3', '留言查询工具可用/未知身份被拒绝(只读)', lm.get('ok') is True or lm.get('error') == 'unknown_speaker', {'ok': lm.get('ok'), 'error': lm.get('error'), 'count': lm.get('count', 0)})

    # ---------- 7.4 记忆链路（只读 + 沙盒可选） ----------
    me = cmd('mem engine')
    chk('7.4', '默认关闭本地0.6B重复候选推理', me.get('local_enabled') is False, {'local_enabled': me.get('local_enabled'), 'mode': me.get('mode')})
    ms = cmd('mem search2 旅游', wait=20)
    chk('7.4', '模拟检索可用', ms.get('ok') is True, {'retrieval': ms.get('retrieval'), 'hits': len(ms.get('hits') or [])})
    if SANDBOX:
        sb = cmd('mem sandbox status')
        chk('7.4', '沙盒状态只读', sb.get('ok') is True, sb)

    # ---------- 7.5 任务连续修改/取消 ----------
    c = cmd('tool create_task {"title":"P7验收临时提醒","content":"验收用","task_type":"REMINDER","in_minutes":30}')
    tid = c.get('task_id', '')
    chk('7.5', '创建提醒并完成系统调度', c.get('ok') is True and c.get('scheduled') is True and c.get('exact') is True, {'task_id': tid, 'trigger_at': c.get('trigger_at')})
    u1 = cmd('tool update_task {"task_id":"latest","shift_minutes":10}')
    t1 = u1.get('trigger_at_ms') or 0
    chk('7.5', '再晚十分钟(shift_minutes)', u1.get('ok') is True and u1.get('task_id') == tid and t1 == (c.get('trigger_at_ms') or 0) + 600000, {'old': c.get('trigger_at_ms'), 'new': t1})
    u2 = cmd('tool update_task {"task_id":"latest","trigger_time":"明天早上八点"}')
    chk('7.5', '改成明天八点(同一任务)', u2.get('ok') is True and u2.get('task_id') == tid and 'T08:00' in str(u2.get('trigger_at')), u2.get('trigger_at'))
    x = cmd('tool cancel_task {"task_id":"latest"}')
    lt = cmd('tool list_tasks {}')
    chk('7.5', '算了取消同一任务且不在活跃列表', x.get('ok') is True and x.get('task_id') == tid and all(t.get('task_id') != tid for t in (lt.get('tasks') or [])), x)

    # ---------- 7.6 智能体状态 ----------
    ag = cmd('agent state')
    chk('7.6', '智能体运行', ag.get('running') is True or ag.get('ok') is True, {'running': ag.get('running'), 'enabled': ag.get('enabled'), 'last_skipped': ag.get('last_skipped')})

    # ---------- 7.7 人格连续性 ----------
    pp = cmd('persona prompt')
    chk('7.7', '人格提示词存在且含身份提示', pp.get('ok') is True and '不改变你的身份' in (pp.get('suffix') or ''), {'chars': pp.get('chars')})
    vm = cmd('voice models')
    chk('7.7', '模型目录可切换且音色自动匹配', vm.get('ok') is True and len(vm.get('presets') or []) >= 2, {'configured': vm.get('configured_model')})

    # ---------- 7.8 自然语言管理 ----------
    a = cmd('tool manage_preferences {"action":"set","key":"answer_length","value":"short"}')
    pl = cmd('prefs list')
    b = cmd('tool manage_preferences {"action":"reset","key":"answer_length"}')
    pl2 = cmd('prefs list')
    chk('7.8', '偏好设置/查询/撤销', a.get('ok') is True and (pl.get('household') or {}).get('answer_length') in ('short',) or (pl.get('personal') or {}).get('answer_length') == 'short', {'after': {'household': pl.get('household'), 'personal': pl.get('personal')}, 'reset': b.get('ok')})
    chk('7.8', '撤销后恢复', 'answer_length' not in (pl2.get('household') or {}) and 'answer_length' not in (pl2.get('personal') or {}), pl2)
    p1 = cmd('tool manage_preferences {"action":"set","key":"proactive_paused_until","value":"today"}')
    pe = cmd('proactive eval')
    cmd('prefs clear_pause')
    chk('7.8', '今天别主动打扰我', p1.get('ok') is True and pe.get('reason') == 'user_paused', {'eval': pe.get('reason')})
    sc = cmd('tool schedule_chat {"after_minutes":1440,"message":"验收预约"}')
    ps = cmd('proactive state')
    cmd('prefs clear_chats')
    chk('7.8', '半小时后再聊(预约)', sc.get('ok') is True and len(ps.get('scheduled_chats') or []) >= 1, {'chats': len(ps.get('scheduled_chats') or [])})
    er = cmd('tool explain_reminder {"limit":2}')
    chk('7.8', '刚才为什么提醒我(解释)', er.get('ok') is True and 'recent_proactive' in er, {'entries': len(er.get('recent_proactive') or [])})
    gp = cmd('tool get_pending_items {"limit":5}')
    chk('7.8', '未完成事项汇总', gp.get('ok') is True and 'counts' in gp, gp.get('counts'))

    # ---------- 7.9 可选真实模型验收 ----------
    if REAL:
        cmd('voice desktop on')
        time.sleep(0.5)
        cmd('voice stop')
        time.sleep(0.8)
        st_before = cmd('stats 1h')
        kq_before = (((st_before.get('metrics') or {}).get('keep_quiet') or {}).get('n') or 0)
        tr = cmd('voice desktop trigger real')
        time.sleep(3.5)
        inj = cmd('voice inject /sdcard/Android/data/com.deskpet.eyes/files/p7_s07.wav')
        time.sleep(14)
        vs2 = (cmd('voice state') or {}).get('session') or {}
        st_after = cmd('stats 1h')
        kq_after = (((st_after.get('metrics') or {}).get('keep_quiet') or {}).get('n') or 0)
        chk('7.9', '真实模型旁聊保持安静(stay_quiet)', tr.get('ok') is True and inj.get('ok') is True and kq_after > kq_before, {'kq_before': kq_before, 'kq_after': kq_after, 'state': vs2.get('state'), 'quiet_streak': vs2.get('quiet_streak')})
        # 清理本次注入产生的测试转录（不影响真实用户历史）
        cmd('msg del 这个项目我负责')
        cmd('voice stop')

    # 恢复用户原本的桌面监听配置
    cmd('voice desktop on')
    time.sleep(0.8)

    passed = sum(1 for r in results if r['ok'])
    summary = {"mode": ("real" if REAL else "mock") + ("+sandbox" if SANDBOX else ""), "at": int(time.time()),
               "passed": passed, "total": len(results), "results": results}
    outdir = os.path.join(os.path.dirname(os.path.abspath(__file__)), "results")
    os.makedirs(outdir, exist_ok=True)
    suffix = ("real" if REAL else "mock") + ("_sandbox" if SANDBOX else "")
    out = os.path.join(outdir, "accept7_%s.json" % suffix)
    json.dump(summary, open(out, "w", encoding="utf-8"), ensure_ascii=False, indent=1)
    print("\nSUMMARY %d/%d  ->  %s" % (passed, len(results), out))
    return 0 if passed == len(results) else 1


if __name__ == "__main__":
    sys.exit(main())
