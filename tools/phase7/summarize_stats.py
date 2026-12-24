# -*- coding: utf-8 -*-
"""解析 dbg7 输出文件，打印 Phase 7 关键指标摘要。用法: python summarize_stats.py <dbg7输出文件>"""
import json
import sys

path = sys.argv[1]
lines = [l for l in open(path, encoding='utf-8').read().splitlines() if l.startswith('{')]
for i, l in enumerate(lines):
    try:
        o = json.loads(l)
    except Exception:
        continue
    if 'windows' in o or ('metrics' in o and 'total' in o):
        d = o['windows']['24h'] if 'windows' in o else o
        m = d.get('metrics') or {}
        print('line%d' % i, 'window', d.get('window', '24h'), 'total', d.get('total'), 'sources', d.get('sources'))
        keys = ['session_start', 'session_end', 'turn_user', 'turn_assistant', 'keep_quiet', 'ambient_fallback',
                'speech_trigger', 'speech_reject', 'suspected_false_trigger', 'suspected_missed_response',
                'lat_first_audio', 'lat_play_start', 'lat_turn', 'barge', 'turn_playback', 'speaker_identify',
                'speaker_unknown', 'speaker_switch', 'mem_write', 'mem_search', 'mem_consolidate', 'mem_correct',
                'mem_fail', 'tool_call', 'agent_think', 'agent_action', 'proactive_voice', 'proactive_decision',
                'model_call', 'realtime_usage', 'error', 'cost_cny_sum']
        for k in keys:
            v = m.get(k)
            print(' ', k, '=', json.dumps(v, ensure_ascii=False) if v else 'UNKNOWN/none')
    else:
        print('line%d' % i, l[:260])
