# -*- coding: utf-8 -*-
"""Phase 7.10 采集数据 PC 端工具：增量导出 / 查询 / 回放 / 标记。

归档目录默认在仓库外：D:\\Codex\\22-手机宠物-data\\capture_archive（不提交 Git）。
用法：
  python tools/phase7/capture_tool.py export [--archive DIR]
  python tools/phase7/capture_tool.py list [--limit 20]
  python tools/phase7/capture_tool.py show <turnId|last>
  python tools/phase7/capture_tool.py play <turnId|last|path> [--kind assistant|raw|proc]
  python tools/phase7/capture_tool.py mark <turnId|last> <label> [note]
  python tools/phase7/capture_tool.py snapshot <hash>
  python tools/phase7/capture_tool.py stats
"""
import argparse
import hashlib
import json
import os
import shutil
import sys
import time

TOOLS = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
sys.path.insert(0, TOOLS)
from common import require_target, run
import phase5_tests as p5

DEV_ROOT = "/sdcard/Android/data/com.deskpet.eyes/files/captures"
DEFAULT_ARCHIVE = os.path.join(os.path.dirname(os.path.dirname(TOOLS)), "22-手机宠物-data", "capture_archive")


def adb_shell(adb, serial, cmd, timeout=60):
    return run([adb, "-s", serial, "shell", cmd], timeout=timeout)


def dev_file_size(adb, serial, path):
    _, out, _ = adb_shell(adb, serial, "stat -c %%s '%s' 2>/dev/null || echo -1" % path)
    try:
        return int((out or "").strip().splitlines()[-1])
    except Exception:
        return -1


def sha1_file(path):
    h = hashlib.sha1()
    with open(path, "rb") as f:
        for chunk in iter(lambda: f.read(65536), b""):
            h.update(chunk)
    return h.hexdigest()


def load_manifest(archive):
    p = os.path.join(archive, "manifest.json")
    if os.path.exists(p):
        try:
            return json.load(open(p, encoding="utf-8"))
        except Exception:
            pass
    return {"files": {}, "index_files": {}, "last_export_at": 0}


def save_manifest(archive, m):
    os.makedirs(archive, exist_ok=True)
    json.dump(m, open(os.path.join(archive, "manifest.json"), "w", encoding="utf-8"), ensure_ascii=False, indent=1)


def parse_index(archive):
    sessions, turns, ends, segments, marks, snapshots = {}, {}, {}, [], [], []
    speaker_updates = {}
    idx_dir = os.path.join(archive, "index")
    if not os.path.isdir(idx_dir):
        return sessions, turns, ends, segments, marks, snapshots
    for fn in sorted(os.listdir(idx_dir)):
        if not fn.endswith('.jsonl'):
            continue
        for line in open(os.path.join(idx_dir, fn), encoding='utf-8'):
            line = line.strip()
            if not line:
                continue
            try:
                o = json.loads(line)
            except Exception:
                continue
            t = o.get('type')
            if t == 'session':
                sessions[o.get('id')] = o
            elif t == 'session_end':
                ends[o.get('id')] = o
                if isinstance((o.get('meta') or {}).get('audio'), dict):
                    sessions.setdefault(o.get('id'), {}).setdefault('audio', o['meta']['audio'])
            elif t == 'turn':
                turns[o.get('id')] = o
            elif t == 'turn_speaker':
                speaker_updates[o.get('turn_id')] = o.get('speaker') or {}
            elif t == 'segment':
                segments.append(o)
            elif t == 'mark':
                marks.append(o)
            elif t == 'snapshot':
                snapshots.append(o)
    for turn_id, speaker in speaker_updates.items():
        if turn_id in turns:
            payload = turns[turn_id].setdefault('payload', {})
            payload['speaker'] = speaker
            payload['identity_result'] = speaker.get('speaker', 'unknown')
    return sessions, turns, ends, segments, marks, snapshots


def cmd_export(args):
    adb, serial = require_target('vivo', None)
    p5.ensure_app(adb, serial)
    archive = args.archive
    for d in ('index', 'audio'):
        os.makedirs(os.path.join(archive, d), exist_ok=True)
    man = load_manifest(archive)
    # 1) 索引增量（按文件大小判断变化，变化则整文件拉取）
    _, out, _ = adb_shell(adb, serial, "ls '%s/index' 2>/dev/null" % DEV_ROOT)
    idx_names = [x.strip() for x in (out or '').splitlines() if x.strip().endswith('.jsonl')]
    new_idx = 0
    for name in idx_names:
        remote = "%s/index/%s" % (DEV_ROOT, name)
        size = dev_file_size(adb, serial, remote)
        local = os.path.join(archive, 'index', name)
        old = man['index_files'].get(name, {})
        if old.get('size') == size and os.path.exists(local):
            continue
        if os.path.exists(local):
            try:
                shutil.copy2(local, local + '.bak_' + str(int(time.time())))
            except Exception:
                pass
        if os.path.exists(local + '.tmp'):
            try:
                os.remove(local + '.tmp')
            except Exception:
                pass
        run([adb, '-s', serial, 'pull', remote, local + '.tmp'], timeout=120)
        if os.path.exists(local + '.tmp'):
            os.replace(local + '.tmp', local)
            man['index_files'][name] = {'size': size, 'mtime': time.time()}
            new_idx += 1
    # 2) 解析索引得到需拉取的音频引用
    sessions, turns, ends, segments, marks, snapshots = parse_index(archive)
    refs = {}
    for sid, end in ends.items():
        audio = (end.get('meta') or {}).get('audio') or {}
        for kind, rel in audio.items():
            if rel:
                refs[rel] = sid
    for seg in segments:
        d = seg.get('data') or {}
        for k in ('raw_path', 'proc_path'):
            if d.get(k):
                refs[d[k]] = seg.get('session_id') or ''
    pulled = 0
    total_bytes = 0
    failed = []
    for rel, sid in sorted(refs.items()):
        remote = "%s/%s" % (DEV_ROOT, rel)
        local = os.path.join(archive, rel)
        os.makedirs(os.path.dirname(local), exist_ok=True)
        size = dev_file_size(adb, serial, remote)
        if size <= 0:
            continue
        prev = man['files'].get(rel, {})
        if prev.get('size') == size and os.path.exists(local):
            continue
        run([adb, '-s', serial, 'pull', remote, local + '.part'], timeout=180)
        if not os.path.exists(local + '.part'):
            failed.append(rel)
            continue
        lsize = os.path.getsize(local + '.part')
        # 完整性检查：WAV 头 + 拉取大小与设备一致
        with open(local + '.part', 'rb') as f:
            head = f.read(12)
        if lsize != size or not head.startswith(b'RIFF'):
            failed.append(rel)
            try:
                os.remove(local + '.part')
            except Exception:
                pass
            continue
        os.replace(local + '.part', local)
        man['files'][rel] = {'size': lsize, 'sha1': sha1_file(local), 'mtime': time.time()}
        pulled += 1
        total_bytes += lsize
    # 3) 通知设备已导出成功的会话（便于设备优先清理已导出数据）
    ok_sessions = sorted({sid for rel, sid in refs.items() if sid and rel in man['files'] and not any(f == rel for f in failed)})
    for i in range(0, len(ok_sessions), 20):
        chunk = ok_sessions[i:i + 20]
        p5.debug_cmd(adb, serial, 'capture markexported ' + ','.join(chunk), wait=5)
    man['last_export_at'] = int(time.time())
    save_manifest(archive, man)
    print(json.dumps({
        'ok': len(failed) == 0,
        'archive': archive,
        'index_files_pulled': new_idx,
        'audio_pulled': pulled,
        'audio_bytes': total_bytes,
        'audio_refs_total': len(refs),
        'failed': failed[:10],
        'sessions_marked_exported': len(ok_sessions),
        'turns_local': len(turns),
    }, ensure_ascii=False, indent=1))


def _resolve_turn(turns, arg):
    if arg in ('last', 'latest'):
        if not turns:
            return None
        return sorted(turns.values(), key=lambda t: t.get('started_at', 0))[-1]
    return turns.get(arg)


def cmd_list(args):
    archive = args.archive
    sessions, turns, ends, segments, marks, snapshots = parse_index(archive)
    arr = sorted(turns.values(), key=lambda t: t.get('started_at', 0), reverse=True)[:args.limit]
    mark_by_turn = {}
    for m in marks:
        if m.get('target_type') == 'turn':
            mark_by_turn.setdefault(m.get('target_id'), []).append(m.get('label'))
    for t in arr:
        p = t.get('payload') or {}
        ts = time.strftime('%m-%d %H:%M:%S', time.localtime(t.get('started_at', 0) / 1000.0))
        print('%s %-12s %-11s %-13s %-10s u=%s | a=%s %s' % (
            ts, t.get('id'), t.get('data_class') or '', t.get('status') or '',
            (p.get('model') or '')[:26],
            (p.get('user_text') or '').replace('\n', ' ')[:36],
            (p.get('assistant_text') or '').replace('\n', ' ')[:50],
            ('MARK:' + ','.join(mark_by_turn.get(t.get('id'), []))) if t.get('id') in mark_by_turn else ''))
    print('sessions=%d turns=%d segments=%d marks=%d snapshots=%d' % (len(sessions), len(turns), len(segments), len(marks), len(snapshots)))


def cmd_show(args):
    archive = args.archive
    sessions, turns, ends, segments, marks, snapshots = parse_index(archive)
    t = _resolve_turn(turns, args.turn)
    if not t:
        print('turn not found:', args.turn)
        return 1
    p = t.get('payload') or {}
    audio = (ends.get(t.get('session_id')) or {}).get('meta', {}).get('audio') or \
        (sessions.get(t.get('session_id')) or {}).get('audio') or {}
    out = {
        'turn': t.get('id'), 'session': t.get('session_id'), 'data_class': t.get('data_class'),
        'status': t.get('status'), 'started_at': t.get('started_at'),
        'model': p.get('model'), 'voice': p.get('voice'), 'prompt_hashes': p.get('prompt_hashes'),
        'user_text': p.get('user_text'), 'assistant_text': p.get('assistant_text'),
        'speaker': p.get('speaker'), 'timings': p.get('timings'), 'usage': p.get('usage'),
        'cost_est_cny': p.get('cost_est_cny'), 'interrupted': p.get('interrupted'), 'error': p.get('error'),
        'memory_result': (p.get('memory_result') or '')[:300],
        'extra': p.get('extra'), 'audio': audio,
        'marks': [m for m in marks if m.get('target_id') == t.get('id')],
    }
    print(json.dumps(out, ensure_ascii=False, indent=1))
    return 0


def cmd_play(args):
    archive = args.archive
    if os.path.exists(args.turn):
        path = args.turn
    else:
        sessions, turns, ends, segments, marks, snapshots = parse_index(archive)
        t = _resolve_turn(turns, args.turn)
        if not t:
            print('turn not found:', args.turn)
            return 1
        audio = (ends.get(t.get('session_id')) or {}).get('meta', {}).get('audio') or {}
        kind = args.kind
        rel = audio.get(kind)
        if not rel:
            print('audio not available for kind', kind, 'available:', list(audio.keys()))
            return 1
        path = os.path.join(archive, rel)
    if not os.path.exists(path):
        print('file missing:', path)
        return 1
    print('playing', path)
    try:
        import winsound
        winsound.PlaySound(path, winsound.SND_FILENAME)
    except Exception as e:
        print('playback unavailable (%s); file: %s' % (e, path))
    return 0


def cmd_mark(args):
    archive = args.archive
    sessions, turns, ends, segments, marks, snapshots = parse_index(archive)
    t = _resolve_turn(turns, args.turn)
    tid = t.get('id') if t else args.turn
    rec = {'type': 'local_mark', 'ts': int(time.time() * 1000), 'target_type': 'turn', 'target_id': tid,
           'label': args.label, 'note': args.note or ''}
    p = os.path.join(archive, 'marks_local.jsonl')
    with open(p, 'a', encoding='utf-8') as f:
        f.write(json.dumps(rec, ensure_ascii=False) + '\n')
    print('marked', tid, args.label)
    return 0


def cmd_snapshot(args):
    adb, serial = require_target('vivo', None)
    p5.ensure_app(adb, serial)
    r = p5.debug_cmd(adb, serial, 'capture snapshot ' + args.hash, wait=10)
    print(r.get('content') or json.dumps(r, ensure_ascii=False))
    return 0


def cmd_diag(args):
    adb, serial = require_target('vivo', None)
    p5.ensure_app(adb, serial)
    result = p5.debug_cmd(adb, serial, 'capture diag ' + args.state, wait=8)
    print(json.dumps(result, ensure_ascii=False, indent=1))
    return 0 if result.get('ok') else 1


def cmd_latest(args):
    """一键保存最近会话的事件、轮次和各阶段PCM，不修改设备原数据。"""
    adb, serial = require_target('vivo', None)
    p5.ensure_app(adb, serial)
    result = p5.debug_cmd(adb, serial, 'capture latest', wait=15)
    if not result.get('ok'):
        print(json.dumps(result, ensure_ascii=False))
        return 1
    session = result['session_id']
    out_dir = os.path.join(args.archive, 'diagnostics', session)
    os.makedirs(out_dir, exist_ok=True)
    remote_json = result['path']
    def pull_checked(remote, local, expected_bytes=None, wav=False):
        rc, stdout, stderr = run([adb, '-s', serial, 'pull', remote, local], timeout=120)
        if rc != 0 or not os.path.isfile(local) or os.path.getsize(local) == 0:
            raise RuntimeError('adb pull失败: ' + remote + ' ' + (stderr or stdout).strip())
        if expected_bytes is not None and os.path.getsize(local) != int(expected_bytes):
            raise RuntimeError('拉取字节数不一致: ' + remote)
        if wav:
            with open(local, 'rb') as handle:
                header = handle.read(44)
            if len(header) != 44 or header[:4] != b'RIFF' or header[8:12] != b'WAVE':
                raise RuntimeError('WAV头无效: ' + local)
            import struct
            if struct.unpack('<I', header[40:44])[0] + 44 != os.path.getsize(local):
                raise RuntimeError('WAV data长度与文件不一致: ' + local)

    audio = {}
    try:
        pull_checked(remote_json, os.path.join(out_dir, 'diagnostic.json'))
        device_root = result.get('root') or DEV_ROOT
        for kind, item in (result.get('audio') or {}).items():
            if not item.get('exists'):
                continue
            rel = item['relative_path']
            local = os.path.join(out_dir, kind + '.wav')
            pull_checked(device_root + '/' + rel, local, item.get('bytes'), wav=True)
            audio[kind] = local
    except Exception as exc:
        print(json.dumps({'ok': False, 'session_id': session, 'error': str(exc), 'audio': audio}, ensure_ascii=False))
        return 1
    timeline = result.get('timeline') or {}
    timeline_path = None
    if timeline.get('exists'):
        timeline_path = os.path.join(out_dir, 'frames.jsonl')
        pull_checked(device_root + '/' + timeline['relative_path'], timeline_path, timeline.get('bytes'))
    summary = {'ok': True, 'session_id': session, 'turn_count': result.get('turn_count'),
               'event_count': result.get('event_count'), 'directory': out_dir, 'audio': audio,
               'timeline': timeline_path}
    print(json.dumps(summary, ensure_ascii=False, indent=1))
    return 0


def cmd_stats(args):
    adb, serial = require_target('vivo', None)
    archive = args.archive
    sessions, turns, ends, segments, marks, snapshots = parse_index(archive)
    size = 0
    for root, _, files in os.walk(archive):
        for f in files:
            try:
                size += os.path.getsize(os.path.join(root, f))
            except Exception:
                pass
    state = p5.debug_cmd(adb, serial, 'capture state', wait=8)
    print(json.dumps({'archive': archive, 'archive_bytes': size, 'local_turns': len(turns),
                      'local_sessions': len(sessions), 'local_segments': len(segments),
                      'local_marks': len(marks), 'device': state}, ensure_ascii=False, indent=1))
    return 0


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('--archive', default=DEFAULT_ARCHIVE)
    sub = ap.add_subparsers(dest='cmd')
    sub.add_parser('export')
    pl = sub.add_parser('list'); pl.add_argument('--limit', type=int, default=20)
    ps = sub.add_parser('show'); ps.add_argument('turn')
    pp = sub.add_parser('play'); pp.add_argument('turn'); pp.add_argument('--kind', default='assistant')
    pm = sub.add_parser('mark'); pm.add_argument('turn'); pm.add_argument('label'); pm.add_argument('note', nargs='?', default='')
    pn = sub.add_parser('snapshot'); pn.add_argument('hash')
    sub.add_parser('stats')
    sub.add_parser('latest')
    diag = sub.add_parser('diag')
    diag.add_argument('state', choices=['on', 'off'])
    args = ap.parse_args()
    os.makedirs(args.archive, exist_ok=True)
    return {'export': cmd_export, 'list': cmd_list, 'show': cmd_show, 'play': cmd_play,
            'mark': cmd_mark, 'snapshot': cmd_snapshot, 'stats': cmd_stats, 'latest': cmd_latest,
            'diag': cmd_diag}[args.cmd](args) or 0


if __name__ == '__main__':
    sys.exit(main())
