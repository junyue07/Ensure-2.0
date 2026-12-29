"""10C 固定参考权重复验和开发集联合评价。"""
import sys
import hashlib
import json
from collections import Counter
from importlib.metadata import version
from itertools import batched

from runtime import ROOT, configure, require_cuda, REVISION

configure()
sys.path[:0] = [str(ROOT / "src"), str(ROOT.parent / "dataset")]
from joint_model import Joint, OUT, NER, CONTEXT, RUNS
from joint_metrics import span, projects, evaluate, diagnose, simulate
from context_experiment import read, write, lines, INPUT
from context_data import convert
from context_model import infer
from context_metrics import evaluate as classify_score
from ner_data import TYPES, SPLIT
from ner_metrics import score

PAIRED = RUNS / "ner-analysis-09c"


def records(path):
    return list(map(json.loads, path.read_bytes().splitlines()))


def sha(path):
    with path.open("rb") as f:
        return hashlib.file_digest(f, "sha256").hexdigest()


def frozen():
    models = {}
    for name in ("NER", "F", "G"):
        path = NER if name == "NER" else CONTEXT / name / "42"
        config = path / ("experiment-config.json" if name == "NER" else "config.json")
        cfg = read(config)
        if cfg["seed"] != 42 or cfg["revision"] != REVISION or cfg.get("method", name) != name:
            raise ValueError("模型来源不符")
        metrics = read(path / "metrics.json")
        models[name] = dict(epoch=metrics["best_epoch"] if name == "NER" else metrics["best"]["epoch"],
                            training_config_sha256=sha(config),
                            best_sha256={f.name: sha(f) for f in sorted((path / "best").iterdir()) if f.is_file()})
    return dict(seed=42, revision=REVISION, models=models,
                versions={k: version(k) for k in ("transformers", "torch", "tokenizers", "safetensors")})


def dev_data():
    manifest = read(SPLIT / "split-manifest.json")
    cfg = read(CONTEXT / "experiment-config.json")
    hashes = cfg["dataset"]["hashes"]
    if (sha(SPLIT / "dev.jsonl") != hashes["dev.jsonl"]
            or sha(SPLIT / "split-manifest.json") != hashes["split-manifest.json"]
            or sha(INPUT / "context-dev.jsonl") != hashes["context-dev.jsonl"]
            or read(NER / "experiment-config.json")["dataset"]["outputs"]["dev.jsonl"] != hashes["dev.jsonl"]
            or cfg["thresholds"] != read(ROOT / "configs/context-10b.json")["thresholds"]):
        raise ValueError("开发集摘要或预设阈值变化")
    dev = records(SPLIT / "dev.jsonl")
    items = records(INPUT / "context-dev.jsonl")
    expected = [m for r in dev for m in convert(r, "dev", manifest["assignments"][r["id"]])]
    if (len(dev) != 94 or len(items) != 72 or len(set(r["id"] for r in dev)) != len(dev)
            or any(m != dict(e, token_length=m["token_length"]) for m, e in zip(items, expected, strict=True))):
        raise ValueError("原始开发集不一致")
    return dev, items, cfg


def replay_context(engine, items, method, dev):
    path = CONTEXT / method / "42"
    targets = [{k: m[k] for k in ("text", "target_start", "target_end")} for m in items]
    results = infer(*engine.context[method], targets)
    by_doc = {r["id"]: [] for r in dev}
    saved = records(path / "predictions.jsonl")
    for m, p, old in zip(items, results, saved, strict=True):
        if (m["mention_id"] != old["mention_id"] or p["prediction"] != old["prediction"]
                or any(abs(v-old["scores"][s]) > 1e-5 for s, v in p["scores"].items())):
            raise ValueError("10B 复验预测不一致")
        by_doc[m["source_sample_id"]].append(dict(type="PROJECT", start=p["target_start"], end=p["target_end"],
            surface=p["target_surface"], disclosure=p["prediction"], scores=p["scores"]))
    metrics, matrix, risk = classify_score(items, [p["prediction"] for p in results])
    data = dict(**metrics, matrix=matrix, risk=risk)
    best = read(path / "metrics.json")["best"]
    if any(best[k] != v for k, v in data.items()):
        raise ValueError("10B 复验评分不一致")
    return data, [dict(entities=by_doc[r["id"]]) for r in dev]


def replay_ner(engine, dev, mode):
    raw = mode == "raw"
    key = "predicted" if raw else "constrained"
    saved = read(PAIRED / "replay.json")["C" if raw else "D"]
    outputs = [d for chunk in batched(dev, 8) for d in engine.locate([r["text"] for r in chunk], mode)]
    gold, found = {}, {}
    for r, out, old in zip(dev, outputs, records(PAIRED / "paired-predictions.jsonl"), strict=True):
        if r["id"] != old["id"] or out["entities"] != old[key]:
            raise ValueError("09C 配对预测不一致")
        gold[r["id"]] = [span(e) for e in r["entities"] if e["type"] in TYPES]
        found[r["id"]] = [span(e) for e in out["entities"]]
    metrics = dict(**score(gold, found), invalid_bio=sum(d["invalid_bio"] for d in outputs))
    if any(saved[k] != v for k, v in metrics.items()) or (
            raw and any(read(NER / "metrics.json")[k] != v for k, v in metrics.items())):
        raise ValueError("09B 或 09C 复验评分不一致")
    return metrics


def main():
    dev, items, cfg = dev_data()
    experiment = frozen()
    engine = Joint(require_cuda())
    replay, outputs = {}, {}
    for mode in ("raw", "bio"):
        replay[mode] = replay_ner(engine, dev, mode)
    for key, method in zip("AB", "FG"):
        replay[method], outputs[key] = replay_context(engine, items, method, dev)
    # 级联重新从原文运行，独立于 A/B 与历史预测。
    for key, mode, method in zip("CDEF", ("raw", "raw", "bio", "bio"), "FGFG"):
        outputs[key] = [d for chunk in batched(dev, 8)
                        for d in engine.batch([r["text"] for r in chunk], mode, method)]
    OUT.mkdir(exist_ok=True)
    results, diagnostics, rows = {}, [], {}
    for key, docs in outputs.items():
        rows[key] = [dict(id=r["id"], text=r["text"], gold=r["entities"], pred=d["entities"])
                     for r, d in zip(dev, docs, strict=True)]
        result = results[key] = evaluate(rows[key])
        if key in "AB":
            continue
        traces = [dict(group=key, **diagnose(r, ref["entities"]))
                  for r, ref in zip(rows[key], outputs["A" if key in "CE" else "B"], strict=True)]
        result["diagnosis"] = Counter(m["kind"] for t in traces for m in t["mentions"])
        result["spurious"] = sum(len(t["spurious"]) for t in traces)
        if result["diagnosis"].total() != len(items):
            raise ValueError("归因不守恒")
        diagnostics.extend(traces)
    write(OUT / "reference.json", dict(**experiment, replay=replay, loading_ms=engine.loading_ms,
                                     dev_sha256=sha(SPLIT / "dev.jsonl")))
    write(OUT / "joint-metrics.json", results)
    lines(OUT / "joint-predictions.jsonl", (dict(id=r["id"], text=r["text"],
          outputs={k: docs[i] for k, docs in outputs.items()}) for i, r in enumerate(dev)))
    lines(OUT / "error-propagation.jsonl", diagnostics)
    risk = {}
    for mode, key in (("raw", "D"), ("bio", "F")):
        risk[mode] = [simulate(rows[key], p) for p in ("S1", "S2")]
        risk[mode].extend(simulate(rows[key], "S3", t) for t in cfg["thresholds"])
        risk[mode].append(simulate(rows[key], "S4"))
    write(OUT / "masking-risk.json", risk)
    for k, r in results.items():
        print(k, r["joint"], r.get("diagnosis"))


if __name__ == "__main__":
    main()
