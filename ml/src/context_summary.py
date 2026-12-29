"""按种子配对，用原始计数汇总比例，重复观测不当作新增样本。"""
from statistics import mean, stdev

from context_metrics import ratio
from context_rules import LABELS


def stats(values):
    valid = [v for v in values if v is not None]
    return dict(n=len(valid), mean=mean(valid) if valid else None,
                std=stdev(valid) if len(valid) > 1 else None)


def pool(rows):
    return ratio(sum(v["n"] for v in rows), sum(v["d"] for v in rows))


def flat(run, epoch="best"):
    m = run[epoch]
    result = dict(macro_f1=m["macro_f1"], train_seconds=run["train_seconds"],
                  peak_MiB=run["peak_MiB"], reserved_MiB=run["reserved_MiB"])
    for key in ("accuracy", "single", "dual", "dual_exact"):
        result[key] = m[key]["rate"]
    for group in ("subgroups", "association", "risk"):
        result.update({k: v["rate"] for k, v in m[group].items()})
    for label in LABELS:
        for key in ("precision", "recall", "f1"):
            result[f"{label}_{key}"] = m["classes"][label][key]
    return result


def aggregate(runs, epoch="best"):
    values = [flat(r, epoch) for r in runs]
    summary = {k: stats([v[k] for v in values]) for k in values[0]}
    data = [r[epoch] for r in runs]
    for key in ("accuracy", "single", "dual", "dual_exact"):
        summary[key]["pooled"] = pool([m[key] for m in data])
    for group in ("subgroups", "association", "risk"):
        for key in data[0][group]:
            summary[key]["pooled"] = pool([m[group][key] for m in data])
    return summary


def paired(left, right):
    """同一随机种子的右组减左组。错误类和资源消耗的下降计作改善。"""
    a, b = ({r["seed"]: flat(r) for r in runs} for runs in (left, right))
    if not a or a.keys() != b.keys() or len(a) != len(left) or len(b) != len(right):
        raise ValueError("种子无法一一配对")
    result = {}
    lower = {"train_seconds", "peak_MiB", "reserved_MiB", "swap", "neither",
             "non_public_as_public", "public_as_other", *LABELS[1:]}
    descriptive = {"same", "different", "first_only", "second_only"}
    for key in next(iter(a.values())):
        changes = {seed: b[seed][key] - a[seed][key] for seed in a
                   if a[seed][key] is not None and b[seed][key] is not None}
        improved = None if key in descriptive else sum(
            v < 0 if key in lower else v > 0 for v in changes.values())
        result[key] = dict(values=changes, improved=improved, **stats(changes.values()))
    return result
