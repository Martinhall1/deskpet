import http.client
import json
import threading
import wave
from pathlib import Path
from urllib.parse import urlencode

from voice_analysis.common import read_jsonl, write_csv
from voice_analysis.web import create_server


def test_audio_and_annotation_http_roundtrip(tmp_path: Path):
    wav = tmp_path / "synthetic.wav"
    with wave.open(str(wav), "wb") as handle:
        handle.setnchannels(1)
        handle.setsampwidth(2)
        handle.setframerate(16000)
        handle.writeframes(b"\0\0" * 160)
    write_csv(tmp_path / "asset_inventory.csv", [{"asset_id": "synthetic", "path": str(wav)}])
    write_csv(tmp_path / "asr_comparison.csv", [{"asset_id": "synthetic", "path": str(wav), "source_id": "synthetic",
                                                "role": "raw", "sensevoice_text": "", "paraformer_text": "",
                                                "cloud_transcript": "", "assistant_response": ""}])
    server = create_server(tmp_path, port=0)
    thread = threading.Thread(target=server.serve_forever, daemon=True)
    thread.start()
    try:
        port = server.server_address[1]
        conn = http.client.HTTPConnection("127.0.0.1", port, timeout=5)
        conn.request("GET", "/audio?id=synthetic")
        response = conn.getresponse()
        audio = response.read()
        assert response.status == 200
        assert audio[:4] == b"RIFF"
        body = urlencode({"asset_id": "synthetic", "reference_text": "合成测试参考"})
        conn.request("POST", "/annotate", body=body, headers={"Content-Type": "application/x-www-form-urlencoded"})
        response = conn.getresponse()
        assert response.status == 200
        response.read()
        annotations = read_jsonl(tmp_path / "annotations.jsonl")
        assert annotations[-1]["reference_text"] == "合成测试参考"
        conn.request("POST", "/annotate", body=urlencode({"asset_id": "unknown", "reference_text": "x"}))
        response = conn.getresponse()
        assert response.status == 400
        response.read()
        conn.close()
    finally:
        server.shutdown()
        server.server_close()
        thread.join(timeout=5)
