"""核对已存开发集预测并生成 10B 配对统计，不执行训练。"""
import json
import sys
from collections import defaultdict

from runtime import ROOT, configure

configure()
sys.path.insert(0, str(ROOT / "src"))
from context_experiment import INPUT, OUT, measure, read, threshold, write
from context_summary import aggregate, paired, pool


def pair_details(rows):
    groups = defaultdict(list)
    for row in rows:
        groups[row["source_sample_id"]].append(row)
    details = []
    for uid, records in groups.items():
        if len(records) == 2:
            ordered = sorted(records, key=lambda r: r["target_start"])
            details.append(dict(source_id=uid, text=ordered[0]["text"],
                                targets=[{k: r[k] for k in ("mention_id", "target_surface", "target_start",
                                                            "target_end", "disclosure", "prediction", "scores")}
                                         for r in ordered]))
    return details


def threshold_table(runs, cutoffs):
    return [dict(cutoff=t, **{key: pool([rows[i][key] for rows in runs])
                              for key in ("false_public", "recall", "fallback")})
            for i, t in enumerate(cutoffs)]


def main():
    cfg = read(OUT / "experiment-config.json")
    seeds = cfg["seeds"]
    cutoffs = [None, *cfg["thresholds"]]
    data, tables, risks, details = {}, {}, {}, {}
    orders = {}
    golden = list(map(json.loads, (INPUT / "context-dev.jsonl").read_bytes().splitlines()))
    for method in cfg["methods"]:
        data[method], tables[method], risks[method] = [], {}, {}
        for seed in seeds:
            path = OUT / method / str(seed)
            run = read(path / "metrics.json")
            config = read(path / "config.json")
            history = read(path / "training-history.json")
            if orders.setdefault(seed, config["order_sha256"]) != config["order_sha256"]:
                raise ValueError("样本顺序不一致")
            if (len(history) != 5 or run["best"] != max(history, key=lambda m: m["macro_f1"])
                    or history[-1] != run["last"] or not run["reload_verified"]):
                raise ValueError("选模或重载异常")
            rows = list(map(json.loads, (path / "predictions.jsonl").read_bytes().splitlines()))
            if any(any(r[k] != v for k, v in m.items()) for r, m in zip(rows, golden, strict=True)):
                raise ValueError("开发集出现变化")
            best = run["best"]
            if any(v != best[k] for k, v in measure(golden, rows).items()):
                raise ValueError("预测与评估结果不一致")
            data[method].append(run)
            risks[method][seed] = best["risk"]
            tables[method][seed] = [dict(cutoff=t, **threshold(golden, rows, t)) for t in cutoffs]
            for pair in pair_details(rows):
                targets = pair.pop("targets")
                entry = details.setdefault(pair["source_id"], {**pair, "seeds": {}})
                entry["seeds"].setdefault(seed, {})[method] = targets
        tables[method]["pooled"] = threshold_table(list(tables[method].values()), cutoffs)
    result = {stage: {k: aggregate(runs, stage) for k, runs in data.items()} for stage in ("best", "last")}
    result["paired"] = {f"{b}-{a}": paired(data[a], data[b]) for a, b in ("EF", "FG")}
    summary = result["best"]
    fixed = read(INPUT / "rule-baselines.json")
    comparison = {k: dict(source="10A", accuracy=fixed[k]["accuracy"]["rate"],
                          macro_f1=fixed[k]["macro_f1"]) for k in "ABCD"}
    for k in data:
        comparison[k] = dict(source="10B", accuracy=summary[k]["accuracy"]["mean"],
                             macro_f1=summary[k]["macro_f1"]["mean"])
        risks[k]["pooled"] = {s: summary[k][s]["pooled"] for s in data[k][0]["best"]["risk"]}
    write(OUT / "experiment-summary.json", result)
    write(OUT / "seed-results.json", data)
    write(OUT / "baseline-comparison.json", comparison)
    write(OUT / "threshold-analysis.json", tables)
    write(OUT / "risk-analysis.json", risks)
    write(OUT / "target-association.json", list(details.values()))
    print(comparison)


if __name__ == "__main__":
    main()
