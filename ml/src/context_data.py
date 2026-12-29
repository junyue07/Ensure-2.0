"""10A 从既有切分逐次提取提及，不接触模型参数。"""
import copy
import hashlib
import json
import math
from collections import defaultdict, Counter

from context_rules import LABELS
from ner_data import validate, SPLIT
from runtime import tokenizer

OPEN, CLOSE = "[E1]", "[/E1]"


def mark(text, start, end):
    if OPEN in text or CLOSE in text:
        raise ValueError("原文含保留标记")
    if type(start) is not int or type(end) is not int or not 0 <= start < end <= len(text):
        raise ValueError("目标区间错误")
    return text[:start] + OPEN + text[start:end] + CLOSE + text[end:]


def restore(marked):
    if marked.count(OPEN) != 1 or marked.count(CLOSE) != 1:
        raise ValueError("标记数量异常")
    left, tail = marked.split(OPEN)
    middle, right = tail.split(CLOSE)
    if not middle:
        raise ValueError("目标为空")
    return left + middle + right


def convert(row, split, assignment):
    validate(row)
    if (split not in ("train", "dev") or assignment["split"] != split or assignment["batch"] != row["batch"]
            or (split == "dev" and row["review_status"] != "ok")):
        raise ValueError("切分归属或复核异常")
    uid, text = row["id"], row["text"]
    items = []
    for e in row["entities"]:
        if e["type"] != "PROJECT":
            if "disclosure" in e:
                raise ValueError("非项目实体不允许携带公开状态")
            continue
        if e.get("disclosure") not in LABELS:
            raise ValueError(f"{uid} 的 disclosure 缺失或非法")
        start, end = e["start"], e["end"]
        marked = mark(text, start, end)
        if restore(marked) != text:
            raise ValueError(f"{uid} 标记还原失败")
        items.append(dict(source_sample_id=uid, mention_id=f"{uid}:{start}-{end}",
                          text=text, target_start=start, target_end=end, target_surface=e["surface"],
                          disclosure=e["disclosure"], label=LABELS.index(e["disclosure"]), split=split,
                          batch=row["batch"], annotation_source=row["annotation_source"],
                          review_status=row["review_status"], marked_text=marked))
    return items


def load(directory=SPLIT):
    manifest = json.loads((directory / "split-manifest.json").read_bytes())
    if manifest["quarantine"]:
        raise ValueError("切分包含隔离样本")
    assignments = manifest["assignments"]
    canonical = json.dumps(assignments, sort_keys=True, ensure_ascii=False, separators=(",", ":")) + "\n"
    if hashlib.sha256(canonical.encode()).hexdigest() != manifest["assignment_sha256"]:
        raise ValueError("原分配清单摘要异常")
    seen, mention_ids = set(), set()
    sides, inputs = {}, {}
    for side in ("train", "dev"):
        name = side + ".jsonl"
        raw = (directory / name).read_bytes()
        inputs[name] = hashlib.sha256(raw).hexdigest()
        if inputs[name] != manifest["outputs"][name]:
            raise ValueError(f"{name} 与切分清单摘要不符")
        sides[side] = []
        for line in raw.splitlines():
            row = json.loads(line)
            uid = row["id"]
            if uid not in assignments or uid in seen:
                raise ValueError("未知或重复的原始样本")
            seen.add(uid)
            for item in convert(row, side, assignments[uid]):
                if item["mention_id"] in mention_ids:
                    raise ValueError("重复提及 ID")
                mention_ids.add(item["mention_id"])
                sides[side].append(item)
    if seen != assignments.keys():
        raise ValueError("源样本不全")
    inputs["assignment_sha256"] = manifest["assignment_sha256"]
    inputs["split-manifest.json"] = hashlib.sha256((directory / "split-manifest.json").read_bytes()).hexdigest()
    return sides, inputs


def extended(base=None):
    original = tokenizer() if base is None else base
    fast = copy.deepcopy(original)
    before = len(original)
    added = fast.add_special_tokens({"additional_special_tokens": [OPEN, CLOSE]})
    ids = {s: fast.convert_tokens_to_ids(s) for s in (OPEN, CLOSE)}
    if (added != 2 or len(original) != before or len(fast) != before + 2
            or len(set(ids.values())) != 2 or not fast.is_fast
            or any(fast.encode(s, add_special_tokens=False) != [i] or i not in fast.all_special_ids
                   for s, i in ids.items())):
        raise ValueError("特殊 Token 未独立注册")
    return fast, dict(before=before, after=len(fast), ids=ids, resize_token_embeddings=len(fast))


def token_length(fast, item):
    text = item["marked_text"]
    encoded = fast(text, truncation=False, padding=False, return_offsets_mapping=True)
    ids, offsets = encoded["input_ids"], encoded["offset_mapping"]
    opening, closing = fast.convert_tokens_to_ids([OPEN, CLOSE])
    if ids.count(opening) != 1 or ids.count(closing) != 1:
        raise ValueError("标记分词失败")
    i, j = ids.index(opening), ids.index(closing)
    a, b = item["target_start"], item["target_end"] + len(OPEN)
    if (offsets[i] != (a, a + len(OPEN)) or offsets[j] != (b, b + len(CLOSE)) or j <= i + 1
            or text[a + len(OPEN):b] != item["target_surface"] or restore(text) != item["text"]
            or ids[i+1:j] != fast.encode(item["target_surface"], add_special_tokens=False)):
        raise ValueError(f"目标无法完整保留 {item['mention_id']}")
    return len(ids)


def lengths(values):
    values = sorted(values)
    n = len(values)
    if not n:
        return dict(n=0, min=None, p50=None, p95=None, max=None, over128=0)
    return dict(n=n, min=values[0], p50=values[math.ceil(.50*n)-1], p95=values[math.ceil(.95*n)-1],
                max=values[-1], over128=sum(x > 128 for x in values))


def by_source(items):
    groups = defaultdict(list)
    for m in items:
        groups[m["source_sample_id"]].append(m)
    for group in groups.values():
        group.sort(key=lambda m: m["target_start"])
        if len(group) > 2 or len({m["text"] for m in group}) != 1:
            raise ValueError("不符合单双项目语料契约")
    return list(groups.values())


def status_counts(items):
    counts = Counter(m["disclosure"] for m in items)
    return {k: counts[k] for k in LABELS}


def position(item):
    # 按目标中心在所在句中的相对位置三等分，句末标点不计入句长。
    text, a, b = item["text"], item["target_start"], item["target_end"]
    stops = "。？！!?\n"
    left = max(text.rfind(c, 0, a) for c in stops) + 1
    right = next((i for i in range(b, len(text)) if text[i] in stops), len(text))
    return ("句首", "句中", "句尾")[3 * (a+b-2*left) // (2*(right-left))]


def distribution(items):
    groups = by_source(items)
    dual = [g for g in groups if len(g) == 2]
    mat = [[0]*4 for _ in LABELS]
    for a, b in dual:
        mat[a["label"]][b["label"]] += 1
    same = sum(mat[i][i] for i in range(4))
    first, second = (status_counts(g[i] for g in dual) for i in (0, 1))
    names = defaultdict(Counter)
    for m in items:
        names[m["target_surface"]][m["disclosure"]] += 1
    counts = status_counts(items)
    pos = {p: status_counts(m for m in items if position(m) == p) for p in ("句首", "句中", "句尾")}
    return dict(mentions=len(items), texts=len(groups), single=len(groups)-len(dual), dual=len(dual),
                single_status=status_counts(g[0] for g in groups if len(g) == 1),
                dual_status=status_counts(m for g in dual for m in g),
                status=counts, shares={s: v/len(items) for s, v in counts.items()},
                batches={b: status_counts(m for m in items if m["batch"] == b)
                         for b in sorted({m["batch"] for m in items})},
                review=Counter(m["review_status"] for m in items),
                review_texts=Counter(g[0]["review_status"] for g in groups),
                annotation_source=Counter(m["annotation_source"] for m in items),
                text_length=lengths(len(g[0]["text"]) for g in groups),
                mention_text_length=lengths(len(m["text"]) for m in items),
                token_length=lengths(m["token_length"] for m in items),
                positions=pos, position_totals={p: sum(v.values()) for p, v in pos.items()},
                names=names, unique_names=len(names), multi_status_names=sum(len(c)>1 for c in names.values()),
                distinct_by_status={s: sum(s in c for c in names.values()) for s in LABELS},
                pairs=dict(matrix=mat, same=same, different=len(dual)-same, first=first, second=second,
                           total_variation=sum(abs(first[s]-second[s]) for s in LABELS)/(2*len(dual))
                           if dual else None))
