from __future__ import annotations

import html
import json
import mimetypes
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import parse_qs, urlparse

from .common import append_jsonl, read_csv

PAGE = """<!doctype html><html lang=zh-CN><head><meta charset=utf-8><meta name=viewport content='width=device-width,initial-scale=1'>
<title>朵朵语音离线评测</title><style>body{font:14px system-ui;margin:20px;background:#111;color:#ddd}input,select,textarea,button{font:inherit;padding:8px;background:#222;color:#eee;border:1px solid #555;border-radius:6px}.bar{display:flex;gap:8px;flex-wrap:wrap;position:sticky;top:0;background:#111;padding:8px 0}.item{border-top:1px solid #444;padding:16px 0}.grid{display:grid;grid-template-columns:repeat(auto-fit,minmax(260px,1fr));gap:10px}.text{white-space:pre-wrap;background:#191919;padding:10px;border-radius:6px}.reason{color:#ffb74d}audio{width:100%;height:36px}textarea{width:100%;box-sizing:border-box}.muted{color:#999}.saved{color:#8f8}</style></head><body>
<h2>朵朵语音离线评测</h2><p class=muted>模型结果仅供筛查；人工参考文本保存于仓库外 annotations.jsonl。页面仅监听127.0.0.1。</p>
<div class=bar><input id=q placeholder='搜索文本、路径、session或turn' size=42><select id=reason><option value=''>全部原因</option></select><select id=limit><option>50</option><option>100</option><option>200</option></select><span id=count></span></div><div id=items></div>
<script>const DATA=__DATA__;const $=id=>document.getElementById(id);const reasons=[...new Set(DATA.flatMap(x=>(x.suspected_reasons||'').split('|').filter(Boolean)))];reasons.forEach(x=>$('reason').add(new Option(x,x)));
function esc(x){const d=document.createElement('div');d.textContent=x??'';return d.innerHTML}function audio(id){return id?`<audio controls preload=none src="/audio?id=${encodeURIComponent(id)}"></audio>`:'<span class=muted>无配对音频</span>'}
function render(){const q=$('q').value.toLowerCase(),r=$('reason').value,n=+$('limit').value;const rows=DATA.filter(x=>(!q||JSON.stringify(x).toLowerCase().includes(q))&&(!r||(x.suspected_reasons||'').includes(r))).slice(0,n);$('count').textContent=`显示 ${rows.length} / ${DATA.length}`;$('items').innerHTML=rows.map(x=>`<div class=item><b>${esc(x.source_id)} · ${esc(x.role)}</b> <span class=reason>${esc(x.suspected_reasons)}</span><div class=muted>${esc(x.path)}</div><div class=grid><div>原始/当前音频${audio(x.asset_id)}</div><div>配对音频${audio(x.counterpart_asset_id)}</div></div><div class=grid><div><b>SenseVoice</b><div class=text>${esc(x.sensevoice_text)}</div></div><div><b>Paraformer</b><div class=text>${esc(x.paraformer_text)}</div></div><div><b>Whisper</b><div class=text>${esc(x.whisper_text)}</div></div><div><b>云端转录</b><div class=text>${esc(x.cloud_transcript)}</div></div><div><b>朵朵回复</b><div class=text>${esc(x.assistant_response)}</div></div></div><textarea id=t-${x.asset_id} rows=2 placeholder='人工参考文本'>${esc(x.human_reference_text)}</textarea><button onclick="save('${x.asset_id}')">保存标注</button> <span id=s-${x.asset_id}></span></div>`).join('')}
async function save(id){const body=new URLSearchParams({asset_id:id,reference_text:$('t-'+id).value});const r=await fetch('/annotate',{method:'POST',body});$('s-'+id).textContent=r.ok?'已保存':'保存失败';$('s-'+id).className=r.ok?'saved':'reason'}$('q').oninput=render;$('reason').onchange=render;$('limit').onchange=render;render();</script></body></html>"""


def create_server(output: Path, host: str = "127.0.0.1", port: int = 8765) -> ThreadingHTTPServer:
    if host != "127.0.0.1":
        raise ValueError("真实语音评测页只允许监听127.0.0.1")
    comparison_path = output / "asr_comparison.csv"
    rows = read_csv(comparison_path)
    assets = {row["asset_id"]: Path(row["path"]).resolve() for row in read_csv(output / "asset_inventory.csv")}
    annotations_path = output / "annotations.jsonl"

    class Handler(BaseHTTPRequestHandler):
        def log_message(self, fmt, *args):
            print(f"web {fmt % args}", flush=True)

        def send_bytes(self, status: int, content: bytes, content_type: str):
            self.send_response(status)
            self.send_header("Content-Type", content_type)
            self.send_header("Content-Length", str(len(content)))
            self.send_header("Cache-Control", "no-store")
            self.end_headers()
            self.wfile.write(content)

        def do_GET(self):
            parsed = urlparse(self.path)
            if parsed.path == "/":
                safe_rows = [{k: v for k, v in row.items() if not k.endswith("_json")} for row in rows]
                page = PAGE.replace("__DATA__", json.dumps(safe_rows, ensure_ascii=False).replace("</", "<\\/"))
                self.send_bytes(200, page.encode("utf-8"), "text/html; charset=utf-8")
            elif parsed.path == "/audio":
                asset_id = parse_qs(parsed.query).get("id", [""])[0]
                path = assets.get(asset_id)
                if not path or not path.is_file():
                    self.send_error(404)
                    return
                content_type = mimetypes.guess_type(path.name)[0] or "application/octet-stream"
                self.send_bytes(200, path.read_bytes(), content_type)
            else:
                self.send_error(404)

        def do_POST(self):
            if urlparse(self.path).path != "/annotate":
                self.send_error(404)
                return
            try:
                length = min(int(self.headers.get("Content-Length", "0")), 64 * 1024)
                form = parse_qs(self.rfile.read(length).decode("utf-8"))
                asset_id = form.get("asset_id", [""])[0]
                if asset_id not in assets:
                    self.send_error(400, "unknown asset")
                    return
                reference = form.get("reference_text", [""])[0].strip()
                append_jsonl(annotations_path, {"asset_id": asset_id, "reference_text": reference,
                                               "source": "human_local_review"})
                self.send_bytes(200, b"ok", "text/plain")
            except Exception as exc:
                self.send_bytes(400, str(exc).encode("utf-8"), "text/plain; charset=utf-8")

    return ThreadingHTTPServer((host, port), Handler)


def serve(output: Path, host: str = "127.0.0.1", port: int = 8765) -> None:
    server = create_server(output, host, port)
    print(f"评测页: http://127.0.0.1:{server.server_address[1]} 数据: {output / 'asr_comparison.csv'}", flush=True)
    server.serve_forever()
