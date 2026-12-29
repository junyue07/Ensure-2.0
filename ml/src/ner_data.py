"""只向 BERT 提供原文的 token 与掩码。ID 和原文偏移单独保留供评分。"""
import json
import math
import subprocess
import sys
from collections import Counter
from dataclasses import dataclass

import torch

from fixtures import LABELS, IGNORE, align
from runtime import ROOT

TYPES = ("PERSON", "ORGANIZATION", "PROJECT")
DATASET = ROOT.parent / "dataset"
SPLIT = DATASET / "runs" / "split-09b"


@dataclass
class Example:
    uid: str
    text: str
    ids: list[int]
    offsets: list[tuple[int, int]]
    labels: list[int]
    gold: list[tuple[str, int, int]]


def validate(row):
    if (not isinstance(row, dict) or not isinstance(row.get("entities"), list)
            or any(not isinstance(row.get(k), str) or not row[k].strip() for k in ("id", "text", "group"))
            or row.get("review_status") not in ("ok", "pending")
            or row.get("annotation_source") != "synthetic_template"
            or row.get("batch") not in ("batch-01", "batch-02")):
        raise ValueError("样本结构或复核状态异常")
    last = 0
    for e in row["entities"]:
        if not isinstance(e, dict) or e.get("type") not in (*TYPES, "EMAIL", "STUDENT_ID"):
            raise ValueError("实体类别异常")
        a, b = e.get("start"), e.get("end")
        if (type(a) is not int or type(b) is not int or not last <= a < b <= len(row["text"])
                or row["text"][a:b] != e.get("surface")):
            raise ValueError("实体区间、顺序或原文不符")
        last = b


def check_membership(old, new):
    changed = sorted(i for i in old.keys() | new.keys() if old.get(i) != new.get(i))
    if changed:
        raise ValueError(f"新旧分配不一致 {changed}")


def check_review(ready, dev):
    if ready is not True or not dev or any(r["review_status"] != "ok" for r in dev):
        raise ValueError("开发集未全部确认")


def verified_split():
    # 复用原工具从两批候选和复核文件重算所有产物，不写入任何切分文件。
    runs = DATASET / "runs"
    subprocess.run([sys.executable, "-B", "-X", "utf8", DATASET / "split.py", "--check",
                    "--out", SPLIT, "--seed", "42", "--review1", runs / "review-batch-01-next.json",
                    "--review2", runs / "review-batch-02-next.json"], stdout=subprocess.DEVNULL, check=True)
    old = json.loads((runs / "split-08d/split-manifest.json").read_bytes())
    current = json.loads((SPLIT / "split-manifest.json").read_bytes())
    report = json.loads((SPLIT / "split-report.json").read_bytes())
    check_membership(old["assignments"], current["assignments"])
    if (old["seed"] != current["seed"] or old["algorithm"] != current["algorithm"]
            or report["quarantine"] or any(report["overlap"].values())
            or any(report["name_overlap"].values())):
        raise ValueError("切分版本、隔离或泄漏检查异常")
    sides = {}
    seen = set()
    for side in ("train", "dev"):
        rows = []
        for line in (SPLIT / f"{side}.jsonl").read_bytes().splitlines():
            row = json.loads(line)
            validate(row)
            uid = row["id"]
            if uid in seen or current["assignments"][uid]["split"] != side:
                raise ValueError(f"重复 ID 或归属不符 {uid}")
            seen.add(uid)
            rows.append(row)
        sides[side] = rows
    check_review(report["dev_ready"], sides["dev"])
    counts = Counter((r["batch"], r["review_status"]) for rows in sides.values() for r in rows)
    if (seen != current["assignments"].keys() or len(sides["dev"]) != 94
            or Counter(r["review_status"] for r in sides["train"]) != {"ok": 41, "pending": 345}
            or counts != {("batch-01", "ok"): 65, ("batch-01", "pending"): 175,
                          ("batch-02", "ok"): 70, ("batch-02", "pending"): 170}):
        raise ValueError("复核数量偏离 09B 约定，停止训练")
    return sides, {k: current[k] for k in ("algorithm", "seed", "assignment_sha256", "outputs")}


def decode(labels, offsets):
    """遇到孤立或类型不符的 I 计一次非法转移，按同类型 B 开始新实体。"""
    spans, invalid = [], 0
    active = None
    for index, (start, end) in zip(labels, offsets, strict=True):
        if start == end:
            continue
        if index == 0:
            active = None
            continue
        if not 0 < index < len(LABELS):
            raise ValueError("标签越界")
        prefix, kind = LABELS[index].split("-")
        if prefix == "I" and active == kind:
            spans[-1] = (kind, spans[-1][1], end)
        else:
            invalid += int(prefix == "I")
            spans.append((kind, start, end))
        active = kind
    return spans, invalid


def tokenize(fast, text):
    return fast(text, return_offsets_mapping=True, return_special_tokens_mask=True,
                padding=False, truncation=False)


def encode_row(fast, row, limit, encoded=None):
    validate(row)
    text = row["text"]
    item = tokenize(fast, text) if encoded is None else encoded
    if len(item["input_ids"]) > limit:
        raise ValueError("超过序列上限，拒绝截断")
    spans = [(e["start"], e["end"], e["type"], e["surface"])
             for e in row["entities"] if e["type"] in TYPES]
    labels = align(text, spans, item)
    gold = [(kind, a, b) for a, b, kind, _ in spans]
    offsets = item["offset_mapping"]
    if decode(labels, offsets) != (gold, 0) or all(x == IGNORE for x in labels):
        raise ValueError("BIO 往返不一致或无有效 token")
    return Example(row["id"], text, item["input_ids"], offsets, labels, gold)


def preprocess(fast, sides, limit):
    encoded = {r["id"]: tokenize(fast, r["text"]) for rows in sides.values() for r in rows}
    lengths = sorted(len(e["input_ids"]) for e in encoded.values())
    n = len(lengths)
    stats = dict(count=n, max=lengths[-1], p50=lengths[math.ceil(n * .50) - 1],
                 p95=lengths[math.ceil(n * .95) - 1], over_limit=sum(v > limit for v in lengths))
    limit = max(limit, lengths[-1])
    if limit > min(fast.model_max_length, 512):
        raise ValueError(f"超过 BERT 位置上限 {stats}")
    data, errors = {}, []
    for side, rows in sides.items():
        data[side] = []
        for row in rows:
            try:
                data[side].append(encode_row(fast, row, limit, encoded[row["id"]]))
            except ValueError as exc:
                errors.append((row["id"], str(exc)))
    if errors:
        raise ValueError(f"无法无损对齐 {errors}")
    stats.update(max_length=limit, restored=sum(len(e.gold) for rows in data.values() for e in rows))
    return data, stats


def collate(rows, pad_id):
    width = max(len(e.ids) for e in rows)
    ids = torch.full((len(rows), width), pad_id, dtype=torch.long)
    masks = torch.zeros_like(ids)
    labels = torch.full_like(ids, IGNORE)
    for i, item in enumerate(rows):
        size = len(item.ids)
        ids[i, :size] = torch.tensor(item.ids)
        masks[i, :size] = 1
        labels[i, :size] = torch.tensor(item.labels)
    return dict(input_ids=ids, attention_mask=masks, labels=labels)
