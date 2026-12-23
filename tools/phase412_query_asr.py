import json
import re
import urllib.request

d = json.loads(urllib.request.urlopen("https://api.github.com/repos/k2-fsa/sherpa-onnx/releases/tags/asr-models", timeout=30).read())
for a in d["assets"]:
    n = a["name"]
    if re.search(r"streaming.*(zh|bilingual).*\.tar\.bz2$", n):
        print(f"{n:80s} {a['size']/1e6:7.1f} MB")
