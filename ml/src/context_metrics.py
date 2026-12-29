"""固定四类顺序，行是真值，列是预测。"""
from collections import Counter, defaultdict

from context_rules import LABELS, PUBLIC


def ratio(n, d):
    return dict(n=n, d=d, rate=n/d if d else None)


def ceiling(items):
    # 相同正文即使有不同来源 ID 也只能输出一个类别。
    by_text = defaultdict(Counter)
    for m in items:
        by_text[m["text"]][m["disclosure"]] += 1
    return ratio(sum(max(v.values()) for v in by_text.values()), len(items))


def evaluate(items, predictions):
    matrix = [[0]*4 for _ in LABELS]
    groups = defaultdict(list)
    for item, guess in zip(items, predictions, strict=True):
        true = item["disclosure"]
        matrix[LABELS.index(true)][LABELS.index(guess)] += 1
        groups[item["source_sample_id"]].append((true, true == guess))
    stats = {}
    for i, name in enumerate(LABELS):
        tp = matrix[i][i]
        actual, predicted = sum(matrix[i]), sum(row[i] for row in matrix)
        stats[name] = dict(support=actual, precision=ratio(tp, predicted)["rate"],
                           recall=ratio(tp, actual)["rate"], f1=ratio(2*tp, predicted+actual)["rate"])
    risk = {s: ratio(matrix[i][0], sum(matrix[i])) for i, s in enumerate(LABELS) if i}
    risk["non_public_as_public"] = ratio(sum(r[0] for r in matrix[1:]), sum(map(sum, matrix[1:])))
    risk["public_as_other"] = ratio(sum(matrix[0][1:]), sum(matrix[0]))
    single = [g for g in groups.values() if len(g) == 1]
    dual = [g for g in groups.values() if len(g) == 2]
    different = [g for g in dual if g[0][0] != g[1][0]]

    def accuracy(rows):
        return ratio(sum(ok for group in rows for _, ok in group), sum(map(len, rows)))

    def exact(rows):
        return ratio(sum(all(ok for _, ok in group) for group in rows), len(rows))

    # 宏平均固定四类，未预测出的类按 F1=0 计，空评估集不定义。
    metrics = dict(accuracy=accuracy(groups.values()),
                   macro_f1=sum(v["f1"] or 0 for v in stats.values()) / 4 if items else None,
                   classes=stats, single=accuracy(single), dual=accuracy(dual),
                   dual_exact=exact(dual), different=accuracy(different), different_exact=exact(different))
    return metrics, matrix, risk
