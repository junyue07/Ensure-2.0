"""开发集诊断。输入实体统一为 (类型, 原文起点, 原文终点)。"""
import re
from collections import Counter

from checks import normalize
from diagnose import scan, SUFFIXES
from ner_data import TYPES
from ner_metrics import counts

PAIRS = {"“": "”", "‘": "’", "《": "》", "「": "」", "『": "』", '"': '"', "'": "'"}
CATEGORIES = ("完全漏检", "多识别实体", "左边界错误", "右边界错误", "双边界错误",
              "实体类型错误", "实体合并", "实体拆分")


def quoted(text):
    # 每种标点独立扫描，只取同类成对符号之间的非空原文，不裁剪空白。
    result = set()
    for left, right in PAIRS.items():
        for m in re.finditer(f"{left}([^{left}{right}\\r\\n]+){right}", text):
            result.add(("PROJECT", *m.span(1)))
    return result


def spans(items):
    return {(e["type"], e["start"], e["end"]) for e in items}


def measured(gold, found):
    values = counts(gold, found)
    if not gold:
        values["recall"] = None
    if not found:
        values["precision"] = None
    if not gold and not found:
        values["f1"] = None
    return values


def sample_group(group, methods):
    def collect(rows, project):
        return {(uid, *e) for uid, entities in rows.items() if uid in group
                for e in entities if not project or e[0] == "PROJECT"}

    gold = collect(methods["gold"], False)
    projects = collect(methods["gold"], True)
    return dict(samples=len(group), support=len(gold), projects=len(projects),
                project={k: measured(projects, collect(methods[k], True)) for k in "ABCD"},
                micro={k: measured(gold, collect(methods[k], False)) for k in "CD"},
                fp_texts={k: sum(bool(methods[k][i]) for i in group if not methods["gold"][i])
                          for k in "CD"})


def ratio(n, d):
    return n / d if d else None


def mention_group(mentions, methods, kind):
    # 纯金标属性的分组没有可靠的 FP 分母，只提供严格召回。
    hits = {k: sum(e in methods[k][i] for i, e in mentions)
            for k in ("ABCD" if kind == "PROJECT" else "CD")}
    return dict(samples=len({uid for uid, _ in mentions}), support=len(mentions), hits=hits,
                recall={k: ratio(v, len(mentions)) for k, v in hits.items()})


def groups(rows, train, categories, methods):
    by_text, by_entity, overlap = {}, {}, {}
    ids = set(rows)
    scopes = {b: {i for i in ids if rows[i]["batch"] == b} for b in ("batch-01", "batch-02")}
    scopes.update({c: {i for i in ids if categories[i] == c} for c in ("single", "dual", "negative")})
    scopes["无NER"] = {i for i in ids if not methods["gold"][i]}
    scopes["仅规则"] = {i for i in scopes["无NER"] if rows[i]["entities"]}
    if scopes["无NER"] - scopes["仅规则"] != scopes["negative"]:
        raise ValueError("无标注文本与原始类别不一致")
    for name, scope in scopes.items():
        by_text[name] = sample_group(scope, methods)

    for kind in TYPES:
        known = {normalize(e["surface"]) for r in train for e in r["entities"] if e["type"] == kind}
        items = {(i, e): rows[i]["text"][e[1]:e[2]] for i in ids
                 for e in methods["gold"][i] if e[0] == kind}
        names = {normalize(s) for s in items.values()}
        overlap[kind] = dict(train=len(known), dev=len(names), shared=sorted(known & names))
        predicates = {"已见": lambda s: normalize(s) in known, "未见": lambda s: normalize(s) not in known}
        if kind == "PERSON":
            for n in sorted({2, 3, 4} | {len(s) for s in items.values()}):
                predicates[f"{n}字"] = lambda s, n=n: len(s) == n
        if kind == "PROJECT":
            bracketed = set()
            for i, (_, a, b) in items:
                t = rows[i]["text"]
                if a and b < len(t) and PAIRS.get(t[a - 1]) == t[b]:
                    bracketed.add((i, ("PROJECT", a, b)))
            by_entity["PROJECT/有引号"] = mention_group(bracketed, methods, kind)
            by_entity["PROJECT/无引号"] = mention_group(set(items) - bracketed, methods, kind)
            predicates.update({"固定词尾": lambda s: s.endswith(SUFFIXES),
                               "非固定词尾": lambda s: not s.endswith(SUFFIXES),
                               "含英文或数字": lambda s: bool(re.search("[a-z0-9]", normalize(s))),
                               "不含英文或数字": lambda s: not re.search("[a-z0-9]", normalize(s))})
        for name, match in predicates.items():
            subset = [key for key, s in items.items() if match(s)]
            by_entity[f"{kind}/{name}"] = mention_group(subset, methods, kind)
    structured = Counter(e["type"] for i in scopes["仅规则"] for e in rows[i]["entities"])
    return dict(text=by_text, mention=by_entity, name_overlap=overlap, structured=structured)


def compare(rows, train, categories, paired):
    methods = {"gold": {}, "A": {}, "B": {}, "C": {}, "D": {}}
    for r in paired:
        uid, text = r["id"], r["text"]
        if rows[uid]["text"] != text or uid in methods["gold"]:
            raise ValueError("预测正文或 ID 不符")
        methods["A"][uid] = scan(text)
        methods["B"][uid] = quoted(text)
        for method, key in (("gold", "gold"), ("C", "predicted"), ("D", "constrained")):
            methods[method][uid] = spans(r[key])
        if methods["gold"][uid] != {e for e in spans(rows[uid]["entities"]) if e[0] in TYPES}:
            raise ValueError("金标不符")
    if set(methods["gold"]) != set(rows):
        raise ValueError("预测清单缺失")
    return sample_group(set(rows), methods), groups(rows, train, categories, methods), methods


def intersection(g, p):
    return max(0, min(g[2], p[2]) - max(g[1], p[1]))


def diagnose(gold, pred):
    """先剔除 TP，按交集长度、类型一致、端点距离及字典序贪心一对一匹配。"""
    left, right = gold - pred, pred - gold
    links = sorted((-intersection(g, p), g[0] != p[0], abs(g[1]-p[1]) + abs(g[2]-p[2]), g, p)
                   for g in left for p in right if intersection(g, p))
    matches = []
    for *_, g, p in links:
        if g in left and p in right:
            matches.append(([g], [p]))
            left.remove(g)
            right.remove(p)
    # 未配对片段只归属于交集最大的主配对，不再重复计作漏检或多识别。
    events = []
    for remaining, side, reason in ((left, 0, "完全漏检"), (right, 1, "多识别实体")):
        for span in sorted(remaining):
            anchor = max(matches, key=lambda pair: intersection(span, pair[1-side][0]), default=None)
            if anchor and intersection(span, anchor[1-side][0]):
                anchor[side].append(span)
            else:
                events.append(dict(reason=reason, gold=[span] if not side else [],
                                   predicted=[span] if side else []))
    for gs, ps in matches:
        g, p = gs[0], ps[0]
        if len(gs) > 1:
            reason = "实体合并"
        elif len(ps) > 1:
            reason = "实体拆分"
        elif g[0] != p[0]:
            reason = "实体类型错误"
        elif g[1] == p[1]:
            reason = "右边界错误"
        elif g[2] == p[2]:
            reason = "左边界错误"
        else:
            reason = "双边界错误"
        events.append(dict(reason=reason, gold=sorted(gs), predicted=sorted(ps)))
    return events


def errors(paired):
    result = []
    for r in paired:
        gold, raw, alt = (spans(r[key]) for key in ("gold", "predicted", "constrained"))
        if raw == gold:
            continue
        delta = len(gold ^ raw) - len(gold ^ alt)
        result.append(dict(**r, affected=sorted({e[0] for e in gold ^ raw}),
                           fp=len(raw - gold), fn=len(gold - raw), events=diagnose(gold, raw),
                           change="改善" if delta > 0 else "变差" if delta < 0 else "持平",
                           delta_errors=delta))
    return result


def union(items):
    return {i for _, a, b in items for i in range(a, b)}


def risk(rows, gold, pred, typed, kind=None):
    """按实体独立判断完整性。误遮蔽的背景始终扣除三类金标并集。"""
    full = partial = missed = covered = chars = background = extra = affected = relevant = 0
    for uid, r in rows.items():
        actual, found = gold[uid], pred[uid]
        mask = union(e for e in found if not typed or not kind or e[0] == kind)
        all_true = union(actual)
        background += len(r["text"]) - len(all_true)
        extra += len(mask - all_true)
        selected = [e for e in actual if not kind or e[0] == kind]
        relevant += bool(selected)
        hits = set()
        incomplete = False
        for t, a, b in selected:
            eligible = union(e for e in found if e[0] == t) if typed else mask
            points = set(range(a, b)) & eligible
            hits.update(points)
            if len(points) == b - a:
                full += 1
            else:
                incomplete = True
                if points:
                    partial += 1
                else:
                    missed += 1
        covered += len(hits)
        chars += len(union(selected))
        affected += incomplete
    return dict(full=full, partial=partial, missed=missed, covered=covered, chars=chars,
                coverage=ratio(covered, chars), extra=extra, background=background,
                false_mask_rate=ratio(extra, background), affected=affected, total=len(rows),
                text_rate=ratio(affected, len(rows)), relevant=relevant, conditional=ratio(affected, relevant))
