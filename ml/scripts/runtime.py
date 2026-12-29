"""本地验证共用的隔离环境、离线加载与结果记录。"""
import json
import os
import sys
from pathlib import Path

from download_model import MODEL, REVISION, SOURCE, prepare

ROOT = Path(__file__).resolve().parents[1]


def configure():
    if sys.prefix == sys.base_prefix or Path(sys.prefix).resolve() != ROOT / ".venv":
        raise SystemExit("请使用 ml/.venv/Scripts/python.exe")
    os.environ.update(HF_HOME=str(ROOT / "models" / ".cache"),
                      HF_HUB_OFFLINE="1", TRANSFORMERS_OFFLINE="1",
                      HF_HUB_DISABLE_TELEMETRY="1", TOKENIZERS_PARALLELISM="false")


def report(name, data):
    output = json.dumps(data, indent=2, ensure_ascii=False, allow_nan=False)
    (ROOT / "runs").mkdir(exist_ok=True)
    (ROOT / "runs" / f"{name}.json").write_text(output + "\n", encoding="utf-8")
    print(output)


def require_cuda():
    import torch
    if not torch.cuda.is_available():
        raise RuntimeError("CUDA 不可用，停止验证")
    return torch.device("cuda", torch.cuda.current_device())


def tokenizer():
    from transformers import AutoTokenizer
    prepare(offline=True)
    fast = AutoTokenizer.from_pretrained(MODEL, local_files_only=True, trust_remote_code=False,
                                         use_fast=True)
    if not fast.is_fast:
        raise RuntimeError("未加载 Fast Tokenizer")
    return fast


def load_model(auto_class, **options):
    model, info = auto_class.from_pretrained(
        MODEL, local_files_only=True, trust_remote_code=False, use_safetensors=True,
        output_loading_info=True, **options)
    # 预训练任务与 NER 的头不同，只允许新分类头缺失。
    unexpected_missing = set(info["missing_keys"]) - {"classifier.weight", "classifier.bias"}
    if unexpected_missing or info["mismatched_keys"] or info["error_msgs"]:
        raise RuntimeError(f"预训练主干加载异常 {info}")
    return model.to(require_cuda())


def model_info(model):
    return {"source": SOURCE, "revision": REVISION, "parameters": model.num_parameters(),
            "hidden_size": model.config.hidden_size, "layers": model.config.num_hidden_layers,
            "device": str(model.device)}
