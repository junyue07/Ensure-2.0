"""10B 复核及评估。开发集始终使用原始的 10A 金标提及。"""
import hashlib
import json
from collections import Counter

import torch

from context_data import load, by_source, token_length
from context_metrics import evaluate, ratio, ceiling
from context_rules import PUBLIC, UNKNOWN, PLAN
from runtime import ROOT

INPUT = ROOT / "runs/context-analysis-10a"
OUT = ROOT / "runs/context-10b"


def read(path):
    return json.loads(path.read_bytes())


def write(path, data):
    path.write_text(json.dumps(data, ensure_ascii=False, allow_nan=False, indent=2) + "\n", encoding="utf-8")


def lines(path, data):
    with path.open("w", encoding="utf-8", newline="\n") as f:
        for r in data:
            f.write(json.dumps(r, ensure_ascii=False, allow_nan=False) + "\n")


def isolate(train, dev):
    for field in ("source_sample_id", "mention_id", "text", "target_surface"):
        common = {m[field] for m in train} & {m[field] for m in dev}
        if common:
            raise ValueError(f"跨集重叠 {field}，共 {len(common)} 项")


def verified(fast):
    reference, hashes = load()
    sides, info = {}, {}
    for split in ("train", "dev"):
        path = INPUT / f"context-{split}.jsonl"
        raw = path.read_bytes()
        hashes[path.name] = hashlib.sha256(raw).hexdigest()
        items = [json.loads(line) for line in raw.splitlines()]
        for i, (m, orig) in enumerate(zip(items, reference[split], strict=True)):
            if m != dict(orig, token_length=token_length(fast, orig)):
                raise ValueError(f"{split} 第 {i+1} 行与 09B 原始标注或 10A 编码不符")
        groups = by_source(items)
        info[split] = dict(mentions=len(items), texts=len({m["text"] for m in items}),
                           single=sum(len(g) == 1 for g in groups), dual=sum(len(g) == 2 for g in groups),
                           confirmed=sum(m["review_status"] == "ok" for m in items),
                           pending=sum(m["review_status"] == "pending" for m in items))
        expected = (312, 234, 156, 78, 40, 272) if split == "train" else (72, 54, 36, 18, 72, 0)
        if tuple(info[split].values()) != expected:
            raise ValueError(f"10A 计数不符 {info}")
        sides[split] = items
    isolate(**sides)
    if ceiling(sides["dev"])["rate"] != .75 or sum(m["label"] == 0 for m in sides["dev"]) != 19:
        raise ValueError("开发集上限或风险分母异常")
    return sides, dict(counts=info, hashes=hashes)


def association(items, preds):
    indexed = {r["mention_id"]: p for r, p in zip(items, preds, strict=True)}
    pairs = [g for g in by_source(items) if len(g) == 2]
    outcomes = Counter()
    for pair in pairs:
        a, b = [indexed[r["mention_id"]] for r in pair]
        x, y = [r["disclosure"] for r in pair]
        outcomes[("neither", "second_only", "first_only", "both")[2*(a == x) + (b == y)]] += 1
        outcomes["same" if a == b else "different"] += 1
        outcomes["swap"] += x != y and (a, b) == (y, x)
        outcomes["first"] += a == x
        outcomes["second"] += b == y
    return {k: ratio(outcomes[k], len(pairs)) for k in (
        "both", "first_only", "second_only", "neither", "same", "different", "swap", "first", "second")}


def threshold(items, results, cutoff):
    actual = correct = wrong = fallback = 0
    for m, r in zip(items, results, strict=True):
        gold = m["disclosure"] == PUBLIC
        pred = r["prediction"]
        if pred == PUBLIC and cutoff is not None and r["scores"][PUBLIC] < cutoff:
            pred = UNKNOWN
            fallback += 1
        actual += gold
        correct += gold and pred == PUBLIC
        wrong += not gold and pred == PUBLIC
    return dict(false_public=ratio(wrong, len(items)-actual), recall=ratio(correct, actual),
                fallback=ratio(fallback, len(items)))


def check_full(items, results):
    seen = {}
    for m, r in zip(items, results, strict=True):
        value = (r["prediction"], r["logits"], r["scores"])
        if seen.setdefault(m["text"], value) != value:
            raise ValueError("同文输出不一致")
    if sum(m["disclosure"] == r["prediction"] for m, r in zip(items, results)) > ceiling(items)["n"]:
        raise ValueError("整句分类突破理论上限")


def measure(items, results):
    if results[0]["method"] == "E":
        check_full(items, results)
    preds = [r["prediction"] for r in results]
    scores, matrix, risks = evaluate(items, preds)
    subgroups = {}
    for key, include in (
        ("batch-01", lambda m: m["batch"] == "batch-01"),
        ("batch-02", lambda m: m["batch"] == "batch-02"),
        ("planned_no_first", lambda m: m["disclosure"] == PLAN and "首次" not in m["text"]
         and "第一次" not in m["text"]),
        ("plan_in_name", lambda m: "计划" in m["target_surface"]),
    ):
        hits = [m["disclosure"] == p for m, p in zip(items, preds) if include(m)]
        subgroups[key] = ratio(sum(hits), len(hits))
    # 用相同的逐提及硬标签计算 dev loss，E 的重复记录共享 logits。
    loss = torch.nn.functional.cross_entropy(torch.tensor([r["logits"] for r in results]),
                                             torch.tensor([m["label"] for m in items])).item()
    return dict(**scores, dev_loss=loss, matrix=matrix, risk=risks,
                subgroups=subgroups, association=association(items, preds))
