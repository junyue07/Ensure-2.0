"""严格联合评价与事后诊断隔离。所有计算基于原文码点。"""
from collections import Counter

from context_metrics import ratio
from context_rules import LABELS, PUBLIC
from ner_diagnostics import union

KINDS = ("定位与状态正确", "仅状态错", "边界错状态对", "边界与状态错", "漏检", "类型错", "合并或拆分")


def projects(items):
    return [e for e in items if e["type"] == "PROJECT"]


def span(e):
    return e["type"], e["start"], e["end"]


def keys(rows, field):
    # 保留预测的重数，重复预测不能重复得分。
    return Counter((r["id"], *span(e), e["disclosure"]) for r in rows for e in projects(r[field]))


def strict(rows, label=None):
    truth, pred = (keys(rows, f) for f in ("gold", "pred"))
    if label:
        truth, pred = (Counter({k: v for k, v in c.items() if k[-1] == label}) for c in (truth, pred))
    tp = (truth & pred).total()
    n, m = truth.total(), pred.total()
    return dict(tp=tp, fp=m-tp, fn=n-tp, precision=ratio(tp, m)["rate"], recall=ratio(tp, n)["rate"],
                f1=ratio(2*tp, m+n)["rate"])


def evaluate(rows):
    if len({r["id"] for r in rows}) != len(rows):
        raise ValueError("重复样本")
    single, dual = ([r for r in rows if len(projects(r["gold"])) == i] for i in (1, 2))
    joint = strict(rows)
    truth, pred = (Counter(k[:-1] for k in keys(rows, f).elements()) for f in ("gold", "pred"))
    matched = (truth & pred).total()
    return dict(joint=joint, classes={s: strict(rows, s) for s in LABELS},
                single=strict(single), dual=strict(dual),
                dual_correct=ratio(sum(strict([r])["tp"] == 2 for r in dual), len(dual)),
                conditional=ratio(joint["tp"], matched), all_correct=ratio(joint["tp"], truth.total()),
                state_errors=matched-joint["tp"], unlocated=truth.total()-matched,
                false_spans=pred.total()-matched)


def overlap(a, b):
    return max(0, min(a["end"], b["end"])-max(a["start"], b["start"]))


def diagnose(row, reference):
    """优先精确项目，再按交集长、同类型、端点距离、原顺序贪心配对。
    合并或拆分按重叠图识别。每个预测最多作一次主配对，每个真值只记一次。
    """
    gold, pred = projects(row["gold"]), row["pred"]
    edges = [(span(g) != span(p), -overlap(g, p), p["type"] != "PROJECT",
              abs(g["start"]-p["start"])+abs(g["end"]-p["end"]), i, j)
             for i, g in enumerate(gold) for j, p in enumerate(pred) if overlap(g, p)]
    pairs, used = {}, set()
    for *_, i, j in sorted(edges):
        if i not in pairs and j not in used:
            pairs[i] = pred[j]
            used.add(j)
    refs = {span(e): e for e in projects(reference)}
    records = []
    for i, g in enumerate(gold):
        p = pairs.get(i)
        related = [e for e in projects(pred) if overlap(e, g)]
        ref = refs[span(g)]
        if len(related) > 1 or any(sum(bool(overlap(e, h)) for h in gold) > 1 for e in related):
            kind = 6
        elif p is None:
            kind = 4
        elif p["type"] != "PROJECT":
            kind = 5
        else:
            kind = 2*int(span(p) != span(g)) + int(p["disclosure"] != g["disclosure"])
        delta = None
        if kind in (2, 3):
            delta = {s: p["scores"][s]-ref["scores"][s] for s in LABELS}
        records.append(dict(gold=g, kind=KINDS[kind], primary=p, overlapping_projects=related,
                            gold_input=ref, score_delta=delta))
    false = [p for p in projects(pred) if not any(overlap(p, g) for g in gold)]
    return dict(id=row["id"], text=row["text"], mentions=records, spurious=false)


def mask(items, policy, cutoff=None):
    if policy not in ("S1", "S2", "S3") or policy == "S3" and (cutoff is None or not 0 <= cutoff <= 1):
        raise ValueError("模拟策略或阈值错误")
    return union(span(e) for e in projects(items) if policy == "S1" or e["disclosure"] != PUBLIC
                 or policy == "S3" and e["scores"][PUBLIC] < cutoff)


def simulate(rows, policy, cutoff=None):
    c, causes, details = Counter(), Counter(), []
    for row in rows:
        gold, pred = projects(row["gold"]), projects(row["pred"])
        all_points = set(range(len(row["text"])))
        hidden = all_points if policy == "S4" else mask(pred, policy, cutoff)
        located = union(map(span, pred))
        protected = union(span(e) for e in gold if e["disclosure"] != PUBLIC)
        background = all_points - union(map(span, gold))
        c.update(chars=len(protected), covered=len(hidden & protected), background=len(background),
                 extra=len(hidden & background), relevant=int(bool(protected)),
                 affected=int(bool(protected-hidden)), nonprotected=len(all_points-protected),
                 over=len(hidden-protected))
        for e in gold:
            points = set(range(e["start"], e["end"]))
            hit = hidden & points
            if e["disclosure"] == PUBLIC:
                c["public"] += 1
                c["kept"] += not hit
                continue
            c["protected"] += 1
            if points == hit:
                c["full"] += 1
                continue
            c["partial" if hit else "missed"] += 1
            # 比较同一 NER 的全遮蔽并集，区分定位缺口与公开判断放行的码点。
            missing = points-located
            released = (points & located)-hidden
            if not points & located:
                cause = "无项目命中"
            elif missing and released:
                cause = "定位与公开判断共同缺口"
            elif missing:
                cause = "定位缺口"
            else:
                cause = "公开判断放行"
            causes[cause] += 1
            details.append(dict(id=row["id"], start=e["start"], end=e["end"], cause=cause,
                                location_gap=len(missing), released=len(released)))
    return dict(policy=policy, cutoff=cutoff, full=ratio(c["full"], c["protected"]),
                partial=ratio(c["partial"], c["protected"]), missed=ratio(c["missed"], c["protected"]),
                coverage=ratio(c["covered"], c["chars"]), retained=ratio(c["kept"], c["public"]),
                public_masked=ratio(c["public"]-c["kept"], c["public"]),
                background=ratio(c["extra"], c["background"]), nonprotected=ratio(c["over"], c["nonprotected"]),
                affected=ratio(c["affected"], c["relevant"]), all_texts=ratio(c["affected"], len(rows)),
                causes=causes, incomplete=details)
