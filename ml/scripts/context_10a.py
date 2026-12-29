"""生成本地 10A 数据和固定规则诊断，无模型训练。"""
import hashlib
import json
import shutil
import sys

from runtime import ROOT, REVISION, SOURCE, configure

configure()
sys.path.insert(0, str(ROOT / "src"))
import context_rules as rules
from context_data import distribution, extended, lengths, load, token_length
from context_bias import analyze
from context_metrics import ceiling, evaluate
from ner_data import DATASET, SPLIT

OUT = ROOT / "runs/context-analysis-10a"


def write(name, value):
    (OUT / name).write_text(json.dumps(value, indent=2, ensure_ascii=False, allow_nan=False) + "\n",
                            encoding="utf-8")


def build():
    sides, inputs = load()
    source = {r["id"]: r for r in map(json.loads, (SPLIT / "train.jsonl").read_bytes().splitlines())}
    families = {}
    for batch in ("batch-01", "batch-02"):
        for row in map(json.loads, (DATASET / batch / "metadata.jsonl").read_bytes().splitlines()):
            if row["id"] in source:
                families[row["id"]] = row["family"]
    bias = analyze(sides["train"], source, families)
    common = rules.majority(sides["train"])
    fast, vocab = extended()
    dist = dict(inputs=inputs, label2id=dict(zip(rules.LABELS, range(4))),
                tokenizer=dict(source=SOURCE, revision=REVISION, **vocab))
    for side, items in sides.items():
        for item in items:
            item["token_length"] = token_length(fast, item)
        dist[side] = distribution(items)
    dist["token_length"] = lengths(m["token_length"] for v in sides.values() for m in v)
    dist["shared_names"] = sorted(dist["train"]["names"].keys() & dist["dev"]["names"].keys())

    dev = sides["dev"]
    guesses = [rules.predict(m["text"], m["target_start"], m["target_end"], common) for m in dev]
    baseline = dict(majority=common, sentence_ceiling=ceiling(dev),
                    rules_sha256=hashlib.sha256((ROOT / "src/context_rules.py").read_bytes()).hexdigest())
    matrices, risk = {}, {}
    for key in "ABCD":
        baseline[key], matrices[key], risk[key] = evaluate(dev, [r[key] for r in guesses])
    OUT.mkdir(parents=True, exist_ok=True)
    for side, items in sides.items():
        with (OUT / f"context-{side}.jsonl").open("w", encoding="utf-8", newline="\n") as file:
            for m in items:
                file.write(json.dumps(m, ensure_ascii=False) + "\n")
    write("distribution.json", dist)
    write("bias-report.json", bias)
    write("rule-baselines.json", baseline)
    write("confusion-matrices.json", matrices)
    write("risk-analysis.json", risk)
    write("rule-predictions.json", {m["mention_id"]: r for m, r in zip(dev, guesses, strict=True)})
    shutil.copyfile(ROOT / "context-plan.md", OUT / "experiment-plan.md")
    shutil.copyfile(ROOT / "configs/context-10b.json", OUT / "context-10b.json")
    return dist, bias, baseline, matrices, risk


if __name__ == "__main__":
    build()
