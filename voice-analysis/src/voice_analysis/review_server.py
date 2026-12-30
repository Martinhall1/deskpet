from __future__ import annotations

import argparse
import re
from functools import partial
from http.server import SimpleHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

RANGE = re.compile(r"bytes=(\d*)-(\d*)$")


class RangeAudioHandler(SimpleHTTPRequestHandler):
    """仅监听本机的静态服务器，补充浏览器音频seek所需的单区间字节请求。"""

    def end_headers(self):
        self.send_header("Accept-Ranges", "bytes")
        self.send_header("Cache-Control", "no-store")
        super().end_headers()

    def send_head(self):
        path = Path(self.translate_path(self.path))
        header = self.headers.get("Range")
        if not header or not path.is_file():
            return super().send_head()
        match = RANGE.fullmatch(header.strip())
        if not match:
            self.send_error(400, "only one byte range is supported")
            return None
        size = path.stat().st_size
        start_text, end_text = match.groups()
        if not start_text and not end_text:
            self.send_error(416, "empty range")
            return None
        if start_text:
            start = int(start_text)
            end = int(end_text) if end_text else size - 1
        else:
            suffix = int(end_text)
            start = max(0, size - suffix)
            end = size - 1
        if start >= size or end < start:
            self.send_response(416)
            self.send_header("Content-Range", f"bytes */{size}")
            self.end_headers()
            return None
        end = min(end, size - 1)
        handle = path.open("rb")
        handle.seek(start)
        self.send_response(206)
        self.send_header("Content-Type", self.guess_type(str(path)))
        self.send_header("Content-Range", f"bytes {start}-{end}/{size}")
        self.send_header("Content-Length", str(end - start + 1))
        self.end_headers()
        remaining = end - start + 1
        try:
            while remaining > 0 and self.command != "HEAD":
                chunk = handle.read(min(64 * 1024, remaining))
                if not chunk:
                    break
                self.wfile.write(chunk)
                remaining -= len(chunk)
        except (BrokenPipeError, ConnectionResetError):
            pass
        handle.close()
        return None


def serve_review(root: Path, port: int = 8766) -> None:
    root = root.resolve()
    if root.name == "06_试听页面":
        root = root.parent
    if not (root / "06_试听页面" / "index.html").is_file():
        raise ValueError("目录中缺少06_试听页面/index.html")
    handler = partial(RangeAudioHandler, directory=str(root))
    server = ThreadingHTTPServer(("127.0.0.1", port), handler)
    print(f"试听页: http://127.0.0.1:{server.server_address[1]}/06_试听页面/", flush=True)
    try:
        server.serve_forever()
    finally:
        server.server_close()


def main() -> None:
    parser = argparse.ArgumentParser(description="朵朵离线审查页服务器（支持音频Range seek）")
    parser.add_argument("root", nargs="?", type=Path, default=Path(__file__).resolve().parent)
    parser.add_argument("--port", type=int, default=8766)
    args = parser.parse_args()
    serve_review(args.root, args.port)


if __name__ == "__main__":
    main()
