"""一次复验后重用种子 42，另外四次从原始预训练权重初始化。"""
import gc
import hashlib
import json
import statistics
import sys
from importlib.metadata import version
from itertools import batched
from tempfile import TemporaryDirectory

from train_ner import (ROOT, REVISION, evaluate, fit, jsonlines, load_best, preprocess,
                       require_cuda, tokenizer, torch, verified_split, write)
from ner_data import decode
from ner_decode import viterbi
from ner_metrics import score
from ner_model import entities

BASE = ROOT / "runs/ner-baseline"
OUT = ROOT / "runs/ner-analysis-09c"
SEEDS = (42, 123, 2025, 3407, 7777)


def read(path):
    return json.loads(path.read_bytes())


def records(path):
    return [json.loads(line) for line in path.read_bytes().splitlines()]


def replay(sides, cfg):
    model, fast = load_best(BASE / "best", require_cuda())
    data, _ = preprocess(fast, sides, cfg["max_length"])
    dev = data["dev"]
    # 直接调用原评估器。钩子只保留同一次前向输出，不改写 logits。
    outputs = []
    hook = model.register_forward_hook(lambda m, args, result: outputs.append(result.logits.detach().cpu()))
    try:
        metrics, original = evaluate(model, dev, fast, cfg["batch_size"])
    finally:
        hook.remove()
    errors = [r for r in original if r["predicted"] != r["gold"]]
    saved = read(BASE / "metrics.json")
    if (original != records(BASE / "predictions.jsonl") or errors != records(BASE / "errors.jsonl")
            or any(saved[k] != value for k, value in metrics.items())):
        raise ValueError("09B 复验不一致，停止复用")
    constrained, digest = {}, hashlib.sha256()
    for chunk, batch in zip(batched(dev, cfg["batch_size"]), outputs, strict=True):
        digest.update(batch.numpy().tobytes())
        for item, matrix in zip(chunk, batch, strict=True):
            offsets = item.offsets + [(0, 0)] * (len(matrix) - len(item.ids))
            path = viterbi(matrix.tolist(), offsets)
            spans, bad = decode(path, offsets)
            if bad:
                raise ValueError("约束路径出现非法转移")
            constrained[item.uid] = spans
    for r in original:
        r["constrained"] = entities(r["text"], constrained[r["id"]])
    d = score({e.uid: e.gold for e in dev}, constrained)
    result = dict(samples=len(dev), confirmed=sum(r["review_status"] == "ok" for r in sides["dev"]),
                  error_texts=len(errors), logits_sha256=digest.hexdigest(),
                  C=metrics, D=dict(**d, invalid_bio=0))
    print(json.dumps(result), flush=True)
    return original, result


def summarize(rows):
    summary = {}
    for key in rows[0].keys() - {"seed"}:
        vals = [r[key] for r in rows]
        summary[key] = dict(mean=statistics.mean(vals), std=statistics.stdev(vals),
                            min=min(vals), max=max(vals))
    return dict(runs=rows, summary=dict(sorted(summary.items())))


def seed_row(seed, history):
    if len(history) != 5 or any(r["steps"] != 25 for r in history):
        raise ValueError("训练轮数或更新步数异常")
    best = max(history, key=lambda r: r["micro"]["f1"])
    c = best["classes"]
    return dict(seed=seed, best_epoch=best["epoch"], person=c["PERSON"]["f1"],
                organization=c["ORGANIZATION"]["f1"], project=c["PROJECT"]["f1"],
                micro=best["micro"]["f1"], macro=best["macro_f1"],
                project_recall=c["PROJECT"]["recall"],
                allocated_MiB=max(r["allocated_MiB"] for r in history),
                reserved_MiB=max(r["reserved_MiB"] for r in history),
                train_seconds=sum(r["train_seconds"] for r in history))


def run_seed(cfg, data, fast, directory):
    directory.mkdir()
    write(directory / "config.json", cfg)
    # fit 每次调用 initialize，后者只加载 09A 的原始 safetensors。
    with TemporaryDirectory(dir=directory) as tmp:
        from pathlib import Path
        history, predictions, elapsed = fit(cfg, data, fast, Path(tmp))
        best = max(history, key=lambda r: r["micro"]["f1"])
        model, saved = load_best(Path(tmp) / "best", require_cuda())
        metrics, again = evaluate(model, data["dev"], saved, cfg["batch_size"])
        if predictions != again or any(best[k] != v for k, v in metrics.items()):
            raise ValueError("临时最佳权重复验失败")
    write(directory / "history.json", history)
    jsonlines(directory / "predictions.jsonl", predictions)
    row = seed_row(cfg["seed"], history)
    write(directory / "metrics.json", dict(**row, fit_seconds=elapsed, metrics=metrics))
    return row


def main():
    cfg = read(ROOT / "configs/ner-baseline.json")
    experiment = read(BASE / "experiment-config.json")
    sides, summary = verified_split()
    if (cfg["seed"] != 42 or any(experiment[k] != v for k, v in cfg.items())
            or summary != experiment["dataset"] or REVISION != experiment["revision"]
            or any(version(k) != v for k, v in experiment["packages"].items())):
        raise ValueError("数据、训练配置或依赖版本偏离原实验")
    torch.use_deterministic_algorithms(True)
    original, result = replay(sides, cfg)
    first = seed_row(42, read(BASE / "training-history.json"))
    if (first["best_epoch"] != read(BASE / "metrics.json")["best_epoch"]
            or first["micro"] != result["C"]["micro"]["f1"]):
        raise ValueError("保存的历史与复验不符")
    fast = tokenizer()
    data, stats = preprocess(fast, sides, cfg["max_length"])
    if stats != experiment["preprocessing"]:
        raise ValueError("编码统计变化")
    OUT.mkdir(exist_ok=False)
    write(OUT / "replay.json", result)
    jsonlines(OUT / "paired-predictions.jsonl", original)
    write(OUT / "protocol.json", dict(revision=REVISION, dataset=summary, config=cfg,
                                      versions=experiment["packages"], seeds=SEEDS))
    rows = [first]
    for seed in SEEDS[1:]:
        gc.collect()
        torch.cuda.empty_cache()
        print("seed", seed, flush=True)
        rows.append(run_seed(dict(cfg, seed=seed), data, fast, OUT / f"seed-{seed}"))
    write(OUT / "seed-results.json", summarize(rows))


if __name__ == "__main__":
    main()
