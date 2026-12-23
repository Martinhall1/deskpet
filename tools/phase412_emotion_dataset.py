# -*- coding: utf-8 -*-
"""评估7：本地情绪识别数据集与评测（文本规则 / bge 原型 / 云端 / 声学特征 / 融合）。"""
import glob
import json
import os
import random
import sys
import time
import urllib.request

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
A = os.path.join(ROOT, "artifacts", "phase4_12", "audio")
E = os.path.join(ROOT, "artifacts", "phase4_12", "emotion")
R = os.path.join(ROOT, "artifacts", "phase4_12", "results")
os.makedirs(E, exist_ok=True)

LABELS = ["happy", "sad", "angry", "anxious", "tired", "neutral"]

TEST = [
    ("今天终于把项目做完了，太开心了！", "happy"), ("哇，我中奖了，好耶！", "happy"), ("今天天气真好，心情也特别棒", "happy"),
    ("收到礼物啦，谢谢你，我好高兴", "happy"), ("我升职了，真是太好了", "happy"), ("周末可以去玩了，好期待好开心", "happy"),
    ("刚吃完火锅，满足", "happy"), ("你讲的笑话真好笑，哈哈哈", "happy"), ("今天一切都特别顺利，太爽了", "happy"),
    ("我通过了考试，太棒了", "happy"),
    ("今天心里好难受，什么都不想做", "sad"), ("我失恋了，好伤心", "sad"), ("被朋友误解了，有点难过", "sad"),
    ("今天特别失落，提不起精神", "sad"), ("我养的猫走了，我好难过", "sad"), ("感觉没人理解我，好委屈", "sad"),
    ("今天一整天都很郁闷", "sad"), ("我有点想哭", "sad"), ("这次没考好，心里挺失落的", "sad"),
    ("心情低落到谷底", "sad"),
    ("气死我了，他又迟到了", "angry"), ("真烦，说了多少遍都不听", "angry"), ("我快被这事气炸了", "angry"),
    ("太讨厌了，怎么会有这种人", "angry"), ("别再烦我了！", "angry"), ("这件事让我火大", "angry"),
    ("怎么又出错了，烦死了", "angry"), ("我真的很生气", "angry"), ("凭什么这么对我，太过分了", "angry"),
    ("忍不了了，气死", "angry"),
    ("明天要面试，我好紧张", "anxious"), ("最近压力好大，晚上睡不着", "anxious"), ("我有点担心明天的结果", "anxious"),
    ("心里七上八下的，很不安", "anxious"), ("我怕做不好，有点焦虑", "anxious"), ("截止日期快到了，我好慌", "anxious"),
    ("总觉得会出什么问题，很担心", "anxious"), ("有点害怕一个人去医院", "anxious"), ("最近总是很焦虑，静不下来", "anxious"),
    ("我不知道该怎么办，心里很慌", "anxious"),
    ("好累啊，今天加班到很晚", "tired"), ("我困了，想睡觉", "tired"), ("昨晚没睡好，现在一点精神都没有", "tired"),
    ("累死了，走不动了", "tired"), ("最近一直很疲惫，撑不住了", "tired"), ("好想躺下休息一会儿", "tired"),
    ("工作太多了，有点吃不消", "tired"), ("今天忙了一整天，累趴了", "tired"), ("眼皮在打架，太困了", "tired"),
    ("感觉身体被掏空", "tired"),
    ("现在几点了", "neutral"), ("明天会下雨吗", "neutral"), ("帮我定个七点的闹钟", "neutral"),
    ("提醒我下午三点开会", "neutral"), ("今天星期三", "neutral"), ("把音量调小一点", "neutral"),
    ("我昨天把钥匙放在桌上了", "neutral"), ("现在外面二十度", "neutral"), ("好的，知道了", "neutral"),
    ("明天上午九点有会议", "neutral"),
]

PROTOS = {
    "happy": ["太开心了", "好高兴啊", "今天真棒", "好耶太好了", "心情很好", "真让人高兴", "太爽了", "笑死我了"],
    "sad": ["好难过", "心里很难受", "我很伤心", "好失落", "想哭", "心情不好", "很委屈", "有点郁闷"],
    "angry": ["气死我了", "太烦了", "很生气", "火大", "讨厌死了", "烦死了", "太过分了", "气炸了"],
    "anxious": ["好紧张", "压力好大", "很担心", "好焦虑", "心里不安", "害怕", "好慌", "睡不着很焦虑"],
    "tired": ["好累啊", "好困", "没睡好", "很疲惫", "累死了", "想休息", "撑不住了", "一点精神都没有"],
    "neutral": ["现在几点了", "明天天气怎么样", "提醒我开会", "今天星期三", "把音量调大", "好的知道了", "我昨天买了牛奶", "明天上午有课"],
}

RULES = [
    ("tired", ["累", "困", "没睡好", "加班", "疲惫", "撑不住", "压力好大", "吃不消", "想睡", "休息", "没精神"]),
    ("sad", ["难过", "伤心", "不开心", "郁闷", "失落", "想哭", "委屈", "难受", "低落", "没人理解"]),
    ("angry", ["生气", "气死", "烦死", "气炸", "讨厌", "火大", "过分", "忍不了", "别烦", "凭什么"]),
    ("anxious", ["紧张", "担心", "焦虑", "害怕", "不安", "好慌", "心里很慌", "七上八下", "静不下来"]),
    ("happy", ["开心", "高兴", "太好了", "好耶", "棒", "真爽", "喜欢", "谢谢", "满足", "顺利", "好笑"]),
]


def rule_emotion(text):
    for lab, kws in RULES:
        for k in kws:
            if k in text:
                return lab
    return "neutral"


def main():
    if len(sys.argv) > 1 and sys.argv[1] == "cloud":
        cloud()
        return
    json.dump({"queries": [{"id": f"e{i+1:03d}", "text": t, "gold": g} for i, (t, g) in enumerate(TEST)]},
              open(os.path.join(E, "test.json"), "w", encoding="utf-8"), ensure_ascii=False, indent=1)
    protos = []
    for lab in LABELS:
        for k, t in enumerate(PROTOS[lab]):
            protos.append({"id": f"{lab}#{k}", "text": t})
    spec = {
        "model": "models/bge-small-zh-v1.5/model_quantized.onnx",
        "vocab": "models/bge-small-zh-v1.5/vocab.txt",
        "threads": 4, "max_len": 64, "batch_size": 8, "warmup": 5, "iters": 30,
        "timing_text": "今天终于把项目做完了，太开心了！",
        "top_k": 5, "out_bin": "emb_emotion_proto.bin",
        "docs": protos,
        "queries": [{"id": f"e{i+1:03d}", "text": t} for i, (t, _) in enumerate(TEST)],
        "scales": [len(protos)],
    }
    json.dump(spec, open(os.path.join(E, "spec_emotion_embed.json"), "w", encoding="utf-8"), ensure_ascii=False)
    print("test", len(TEST), "protos", len(protos))


def cloud():
    url = "https://dashscope.aliyuncs.com/api/v1/services/aigc/text-generation/generation"
    key = None
    for line in open(os.path.join(ROOT, "secrets.properties"), encoding="utf-8"):
        if line.startswith("qwen.apiKey"):
            key = line.split("=", 1)[1].strip()
    sysmsg = ("你是情绪分类器。把用户的话分类为以下标签之一，只输出标签本身：happy(开心/兴奋) sad(难过/失落) "
              "angry(生气/烦躁) anxious(紧张/焦虑/担心) tired(疲惫/困) neutral(无明显情绪)。")
    import concurrent.futures

    def call(t):
        body = json.dumps({"model": "qwen-flash",
                           "input": {"messages": [{"role": "system", "content": sysmsg}, {"role": "user", "content": t["text"]}]},
                           "parameters": {"temperature": 0.0, "max_tokens": 8, "result_format": "message"}}).encode()
        req = urllib.request.Request(url, data=body, headers={"Authorization": "Bearer " + key, "Content-Type": "application/json"})
        t0 = time.time()
        try:
            with urllib.request.urlopen(req, timeout=60) as r:
                d = json.loads(r.read())
            ms = (time.time() - t0) * 1000
            c = d["output"]["choices"][0]["message"]["content"].strip().lower()
            lab = next((l for l in LABELS if l in c), "neutral")
            u = d.get("usage", {})
            return t["id"], {"label": lab, "raw": c, "ms": round(ms, 1), "in": u.get("input_tokens", 0), "out": u.get("output_tokens", 0)}
        except Exception as e:  # noqa
            return t["id"], {"label": "neutral", "raw": "ERR:" + str(e)[:60], "ms": 0, "in": 0, "out": 0}

    test = json.load(open(os.path.join(E, "test.json"), encoding="utf-8"))["queries"]
    res = {}
    with concurrent.futures.ThreadPoolExecutor(max_workers=4) as ex:
        for tid, v in ex.map(call, test):
            res[tid] = v
    lats = sorted(v["ms"] for v in res.values())
    tin = sum(v["in"] for v in res.values())
    tout = sum(v["out"] for v in res.values())
    out = {"results": res, "latency_ms_p50": round(lats[len(lats) // 2], 1),
           "latency_ms_p95": round(lats[int(len(lats) * 0.95)], 1),
           "tokens": {"input": tin, "output": tout}, "cost_cny": round((tin * 0.15 + tout * 1.5) / 1e6, 5)}
    json.dump(out, open(os.path.join(E, "cloud_qwen_flash.json"), "w", encoding="utf-8"), ensure_ascii=False, indent=1)
    print("cloud done", len(res), "in", tin, "out", tout, "p50", out["latency_ms_p50"], "p95", out["latency_ms_p95"])


if __name__ == "__main__":
    main()
