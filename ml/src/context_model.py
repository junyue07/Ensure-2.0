"""独立的上下文分类输入和离线推理，不读取标签文件或训练数据。"""
from itertools import batched

import torch
from transformers import AutoModelForSequenceClassification, AutoTokenizer

from context_data import OPEN, CLOSE, mark
from context_rules import LABELS

LABEL_MAP = {v: i for i, v in enumerate(LABELS)}
OPTIONS = dict(num_labels=len(LABELS), id2label=dict(enumerate(LABELS)), label2id=LABEL_MAP)


def render(method, text, start, end):
    if method not in ("E", "F", "G"):
        raise ValueError("未知输入方法")
    marked = mark(text, start, end)
    if method == "E":
        return text
    if method == "F":
        return marked
    return text[:start] + OPEN + "[MASK]" + CLOSE + text[end:]


def encode(fast, method, row, limit):
    text = render(method, row["text"], row["target_start"], row["target_end"])
    ids = fast.encode(text, truncation=False)
    if len(ids) > limit:
        raise ValueError(f"输入长度 {len(ids)} 超过 {limit}，未截断")
    if method != "E":
        a, b = fast.convert_tokens_to_ids([OPEN, CLOSE])
        if ids.count(a) != 1 or ids.count(b) != 1 or ids.index(b) <= ids.index(a)+1:
            raise ValueError("目标标记缺失、重复或目标为空")
        if method == "G" and ids[ids.index(a)+1:ids.index(b)] != [fast.mask_token_id]:
            raise ValueError("名称隐藏未形成单一 MASK")
    return tuple(ids)


def configure_model(model, fast, method, limit):
    if method in ("F", "G"):
        model.resize_token_embeddings(len(fast))
        emb = model.get_input_embeddings().weight
        if not emb.requires_grad or len(emb) != len(fast):
            raise RuntimeError("标记嵌入不可训练")
    model.config.context_method = method
    model.config.context_limit = limit
    return model


def padded(ids, pad):
    width = max(map(len, ids))
    return dict(input_ids=torch.tensor([list(x) + [pad]*(width-len(x)) for x in ids]),
                attention_mask=torch.tensor([[1]*len(x) + [0]*(width-len(x)) for x in ids]))


@torch.inference_mode()
def infer(model, fast, rows, size=8):
    """E 以完整正文去重，目标位置只参与返回结果的追踪。F/G 逐次推理。"""
    model.eval()
    method = model.config.context_method
    keys = [row["text"] if method == "E" else i for i, row in enumerate(rows)]
    unique = dict(zip(keys, rows, strict=True))
    outputs = {}
    for chunk in batched(unique, size):
        ids = [encode(fast, method, unique[key], model.config.context_limit) for key in chunk]
        batch = padded(ids, fast.pad_token_id)
        logits = model(**{k: v.to(model.device) for k, v in batch.items()}).logits.float()
        if not torch.isfinite(logits).all():
            raise RuntimeError("模型输出非有限数")
        for key, raw, scores in zip(chunk, logits.tolist(), logits.softmax(-1).tolist(), strict=True):
            outputs[key] = dict(prediction=LABELS[max(range(4), key=raw.__getitem__)],
                                scores=dict(zip(LABELS, scores, strict=True)), logits=raw)
    return [dict(method=method, target_start=r["target_start"], target_end=r["target_end"],
                 target_surface=r["text"][r["target_start"]:r["target_end"]], **outputs[key])
            for key, r in zip(keys, rows, strict=True)]


def load_saved(path, device):
    opts = dict(local_files_only=True, trust_remote_code=False)
    model, info = AutoModelForSequenceClassification.from_pretrained(
        path, output_loading_info=True, use_safetensors=True, **opts)
    fast = AutoTokenizer.from_pretrained(path, use_fast=True, **opts)
    if (not fast.is_fast or model.config.label2id != LABEL_MAP
            or len(fast) != model.get_input_embeddings().weight.size(0)
            or any(info[k] for k in ("missing_keys", "unexpected_keys", "mismatched_keys", "error_msgs"))):
        raise ValueError("模型或词表不一致")
    return model.to(device).eval(), fast


def classify_targets(model, fast, text, intervals):
    rows = []
    for start, end in intervals:
        mark(text, start, end)
        rows.append(dict(text=text, target_start=start, target_end=end))
    return infer(model, fast, rows)
