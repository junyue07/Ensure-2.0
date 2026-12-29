"""v0.2 结构、归属、关联和相似性检查。只对比副本做规范化。"""
import hashlib
import json
import re
import unicodedata
from collections import Counter, defaultdict
from difflib import SequenceMatcher
from itertools import combinations
from pathlib import Path

from generator import VERSION, generate
from templates import STATES

PILOT = Path(__file__).with_name("pilot.jsonl")
TYPES = dict(PROJECT=192, PERSON=47, ORGANIZATION=28, STUDENT_ID=23, EMAIL=21)
QUOTAS = dict(single=96, dual=48, other=48, negative=48)
THRESHOLD = 0.75


def require(condition, message):
    if not condition:
        raise ValueError(message)


def check_row(row):
    require(isinstance(row, dict) and set(row) == {"id", "group", "text", "entities"}, "样本字段错误")
    require(all(isinstance(row[k], str) and row[k].strip() for k in ("id", "group", "text")), "空字段")
    text, uid = row["text"], row["id"]
    text.encode("utf-8")
    require(isinstance(row["entities"], list), uid + " 实体必须为列表")
    cursor = 0
    for ent in row["entities"]:
        require(isinstance(ent, dict) and ent.get("type") in tuple(TYPES), uid + " 非法类型")
        kind = ent["type"]
        fields = {"type", "surface", "start", "end"}
        if kind == "PROJECT":
            fields.add("disclosure")
            require(ent.get("disclosure") in STATES, uid + " 语境标签错误")
        require(set(ent) == fields, uid + " 实体字段错误")
        start, end = ent["start"], ent["end"]
        require(type(start) is int and type(end) is int and cursor <= start < end <= len(text),
                uid + " 码点越界、乱序或重叠")
        value = text[start:end]
        require(value.strip() and value == ent["surface"], uid + " 原文切片不符")
        if kind == "EMAIL":
            require(re.fullmatch(r"[a-z0-9._+-]+@example\.(com|net|org)", value), uid + " 非示例邮箱")
        if kind == "STUDENT_ID":
            require(re.fullmatch(r"[0-9]{10}(?:[0-9]{2})?", value), uid + " 学号格式错误")
        cursor = end


def pilot():
    raw = PILOT.read_bytes()
    require(hashlib.sha256(raw).hexdigest() == "70189748443e02bc5212067483d3ccd9ea67aa9529c3500a19805cddcdd1d782",
            "v0.2 试标数据摘要不符")
    rows = [json.loads(line) for line in raw.decode("utf-8").splitlines()]
    for row in rows:
        check_row(row)
    return rows


def validate(rows, metadata):
    require(len(rows) == len(metadata) == 240, "样本和元数据各需 240 行")
    for row in rows:
        check_row(row)
    require(all(isinstance(m, dict) and isinstance(m.get("id"), str) for m in metadata), "元数据格式错误")
    by_id = {m["id"]: m for m in metadata}
    ids = {r["id"] for r in rows}
    require(len(ids) == 240 and ids == set(by_id), "重复 ID 或孤立元数据")
    seed = metadata[0].get("seed")
    require(type(seed) is int, "种子错误")
    categories, kinds, states = Counter(), Counter(), Counter()
    groups = defaultdict(list)
    owners = {}
    for row in rows:
        uid = row["id"]
        m = by_id[uid]
        category = m.get("category")
        require(category in tuple(QUOTAS) and m.get("status") == "pending"
                and m.get("source") == "synthetic" and m.get("version") == VERSION
                and m.get("source_id") == row["group"], uid + " 来源或复核状态错误")
        categories[category] += 1
        projects = {}
        for ent in row["entities"]:
            kinds[ent["type"]] += 1
            if ent["type"] == "PROJECT":
                name = ent["surface"]
                require(name not in projects, uid + " 双项目必须异名")
                require(owners.setdefault(name, row["group"]) == row["group"], uid + " 同名项目跨组")
                projects[name] = ent["disclosure"]
                states[ent["disclosure"]] += 1
        require(len(projects) == {"single": 1, "dual": 2}.get(category, 0)
                and bool(row["entities"]) == (category != "negative"), uid + " 类别与标注不符")
        if projects:
            groups[category, m.get("contrast")].append(projects)

    require(categories == QUOTAS and kinds == TYPES and states == dict.fromkeys(STATES, 48), "配额或实体统计不符")
    require(Counter(k for k, _ in groups) == {"single": 24, "dual": 24}, "对照组数量错误")
    for (kind, group), mentions in groups.items():
        if kind == "single":
            require(len(mentions) == 4 and len({name for x in mentions for name in x}) == 1
                    and {state for x in mentions for state in x.values()} == set(STATES), f"{group} 单项目对照错误")
        else:
            require(len(mentions) == 2 and mentions[0].keys() == mentions[1].keys(), f"{group} 项目不一致")
            a, b = mentions
            x, y = a
            require(a[x] != a[y] and a[x] == b[y] and a[y] == b[x], f"{group} 归属未交换")

    # 对照关系正确仍可能整组贴反。再逐项与本版本模板绑定比对，不能替代人工语义复核。
    expected, provenance = generate(seed)
    require(rows == expected and metadata == provenance, "与指定版本和种子生成的标注、关联或顺序不符")
    return dict(categories=dict(categories), types=dict(kinds), disclosure=dict(states),
                families=len({m["family"] for m in metadata}), groups=len({r["group"] for r in rows}))


def normalize(text):
    return "".join(unicodedata.normalize("NFKC", text).casefold().split())


def compare(rows, reference, contrast):
    """每对只计一次。相似度取两方向最大值，快速上界仅用于排除不足阈值的对。"""
    docs = rows + reference
    require(len({r["id"] for r in docs}) == len(docs), "与试标 ID 冲突")
    values = [normalize(r["text"]) for r in docs]
    raw, normalized = (dict(within=[], cross=[]) for _ in range(2))
    near = []
    for i, j in combinations(range(len(docs)), 2):
        if i >= len(rows):
            break
        x, y = docs[i], docs[j]
        a, b = x["id"], y["id"]
        scope = "within" if j < len(rows) else "cross"
        if x["text"] == y["text"]:
            raw[scope].append([a, b])
        s, t = values[i], values[j]
        if s == t:
            normalized[scope].append([a, b])
            continue
        match = SequenceMatcher(None, s, t, autojunk=False)
        if match.real_quick_ratio() < THRESHOLD or match.quick_ratio() < THRESHOLD:
            continue
        score = max(match.ratio(), SequenceMatcher(None, t, s, autojunk=False).ratio())
        if score >= THRESHOLD:
            near.append(dict(ids=[a, b], scope=scope, score=round(score, 4),
                             intentional=scope == "within" and contrast[a] == contrast[b],
                             texts=[x["text"], y["text"]]))
    near.sort(key=lambda pair: (-pair["score"], pair["ids"]))
    return dict(raw=raw, normalized=normalized, threshold=THRESHOLD, near=near)
