"""MemOperator/MemReader-0.6B 本地推理客户端（llama-server OpenAI 兼容接口）。

用途：
- PC 与 vivo 真机共用同一套提示词与解析逻辑；
- 输入对话消息，输出官方 JSON（memory list + summary）；
- 负责剥离思考标签/代码围栏并鲁棒解析 JSON。
"""

import json
import os
import re
import time
import urllib.request

ROOT = os.path.dirname(os.path.abspath(__file__))
PROMPT_ZH = os.path.join(ROOT, 'prompts', 'mem_reader_zh.txt')


def load_prompt(path=PROMPT_ZH):
    return open(path, encoding='utf-8').read()


def build_conversation(messages):
    lines = []
    for m in messages:
        role = m.get('role', 'user')
        spk = m.get('speaker')
        who = f'{role}({spk})' if spk else role
        t = m.get('time', '')
        content = m.get('content', '')
        if t:
            lines.append(f'{who}: [{t}]: {content}')
        else:
            lines.append(f'{who}: {content}')
    return '\n'.join(lines)


def build_prompt(messages, template_path=PROMPT_ZH):
    tpl = load_prompt(template_path)
    conv = build_conversation(messages)
    return tpl.replace('${conversation}', conv)


def strip_thinking(text):
    return re.sub(r'<think>.*?</think>', '', text, flags=re.S).strip()


def extract_json(text):
    t = strip_thinking(text)
    t = t.strip()
    t = re.sub(r'^```(?:json)?\s*', '', t)
    t = re.sub(r'\s*```$', '', t)
    # find outermost JSON object
    start = t.find('{')
    if start < 0:
        return None
    depth = 0
    in_str = False
    esc = False
    for i in range(start, len(t)):
        ch = t[i]
        if in_str:
            if esc:
                esc = False
            elif ch == '\\':
                esc = True
            elif ch == '"':
                in_str = False
            continue
        if ch == '"':
            in_str = True
        elif ch == '{':
            depth += 1
        elif ch == '}':
            depth -= 1
            if depth == 0:
                raw = t[start:i + 1]
                try:
                    return json.loads(raw)
                except Exception:
                    try:
                        return json.loads(raw.replace('\n', ' '))
                    except Exception:
                        return None
    return None


def llm_chat(base_url, prompt, max_tokens=512, temperature=0.0, timeout=120, disable_thinking=True):
    body = {
        'messages': [{'role': 'user', 'content': prompt}],
        'temperature': temperature,
        'max_tokens': max_tokens,
        'stream': False,
    }
    if disable_thinking:
        body['chat_template_kwargs'] = {'enable_thinking': False}
    req = urllib.request.Request(
        base_url.rstrip('/') + '/v1/chat/completions',
        data=json.dumps(body).encode('utf-8'),
        headers={'Content-Type': 'application/json'},
    )
    t0 = time.time()
    with urllib.request.urlopen(req, timeout=timeout) as r:
        data = json.loads(r.read())
    dt = time.time() - t0
    choice = data['choices'][0]
    text = choice['message'].get('content') or ''
    usage = data.get('usage', {})
    timings = data.get('timings', {})
    return {
        'text': text,
        'latency_s': dt,
        'prompt_tokens': usage.get('prompt_tokens'),
        'completion_tokens': usage.get('completion_tokens'),
        'timings': timings,
    }


def extract_memories(base_url, messages, max_tokens=512, timeout=120):
    prompt = build_prompt(messages)
    res = llm_chat(base_url, prompt, max_tokens=max_tokens, timeout=timeout)
    parsed = extract_json(res['text'])
    res['parsed'] = parsed
    res['json_ok'] = parsed is not None and isinstance(parsed.get('memory list'), list)
    return res
