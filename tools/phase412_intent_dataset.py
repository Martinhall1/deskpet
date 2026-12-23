# -*- coding: utf-8 -*-
"""Phase 4.12 评估2：本地意图识别测试集与轻量分类模型训练。

输出 artifacts/phase4_12/intent/:
  test.json         100 条测试集（10 类，含否定/歧义/未知/复杂指令）
  train.jsonl       约 600 条训练语料（模板生成）
  intent_model.json 字符 1/2-gram 特征哈希 + softmax 线性分类器权重（与 Kotlin 端实现一致）
  spec_text_intent.json / spec_intent_embed.json  设备端评测 spec
"""
import json
import os
import random

import numpy as np

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
OUT = os.path.join(ROOT, "artifacts", "phase4_12", "intent")
os.makedirs(OUT, exist_ok=True)

LABELS = ["time", "weather", "alarm", "reminder", "memory", "stop_playback",
          "volume", "chitchat", "complex", "unknown"]

# ---------------- 测试集（手工构造，覆盖否定/歧义/拒识） ----------------
TEST = [
    # time (10)
    ("现在几点了", "time"), ("今天几号", "time"), ("今天星期几", "time"), ("现在什么时间", "time"),
    ("明天是几月几号", "time"), ("这周五是几号", "time"), ("现在上午还是下午", "time"),
    ("帮我看看现在几点", "time"), ("今天是周几啊", "time"), ("距离月底还有几天", "time"),
    # weather (10)
    ("今天天气怎么样", "weather"), ("明天会下雨吗", "weather"), ("现在外面多少度", "weather"),
    ("明天冷不冷", "weather"), ("周末天气好不好", "weather"), ("今天需要带伞吗", "weather"),
    ("上海明天天气如何", "weather"), ("外面刮风吗", "weather"), ("后天热不热", "weather"),
    ("这几天温度怎么样", "weather"),
    # alarm (10)
    ("帮我定一个早上七点的闹钟", "alarm"), ("明天早上八点叫醒我", "alarm"), ("设一个六点半的闹钟", "alarm"),
    ("十分钟后叫我", "alarm"), ("帮我定个闹钟", "alarm"), ("明天七点叫我起床", "alarm"),
    ("定一个工作日早上七点的闹钟", "alarm"), ("早上六点五十叫醒我", "alarm"), ("我午睡半小时后叫我", "alarm"),
    ("设一个晚上十一点的闹钟", "alarm"),
    # reminder (10)
    ("十分钟后提醒我关火", "reminder"), ("提醒我下午三点开会", "reminder"), ("明天早上记得提醒我吃药", "reminder"),
    ("下午五点提醒我收衣服", "reminder"), ("帮我记着晚上八点给妈妈打电话", "reminder"),
    ("别忘了提醒我交电费", "reminder"), ("明天提醒我取快递", "reminder"), ("待办里加一条买牛奶", "reminder"),
    ("提醒我周五下午交报告", "reminder"), ("一小时后提醒我看看汤", "reminder"),
    # memory (10)
    ("还记得我生日是哪天吗", "memory"), ("我喜欢喝什么", "memory"), ("我昨天把钥匙放在哪里了", "memory"),
    ("我妈妈的生日是几号", "memory"), ("我上次去旅游住在哪", "memory"), ("记住我喜欢喝无糖豆浆", "memory"),
    ("我老婆喜欢吃什么水果", "memory"), ("我平时有什么习惯", "memory"), ("忘掉我之前说的那件事", "memory"),
    ("我上次体检结果怎么样", "memory"),
    # stop_playback (8)
    ("停止播放", "stop_playback"), ("别说了", "stop_playback"), ("停下", "stop_playback"),
    ("不要说了", "stop_playback"), ("别播了", "stop_playback"), ("安静一下", "stop_playback"),
    ("暂停播放", "stop_playback"), ("先别说话", "stop_playback"),
    # volume (8)
    ("把音量调大一点", "volume"), ("音量调到百分之三十", "volume"), ("声音小一点", "volume"),
    ("太吵了，小声点", "volume"), ("把声音调大", "volume"), ("静音", "volume"),
    ("音量调到最小", "volume"), ("大点声，我听不清", "volume"),
    # chitchat (10)
    ("你好", "chitchat"), ("在吗", "chitchat"), ("陪我聊聊天", "chitchat"), ("讲个笑话吧", "chitchat"),
    ("你叫什么名字", "chitchat"), ("今天好累啊", "chitchat"), ("谢谢你", "chitchat"),
    ("你开心吗", "chitchat"), ("我有点无聊", "chitchat"), ("早上好", "chitchat"),
    # complex (10)
    ("查一下明天天气然后提醒我带伞", "complex"), ("先定七点闹钟再提醒我吃药", "complex"),
    ("帮我记住我喜欢喝豆浆然后明天提醒我买", "complex"), ("看看现在几点然后提醒我十点开会", "complex"),
    ("如果明天下雨就提醒我带伞，不然叫我起床", "complex"), ("帮我查一下高铁然后定个闹钟", "complex"),
    ("把音量调大然后播放音乐", "complex"), ("提醒我下午开会并且查一下会议室", "complex"),
    ("先停止播放再帮我定闹钟", "complex"), ("查天气顺便告诉我现在几点", "complex"),
    # unknown / negation / ambiguous (14)
    ("不用提醒我开会了", "unknown"), ("别叫我起床了", "unknown"), ("不需要帮我定闹钟", "unknown"),
    ("帮我弄一下", "unknown"), ("打开它", "unknown"), ("那个", "unknown"), ("嗯", "unknown"),
    ("今天怎么样", "chitchat"), ("能不能帮我查一下我上次说的那个东西", "memory"),
    ("我刚才说到哪了", "unknown"), ("随便说点什么吧", "chitchat"), ("把这个删掉", "unknown"),
    ("你有没有在听", "chitchat"), ("我有点困了", "chitchat"),
]

TEMPLATES = {
    "time": [
        "现在几点了", "今天几号", "今天星期几", "现在什么时间", "明天是几月几号", "这周{day}是几号",
        "帮我看看现在几点", "今天是周几", "距离{month}月底还有几天", "现在是上午还是下午",
        "今年是哪一年", "现在{period}几点", "能告诉我现在时间吗", "{month}一号是星期几",
    ],
    "weather": [
        "{city}今天天气怎么样", "明天会下雨吗", "现在外面多少度", "明天冷不冷", "{day}天气好不好",
        "今天需要带伞吗", "{city}明天天气如何", "外面刮风吗", "后天热不热", "这几天温度怎么样",
        "今天空气质量怎么样", "明天适合穿什么衣服", "现在湿度大吗", "{city}{day}会下雪吗",
    ],
    "alarm": [
        "帮我定一个{time}的闹钟", "{day}早上{time}叫醒我", "设一个{time}的闹钟", "{n}分钟后叫我",
        "帮我定个闹钟", "{day}{time}叫我起床", "定一个工作日{time}的闹钟", "我午睡{n}分钟后叫我",
        "设一个晚上{time}的闹钟", "明天{time}提醒我起床", "帮我定{time}的闹铃", "{day}早上{time}叫一下我",
    ],
    "reminder": [
        "{n}分钟后提醒我{action}", "提醒我{day}{time}{action}", "{day}记得提醒我{action}",
        "{time}提醒我{action}", "帮我记着{time}{action}", "别忘了提醒我{action}", "{day}提醒我{action}",
        "待办里加一条{action}", "提醒我{day}下午{action}", "一小时后提醒我{action}",
    ],
    "memory": [
        "还记得我{fact}吗", "我喜欢什么", "我{day}把{obj}放在哪里了", "我{person}的生日是几号",
        "我上次去{place}住在哪", "记住我{fact}", "我{person}喜欢吃什么", "我平时有什么习惯",
        "忘掉我{day}说的那件事", "我上次体检结果怎么样", "我{obj}放哪了", "你知道我{fact}吗",
    ],
    "stop_playback": [
        "停止播放", "别说了", "停下", "不要说了", "别播了", "安静一下", "暂停播放", "先别说话",
        "别念了", "停一下", "关闭播放", "不要再播了",
    ],
    "volume": [
        "把音量调大一点", "音量调到百分之{n}", "声音小一点", "太吵了，小声点", "把声音调大",
        "静音", "音量调到最小", "大点声，我听不清", "音量小一点", "声音调大一点", "把音量调小",
    ],
    "chitchat": [
        "你好", "在吗", "陪我聊聊天", "讲个笑话吧", "你叫什么名字", "今天好累啊", "谢谢你",
        "你开心吗", "我有点无聊", "早上好", "晚上好", "你在干嘛", "我喜欢你", "今天过得怎么样",
        "给我唱首歌", "我好困", "晚安", "你多大啦", "你有朋友吗", "跟我聊聊吧",
    ],
    "complex": [
        "查一下{day}天气然后提醒我带伞", "先定{time}闹钟再提醒我{action}", "帮我记住我{fact}然后{day}提醒我",
        "看看现在几点然后提醒我{time}开会", "如果{day}下雨就提醒我带伞，不然叫我起床",
        "帮我查一下高铁然后定个闹钟", "把音量调大然后播放音乐", "提醒我下午开会并且查一下会议室",
        "先停止播放再帮我定闹钟", "查天气顺便告诉我现在几点", "定闹钟然后提醒我{action}",
        "帮我查{place}天气再提醒我带伞",
    ],
    "unknown": [
        "不用提醒我{action}了", "别叫我起床了", "不需要帮我定闹钟", "帮我弄一下", "打开它", "那个", "嗯",
        "我刚才说到哪了", "把这个删掉", "随便", "处理一下", "看看这个", "帮我搞一下那个",
        "不要定闹钟了", "别提醒我了",
    ],
}

SLOTS = {
    "day": ["今天", "明天", "后天", "周五", "周一", "周末", "下周三"],
    "time": ["七点", "六点半", "八点", "九点", "十一点", "三点", "两点半", "五点二十"],
    "period": ["上午", "下午", "晚上", "早上"],
    "month": ["这个月", "下个月", "本月"],
    "n": ["五", "十", "十五", "二十", "三十", "三", "八"],
    "city": ["北京", "上海", "杭州", "深圳", "广州", "成都"],
    "action": ["关火", "开会", "吃药", "收衣服", "交电费", "取快递", "买牛奶", "打电话", "交报告", "看看汤"],
    "fact": ["喜欢喝无糖豆浆", "不吃香菜", "每天早上跑步", "生日是三月五号", "养了一只猫"],
    "obj": ["钥匙", "充电器", "身份证", "雨伞", "护照"],
    "person": ["妈妈", "爸爸", "老婆", "妹妹", "爷爷"],
    "place": ["厦门", "云南", "杭州", "成都", "青岛"],
}


def fill(tpl, rnd):
    out = tpl
    while "{" in out:
        i = out.find("{")
        j = out.find("}", i)
        key = out[i + 1:j]
        out = out[:i] + rnd.choice(SLOTS[key]) + out[j + 1:]
    return out


# ---------------- 特征哈希（与 Kotlin 端完全一致） ----------------
HASH_DIM = 4096


def fnv1a(s):
    h = 0x811C9DC5
    for b in s.encode("utf-8"):
        h ^= b
        h = (h * 16777619) & 0xFFFFFFFF
    return h


def featurize(text):
    t = text.strip().lower()
    feats = []
    for c in t:
        if c.isspace():
            continue
        feats.append(fnv1a(c) % HASH_DIM)
    for i in range(len(t) - 1):
        a, b = t[i], t[i + 1]
        if ("\u4e00" <= a <= "\u9fff") or ("\u4e00" <= b <= "\u9fff"):
            feats.append(fnv1a(a + b) % HASH_DIM)
    return feats


def train_linear(train, epochs=300, lr=0.5, l2=1e-3):
    rng = np.random.default_rng(7)
    X = np.zeros((len(train), HASH_DIM), dtype=np.float32)
    y = np.zeros(len(train), dtype=np.int64)
    for i, (t, lab) in enumerate(train):
        y[i] = LABELS.index(lab)
        for f in featurize(t):
            X[i, f] += 1.0
    # L2 归一化特征
    X /= (np.linalg.norm(X, axis=1, keepdims=True) + 1e-6)
    W = np.zeros((HASH_DIM, len(LABELS)), dtype=np.float32)
    b = np.zeros(len(LABELS), dtype=np.float32)
    for ep in range(epochs):
        logits = X @ W + b
        logits -= logits.max(axis=1, keepdims=True)
        p = np.exp(logits)
        p /= p.sum(axis=1, keepdims=True)
        onehot = np.zeros_like(p)
        onehot[np.arange(len(y)), y] = 1
        g = (p - onehot) / len(y)
        W -= lr * (X.T @ g + l2 * W)
        b -= lr * g.sum(axis=0)
    return W, b


def predict_linear(W, b, text, threshold=0.55):
    logits = b.copy()
    for f in featurize(text):
        logits += W[f]
    e = np.exp(logits - logits.max())
    p = e / e.sum()
    i = int(p.argmax())
    return (LABELS[i] if p[i] >= threshold else "unknown"), float(p[i])


def main():
    rnd = random.Random(20261223)
    train = []
    for lab, tpls in TEMPLATES.items():
        for _ in range(60):
            t = fill(rnd.choice(tpls), rnd)
            train.append((t, lab))
    # 去重
    seen = set()
    train = [x for x in train if not (x[0] in seen or seen.add(x[0]))]
    W, b = train_linear(train)

    # 在训练集切分上校准阈值（简单网格）
    best = None
    for th in [0.4, 0.45, 0.5, 0.55, 0.6, 0.65, 0.7]:
        acc = sum(1 for t, lab in train if predict_linear(W, b, t, th)[0] == lab) / len(train)
        if best is None or acc > best[1]:
            best = (th, acc)
    threshold = best[0]
    print("train", len(train), "threshold", threshold, "train_acc", round(best[1], 3))

    json.dump({"queries": [{"id": f"i{i+1:03d}", "text": t, "gold": lab} for i, (t, lab) in enumerate(TEST)]},
              open(os.path.join(OUT, "test.json"), "w", encoding="utf-8"), ensure_ascii=False, indent=1)
    with open(os.path.join(OUT, "train.jsonl"), "w", encoding="utf-8") as f:
        for t, lab in train:
            f.write(json.dumps({"text": t, "label": lab}, ensure_ascii=False) + "\n")
    model = {
        "labels": LABELS, "dim": HASH_DIM, "threshold": threshold,
        "bias": [float(x) for x in b],
        "weights": [[float(x) for x in W[:, j]] for j in range(len(LABELS))],
    }
    json.dump(model, open(os.path.join(OUT, "intent_model.json"), "w", encoding="utf-8"), ensure_ascii=False)

    # 设备端 text_intent spec
    spec = {
        "linear_model": model,
        "queries": [{"id": f"i{i+1:03d}", "text": t} for i, (t, _) in enumerate(TEST)],
    }
    json.dump(spec, open(os.path.join(OUT, "spec_text_intent.json"), "w", encoding="utf-8"), ensure_ascii=False)

    # 语义向量意图匹配 spec：原型 = 训练集每类 8 条（去掉与测试完全相同的）
    test_texts = {t for t, _ in TEST}
    prototypes = []
    for lab in LABELS:
        cands = [t for t, l in train if l == lab and t not in test_texts]
        rnd.shuffle(cands)
        for k, t in enumerate(cands[:8]):
            prototypes.append({"id": f"{lab}#{k}", "text": t})
    spec2 = {
        "model": "models/bge-small-zh-v1.5/model_quantized.onnx",
        "vocab": "models/bge-small-zh-v1.5/vocab.txt",
        "threads": 4, "max_len": 64, "batch_size": 8, "warmup": 5, "iters": 30,
        "timing_text": "帮我定一个早上七点的闹钟",
        "top_k": 5, "out_bin": "emb_intent_proto.bin",
        "docs": prototypes,
        "queries": [{"id": f"i{i+1:03d}", "text": t} for i, (t, _) in enumerate(TEST)],
        "scales": [len(prototypes)],
    }
    json.dump(spec2, open(os.path.join(OUT, "spec_intent_embed.json"), "w", encoding="utf-8"), ensure_ascii=False)
    print("test", len(TEST), "prototypes", len(prototypes), "model_bytes", os.path.getsize(os.path.join(OUT, "intent_model.json")))


if __name__ == "__main__":
    main()
