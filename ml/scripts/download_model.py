"""只下载固定版本的中文 BERT 数据文件，支持离线完整性复查。"""
import argparse
import hashlib
import shutil
from pathlib import Path
from urllib.request import HTTPRedirectHandler, build_opener

SOURCE = "google-bert/bert-base-chinese"
REVISION = "8f23c25b06e129b6c986331a13d8d025a92cf0ea"
MODEL = Path(__file__).resolve().parents[1] / "models" / "bert-base-chinese"
# 官方仓库的 Git blob ID 与 LFS 权重 SHA-256。
FILES = {
    "config.json": "a521dc2845bdddbe822864290c6b928396fc5ee8",
    "tokenizer.json": "dd9401af0a4713df0e75066ae78d5bf6fa6c7116",
    "tokenizer_config.json": "2ba5de7675473164e07f3b3531748c9a6f113a2c",
    "vocab.txt": "ca4f9781030019ab9b253c6dcb8c7878b6dc87a5",
    "model.safetensors": "3404a1ffd8da507042e8161013ba2a4fc49858b4e3f8fbf5ce5724f94883aec3",
}


class SecureRedirect(HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        if not newurl.startswith("https://"):
            raise ValueError("拒绝非 HTTPS 跳转")
        return super().redirect_request(req, fp, code, msg, headers, newurl)


def verify(path, expected):
    with path.open("rb") as f:
        if len(expected) == 64:
            digest = hashlib.file_digest(f, "sha256")
        else:
            digest = hashlib.sha1(f"blob {path.stat().st_size}\0".encode())
            digest.update(f.read())
    if digest.hexdigest() != expected:
        raise ValueError(f"校验失败，请检查文件 {path.name}")


def prepare(offline):
    for name, expected in FILES.items():
        path = MODEL / name
        if offline or path.exists():
            verify(path, expected)
            continue
        MODEL.mkdir(parents=True, exist_ok=True)
        temp = path.with_suffix(path.suffix + ".tmp")
        url = f"https://huggingface.co/{SOURCE}/resolve/{REVISION}/{name}"
        print(f"Downloading {name}", flush=True)
        with build_opener(SecureRedirect).open(url, timeout=120) as response, temp.open("wb") as f:
            shutil.copyfileobj(response, f, length=1024 * 1024)
        verify(temp, expected)
        temp.rename(path)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--offline", action="store_true")
    prepare(parser.parse_args().offline)
    print(SOURCE, REVISION, "OK")
