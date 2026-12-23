"""Phase 4.12 调研：查询 smart-turn 推理代码路径与预处理细节。"""
import json
import urllib.request

UA = {"User-Agent": "Mozilla/5.0"}


def get(url, timeout=25):
    return urllib.request.urlopen(urllib.request.Request(url, headers=UA), timeout=timeout).read()


def main():
    tree = json.loads(get("https://api.github.com/repos/pipecat-ai/smart-turn/git/trees/main?recursive=1"))
    paths = [t["path"] for t in tree.get("tree", []) if t["type"] == "blob"]
    for p in paths:
        if p.endswith(".py") or p.endswith(".md"):
            print(p)


if __name__ == "__main__":
    main()
