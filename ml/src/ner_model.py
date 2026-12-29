"""本地七标签模型的保存、恢复与独立推理。"""
import torch
from transformers import AutoModelForTokenClassification, AutoTokenizer

from fixtures import LABELS
from ner_data import decode, tokenize

LABEL_OPTIONS = dict(num_labels=len(LABELS), id2label=dict(enumerate(LABELS)),
                     label2id={label: i for i, label in enumerate(LABELS)})


def save_best(model, fast, path):
    model.save_pretrained(path, safe_serialization=True)
    fast.save_pretrained(path)


def load_best(path, device):
    local = dict(local_files_only=True, trust_remote_code=False)
    model, info = AutoModelForTokenClassification.from_pretrained(
        path, use_safetensors=True, output_loading_info=True, **local)
    if any(info[k] for k in ("missing_keys", "unexpected_keys", "mismatched_keys", "error_msgs")):
        raise ValueError("保存的模型权重不完整")
    fast = AutoTokenizer.from_pretrained(path, use_fast=True, **local)
    if (not fast.is_fast or model.config.id2label != LABEL_OPTIONS["id2label"]
            or model.config.label2id != LABEL_OPTIONS["label2id"]):
        raise ValueError("分词器或标签映射异常")
    return model.to(device).eval(), fast


def entities(text, spans):
    return [dict(type=kind, surface=text[start:end], start=start, end=end)
            for kind, start, end in spans]


@torch.inference_mode()
def predict(model, fast, text):
    item = tokenize(fast, text)
    if len(item["input_ids"]) > model.config.max_position_embeddings:
        raise ValueError("文本超过模型位置上限，未截断")
    inputs = {k: torch.tensor([item[k]], device=model.device) for k in ("input_ids", "attention_mask")}
    logits = model(**inputs).logits
    if not torch.isfinite(logits).all():
        raise RuntimeError("模型输出非有限值")
    spans, invalid = decode(logits[0].argmax(-1).tolist(), item["offset_mapping"])
    return dict(text=text, entities=entities(text, spans), invalid_bio=invalid)
