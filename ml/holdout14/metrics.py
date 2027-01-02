"""只对已经落盘的结果计分。严格联合命中与条件准确率分开。"""
from collections import Counter
from statistics import mean

import context_metrics
from context_metrics import ratio
from context_rules import LABELS
from holdout_lock import require
from joint_metrics import strict, projects, span
from ner_data import TYPES
from ner_diagnostics import measured


def index(rows):
    mapping = {r["id"]: r for r in rows}
    require(len(mapping) == len(rows), "重复 ID")
    return mapping


def join(inputs, gold, predictions, controls):
    sources = [index(x) for x in (inputs, gold, predictions, controls)]
    require(all(s.keys() == sources[0].keys() for s in sources), "缺少或未知 ID")
    result = []
    for uid in sources[0]:
        r, g, p, c = (s[uid] for s in sources)
        row = dict(id=uid, text=r["text"], gold=g["entities"], oracle=c["oracle"],
                   **{key: p[key] for key in ("raw", "bio", "suffix", "quote")})
        for method in ("gold", "oracle", "raw", "bio", "suffix", "quote"):
            seen = set()
            for e in row[method]:
                k, a, b = span(e)
                require(k in TYPES and type(a) is type(b) is int and 0 <= a < b <= len(r["text"])
                        and e["surface"] == r["text"][a:b] and span(e) not in seen, "区间、类型或重数错误")
                seen.add(span(e))
                if method in ("suffix", "quote", "oracle"):
                    require(k == "PROJECT", "仅允许项目")
                if k == "PROJECT" and method not in ("suffix", "quote"):
                    require(e["disclosure"] in LABELS, "缺失或未知状态")
        require(list(map(span, projects(row["gold"]))) == list(map(span, row["oracle"])), "人工边界对照不全")
        result.append(row)
    return result


def ner(rows, method):
    only = method in ("suffix", "quote")

    def select(field, kind):
        return {(r["id"], *span(e)) for r in rows for e in r[field] if kind == "micro" or e["type"] == kind}

    kinds = ("PROJECT",) if only else (*TYPES, "micro")
    results = {kind: measured(select("gold", kind), select(method, kind)) for kind in kinds}
    empty = [r for r in rows if not r["gold"]]
    no_project = [r for r in rows if not projects(r["gold"])]
    return dict(scores=results, empty=ratio(sum(bool(r[method]) for r in empty), len(empty)),
                no_project=ratio(sum(bool(projects(r[method])) for r in no_project), len(no_project)))


def dual(rows, method):
    # 第一、第二位置在真值上定义，避免漏检或多检使后一个项目错位。
    groups = {"all": [], "different": [], "same": []}
    for r in rows:
        gold, found = projects(r["gold"]), projects(r[method])
        if len(gold) != 2:
            continue
        predicted = {span(e): e["disclosure"] for e in found}
        a, b = [predicted.get(span(g)) == g["disclosure"] for g in gold]
        flags = (a, b, a and b and len(found) == 2)
        groups["all"].append(flags)
        groups["same" if gold[0]["disclosure"] == gold[1]["disclosure"] else "different"].append(flags)

    def counts(items):
        n = len(items)
        a, b, both = (sum(item[i] for item in items) for i in range(3))
        return dict(first=ratio(a, n), second=ratio(b, n), mentions=ratio(a+b, n*2), exact=ratio(both, n))
    return {k: counts(v) for k, v in groups.items()}


def score(rows):
    detection = {m: ner(rows, m) for m in ("suffix", "quote", "raw", "bio")}
    joint = {}
    for method in ("raw", "bio"):
        pairs = [dict(id=r["id"], gold=r["gold"], pred=r[method]) for r in rows]
        result = strict(pairs)
        matched = detection[method]["scores"]["PROJECT"]["tp"]
        joint[method] = dict(**result, located=matched, conditional=ratio(result["tp"], matched))
    items, labels = [], []
    for r in rows:
        for g, p in zip(projects(r["gold"]), r["oracle"], strict=True):
            items.append(dict(source_sample_id=r["id"], disclosure=g["disclosure"]))
            labels.append(p["disclosure"])
    stats, matrix, risk = context_metrics.evaluate(items, labels)
    valid = [v["f1"] for v in stats["classes"].values() if v["f1"] is not None]
    stats["macro_f1"] = mean(valid) if valid else None
    return dict(texts=len(rows), ner=detection, context=stats, matrix=matrix, risk=risk,
                joint=joint, dual={m: dual(rows, m) for m in ("oracle", "raw", "bio")})


def recount(rows, summary):
    """第二套计数逐篇移除已匹配项，独立核对无目标、重复命中和双项目。"""
    require(len(rows) == summary["texts"] == len(index(rows)), "文本数量不符")
    matrix = Counter()
    for r in rows:
        for e in r["oracle"]:
            g, = [g for g in r["gold"] if g["type"] == "PROJECT"
                  and g["start"] == e["start"] and g["end"] == e["end"]]
            matrix[g["disclosure"], e["disclosure"]] += 1
    require([[matrix[a, b] for b in LABELS] for a in LABELS] == summary["matrix"], "分类矩阵不符")
    require(sum(matrix[a, a] for a in LABELS) == summary["context"]["accuracy"]["n"]
            and matrix.total() == summary["context"]["accuracy"]["d"], "分类准确数不符")
    for m in ("raw", "bio", "suffix", "quote", "oracle"):
        hits, missed, extras, negatives = Counter(), Counter(), Counter(), Counter()
        positions = Counter()
        for r in rows:
            remaining = list(r[m])
            targets = [g for g in r["gold"] if g["type"] == "PROJECT"]
            if not r["gold"]:
                negatives["empty"] += 1
                negatives["empty_fp"] += bool(remaining)
            if not targets:
                negatives["none"] += 1
                negatives["none_fp"] += any(e["type"] == "PROJECT" for e in remaining)
            pairs = []
            for g in r["gold"]:
                k = g["type"]
                p = next((e for e in remaining if all(e[t] == g[t] for t in ("start", "end", "type"))), None)
                if p:
                    hits[k] += 1
                    remaining.remove(p)
                else:
                    missed[k] += 1
                if k == "PROJECT":
                    pairs.append(bool(p and p.get("disclosure") == g["disclosure"]))
            extras.update(e["type"] for e in remaining)
            hits["joint"] += sum(pairs)
            missed["joint"] += len(pairs) - sum(pairs)
            num = sum(e["type"] == "PROJECT" for e in r[m])
            extras["joint"] += num - sum(pairs)
            if len(pairs) == 2:
                for group in ("all", "different" if targets[0]["disclosure"] != targets[1]["disclosure"] else "same"):
                    for name, value in zip(("first", "second", "mentions", "exact", "n"),
                                           (*pairs, sum(pairs), all(pairs) and num == 2, 1)):
                        positions[group, name] += value
        if m != "oracle":
            entry = summary["ner"][m]
            for key, prefix in (("empty", "empty"), ("no_project", "none")):
                require(entry[key] == ratio(negatives[prefix+"_fp"], negatives[prefix]), "误报篇数不符")
            for k, result in entry["scores"].items():
                kinds = TYPES if k == "micro" else [k]
                for name, counter in (("tp", hits), ("fp", extras), ("fn", missed)):
                    require(result[name] == sum(counter[t] for t in kinds), f"{m}/{k} 复算不符")
                require(result["tp"] + result["fn"] == result["support"], "支持数不符")
        if m in summary["joint"]:
            j = summary["joint"][m]
            require((j["tp"], j["fp"], j["fn"], j["located"]) ==
                    (hits["joint"], extras["joint"], missed["joint"], hits["PROJECT"]), "联合复算不符")
        if m in summary["dual"]:
            for group, parts in summary["dual"][m].items():
                for key, result in parts.items():
                    d = positions[group, "n"] * (2 if key == "mentions" else 1)
                    require(result == ratio(positions[group, key], d), "双项目复算不符")
