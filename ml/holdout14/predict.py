"""正式预测只运行一次。无金标读取入口，人工边界只用于独立对照。"""
from itertools import batched

import torch

from joint_model import check, forward
from context_model import padded
from ner_data import tokenize, decode
from ner_decode import viterbi
from ner_model import entities
from ner_diagnostics import quoted
from diagnose import scan
from holdout_lock import require


def locate(engine, texts):
    """沿用 10C 分词、补齐、解码，两个路径只做一次 NER 前向。"""
    model, fast = engine.ner
    for text in texts:
        check(text)
    tokens = [tokenize(fast, text) for text in texts]
    ids = [item["input_ids"] for item in tokens]
    require(max(map(len, ids)) <= 128, "NER 超长，禁止截断")
    logits = forward(model, padded(ids, fast.pad_token_id)).cpu()
    paths = {"raw": [], "bio": []}
    for text, item, matrix in zip(texts, tokens, logits, strict=True):
        offsets = item["offset_mapping"]
        scores = matrix[:len(offsets)]
        for name, labels in (("raw", scores.argmax(-1).tolist()), ("bio", viterbi(scores.tolist(), offsets))):
            spans, invalid = decode(labels, offsets)
            paths[name].append(dict(entities=entities(text, spans), invalid_bio=invalid))
    return paths


@torch.inference_mode()
def predict(engine, inputs):
    for chunk in batched(inputs, 8):
        texts = [r["text"] for r in chunk]
        paths = locate(engine, texts)
        results = {name: engine.classify(texts, docs, "G") for name, docs in paths.items()}
        for i, row in enumerate(chunk):
            text = texts[i]
            rules = {k: entities(text, sorted(f(text))) for k, f in (("suffix", scan), ("quote", quoted))}
            yield dict(id=row["id"], **rules, **{k: docs[i]["entities"] for k, docs in results.items()},
                       invalid_bio={k: docs[i]["invalid_bio"] for k, docs in paths.items()})


@torch.inference_mode()
def oracle(engine, inputs, targets):
    require([r["id"] for r in inputs] == [r["id"] for r in targets], "对照区间 ID 不一致")
    for chunk in batched(zip(inputs, targets, strict=True), 8):
        texts = [r["text"] for r, _ in chunk]
        docs = [dict(entities=entities(r["text"], [("PROJECT", a, b) for a, b in t["intervals"]]))
                for r, t in chunk]
        for (row, _), result in zip(chunk, engine.classify(texts, docs, "G"), strict=True):
            yield dict(id=row["id"], oracle=result["entities"])
