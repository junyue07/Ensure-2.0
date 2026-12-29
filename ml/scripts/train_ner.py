"""09B 复核、预处理、全参数微调和最佳模型独立复验。"""
import argparse
import gc
import json
import math
import os
import platform
import sys
from importlib.metadata import version
from pathlib import Path

from runtime import ROOT, SOURCE, REVISION, configure, require_cuda, tokenizer

configure()
os.environ["CUBLAS_WORKSPACE_CONFIG"] = ":4096:8"
sys.path.insert(0, str(ROOT / "src"))
import torch
from ner_data import preprocess, verified_split
from ner_model import LABEL_OPTIONS, load_best
from ner_train import fit, preflight, evaluate


def write(path, value):
    path.write_text(json.dumps(value, ensure_ascii=False, allow_nan=False, indent=2) + "\n",
                    encoding="utf-8")


def jsonlines(path, rows):
    with path.open("x", encoding="utf-8") as file:
        for row in rows:
            file.write(json.dumps(row, ensure_ascii=False, allow_nan=False) + "\n")


def report(out, history, result):
    lines = ["# 09B 开发集结果", "", "每轮对全部开发集按 ID、类型和码点区间严格匹配。仅用于开发选模。",
             "", "|轮次|训练 loss|开发 loss|微 F1|训练秒|峰值分配 MiB|",
             "|---|---|---|---|---|---|"]
    for r in history:
        lines.append(f"|{r['epoch']}|{r['train_loss']:.6f}|{r['dev_loss']:.6f}|"
                     f"{r['micro']['f1']:.4%}|{r['train_seconds']:.2f}|{r['allocated_MiB']}|")
    lines += ["", f"最佳轮次 {result['best_epoch']}，保存前后预测与指标一致。",
              "", "|类别|TP|FP|FN|真实数|P|R|F1|", "|---|---|---|---|---|---|---|---|"]
    for kind, m in {**result["classes"], "micro": result["micro"]}.items():
        lines.append(f"|{kind}|{m['tp']}|{m['fp']}|{m['fn']}|{m['support']}|"
                     f"{m['precision']:.4%}|{m['recall']:.4%}|{m['f1']:.4%}|")
    neg = result["negative"]
    lines += ["", f"宏 F1 {result['macro_f1']:.4%}。无目标实体文本误报 "
              f"{neg['false_positive_texts']}/{neg['texts']}，非法 BIO 转移 {result['invalid_bio']} 次。",
              f"训练用时 {result['train_seconds']:.2f} 秒，含评估和保存共 {result['fit_seconds']:.2f} 秒。"]
    (out / "training-report.md").write_text("\n".join(lines) + "\n", encoding="utf-8")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--check-only", action="store_true")
    parser.add_argument("--run", default="ner-baseline")
    args = parser.parse_args()
    if not args.run.isascii() or not args.run.replace("-", "").isalnum():
        parser.error("运行名仅使用英文字母、数字和连字符")
    out = ROOT / "runs" / args.run
    if not args.check_only and out.exists():
        parser.error("已有输出，请保留原目录并指定新运行名")
    cfg = json.loads((ROOT / "configs/ner-baseline.json").read_bytes())
    if (cfg["model"] != SOURCE or cfg["optimizer"] != "AdamW" or cfg["scheduler"] != "linear"
            or not cfg["fp16"] or not cfg["dynamic_padding"] or cfg["num_workers"] != 0
            or cfg["batch_size"] != 8 or cfg["gradient_accumulation_steps"] != 2
            or cfg["effective_batch_size"] != 16 or cfg["seed"] != 42):
        raise ValueError("与固定基线配置不符")
    sides, summary = verified_split()
    fast = tokenizer()
    data, stats = preprocess(fast, sides, cfg["max_length"])
    print("BIO", stats, flush=True)
    if args.check_only:
        return
    cfg["max_length"] = stats["max_length"]
    memory = preflight(cfg, data["train"], fast)
    print("GPU", memory, flush=True)
    deps = {line.split("==")[0]: version(line.split("==")[0])
            for line in (ROOT / "requirements.txt").read_text().splitlines() if "==" in line}
    out.mkdir(parents=True, exist_ok=False)
    steps = math.ceil(len(data["train"]) / cfg["effective_batch_size"]) * cfg["epochs"]
    write(out / "experiment-config.json", dict(
        **cfg, revision=REVISION, python=platform.python_version(), packages=deps, cuda=torch.version.cuda,
        cudnn=torch.backends.cudnn.version(), deterministic=torch.are_deterministic_algorithms_enabled(),
        cudnn_benchmark=torch.backends.cudnn.benchmark, cudnn_deterministic=torch.backends.cudnn.deterministic,
        cublas=os.environ["CUBLAS_WORKSPACE_CONFIG"], seeds=["python", "numpy", "torch", "cuda", "loader"],
        total_steps=steps, warmup_steps=math.ceil(steps * cfg["warmup_ratio"]), scaler_init=128,
        preflight=memory, dataset=summary, preprocessing=stats, labels=LABEL_OPTIONS["label2id"]))
    history, original, duration = fit(cfg, data, fast, out)
    write(out / "training-history.json", history)
    best = max(history, key=lambda r: r["micro"]["f1"])
    gc.collect()
    torch.cuda.empty_cache()
    model, saved = load_best(out / "best", require_cuda())
    # 重读保存的分词器与权重，不复用旧的 input_ids。
    dev = preprocess(saved, {"dev": sides["dev"]}, cfg["max_length"])[0]["dev"]
    metrics, records = evaluate(model, dev, saved, cfg["batch_size"])
    if original != records or any(best[k] != v for k, v in metrics.items()):
        raise RuntimeError("重载后开发集结果不一致")
    result = dict(**metrics, best_epoch=best["epoch"], reload_verified=True, fit_seconds=duration,
                  train_seconds=sum(r["train_seconds"] for r in history),
                  peak_allocated_MiB=max(r["allocated_MiB"] for r in history),
                  peak_reserved_MiB=max(r["reserved_MiB"] for r in history))
    write(out / "metrics.json", result)
    jsonlines(out / "predictions.jsonl", records)
    jsonlines(out / "errors.jsonl", (r for r in records if r["predicted"] != r["gold"]))
    report(out, history, result)
    print(json.dumps(result, ensure_ascii=False))


if __name__ == "__main__":
    main()
