"""10B 固定预算训练。每个方法、种子重新加载原始中文 BERT。"""
import gc
import hashlib
import json
import math
import os
import platform
import random
import sys
import time
from importlib.metadata import version
from itertools import batched
from pathlib import Path
from tempfile import TemporaryDirectory

from runtime import ROOT, REVISION, SOURCE, configure, load_model, require_cuda, tokenizer

configure()
os.environ["CUBLAS_WORKSPACE_CONFIG"] = ":4096:8"
sys.path.insert(0, str(ROOT / "src"))
import numpy as np
import torch
from transformers import AutoModelForSequenceClassification, get_linear_schedule_with_warmup

from context_data import extended, OPEN, CLOSE
from context_experiment import OUT, read, verified, write, measure, lines
from context_model import OPTIONS, LABEL_MAP, configure_model, encode, infer, load_saved, padded
from ner_model import save_best
from ner_train import groups, peaks, update


def seed_all(seed):
    random.seed(seed)
    np.random.seed(seed)
    torch.manual_seed(seed)
    torch.cuda.manual_seed_all(seed)
    torch.backends.cudnn.benchmark = False
    torch.backends.cudnn.deterministic = True
    torch.use_deterministic_algorithms(True)


def orders(n, seed, epochs):
    # 与初始化、Dropout 的随机流隔离，三组共享完全相同的逐轮提及排列。
    rng = torch.Generator().manual_seed(seed)
    return [torch.randperm(n, generator=rng).tolist() for _ in range(epochs)]


def train_batches(order, ids, rows, size, pad):
    for indices in batched(order, size):
        batch = padded([ids[i] for i in indices], pad)
        batch["labels"] = torch.tensor([rows[i]["label"] for i in indices])
        yield batch


def fit(out, method, seed, cfg, rows, fast, ids, permutations, best_dir):
    seed_all(seed)
    model = load_model(AutoModelForSequenceClassification, **OPTIONS)
    configure_model(model, fast, method, cfg["max_length"])
    model.requires_grad_(True)
    embedding = model.get_input_embeddings().weight
    markers = fast.convert_tokens_to_ids([OPEN, CLOSE]) if method != "E" else []
    before = embedding[markers].detach().clone()
    grad_ok = [False] * len(markers)
    optimizer = torch.optim.AdamW(model.parameters(), lr=cfg["learning_rate"],
                                  weight_decay=cfg["weight_decay"])
    scaler = torch.amp.GradScaler("cuda", init_scale=128)
    if not scaler.is_enabled():
        raise RuntimeError("CUDA AMP 未启用")
    per_epoch = math.ceil(len(ids) / cfg["effective_batch_size"])
    steps = per_epoch * cfg["epochs"]
    schedule = get_linear_schedule_with_warmup(optimizer, math.ceil(steps*cfg["warmup_ratio"]), steps)
    history, best, chosen = [], None, None
    # resize 可能消耗随机数，重置以免改变后续 Dropout 的起始随机状态。
    seed_all(seed)
    for epoch, order in enumerate(permutations, 1):
        model.train()
        torch.cuda.reset_peak_memory_stats()
        torch.cuda.synchronize()
        start = time.perf_counter()
        batches = train_batches(order, ids, rows["train"], cfg["batch_size"], fast.pad_token_id)
        loss, total = 0., 0
        # 复用 09B 的非忽略标签归一化。此处每条提及仅有一个标签，末组按实际 8 条计算。
        for chunk, n in groups(batches, cfg["gradient_accumulation_steps"]):
            lr = optimizer.param_groups[0]["lr"]
            loss += update(model, optimizer, scaler, chunk, n, cfg["max_grad_norm"])
            total += n
            if markers and not all(grad_ok):
                norms = embedding.grad[markers].norm(dim=1).tolist()
                grad_ok = [ok or (math.isfinite(v) and v > 0) for ok, v in zip(grad_ok, norms)]
            schedule.step()
        torch.cuda.synchronize()
        elapsed = time.perf_counter() - start
        if total != len(ids) or optimizer.state[model.classifier.weight]["step"].item() != per_epoch * epoch:
            raise RuntimeError("提及数量或优化步数异常")
        delta = (embedding[markers].detach() - before).norm(dim=1).tolist()
        if markers and (not all(grad_ok) or not all(math.isfinite(v) and v > 0 for v in delta)):
            raise RuntimeError("新增标记未获得有效梯度或未更新")
        output = infer(model, fast, rows["dev"], cfg["batch_size"])
        metrics = measure(rows["dev"], output)
        record = dict(epoch=epoch, train_loss=loss / total, train_seconds=elapsed, last_lr=lr,
                      marker_gradients=grad_ok, marker_updates=delta, updates=per_epoch,
                      **metrics, **peaks())
        history.append(record)
        if best is None or record["macro_f1"] > best["macro_f1"]:
            best, chosen = record, output
            save_best(model, fast, best_dir)
    write(out / "training-history.json", history)
    return history, best, chosen


def run(directory, method, seed, config, rows, fast, ids, permutations):
    out = directory / method / str(seed)
    out.mkdir(parents=True)
    cfg = config["shared"]
    order_hash = hashlib.sha256(json.dumps(permutations).encode()).hexdigest()
    write(out / "config.json", dict(**config, method=method, seed=seed, vocab=len(fast),
                                    order_sha256=order_hash, initialization="original BERT + new linear head"))
    with TemporaryDirectory(dir=out) as tmp:
        path = out / "best" if seed == 42 else Path(tmp) / "best"
        history, best, chosen = fit(out, method, seed, cfg, rows, fast, ids, permutations, path)
        gc.collect()
        torch.cuda.empty_cache()
        restored, saved = load_saved(path, require_cuda())
        again = infer(restored, saved, rows["dev"], cfg["batch_size"])
        checked = measure(rows["dev"], again)
        if chosen != again or any(best[k] != v for k, v in checked.items()):
            raise RuntimeError(f"{method}/{seed} 重载后输出或指标不一致")
        del restored
    records = [dict(**m, **{k: v for k, v in r.items() if k not in m})
               for m, r in zip(rows["dev"], chosen, strict=True)]
    lines(out / "predictions.jsonl", records)
    lines(out / "errors.jsonl", (r for r in records if r["prediction"] != r["disclosure"]))
    result = dict(method=method, seed=seed, best=best, last=history[-1], reload_verified=True,
                  train_seconds=sum(r["train_seconds"] for r in history),
                  peak_MiB=max(r["allocated_MiB"] for r in history),
                  reserved_MiB=max(r["reserved_MiB"] for r in history))
    write(out / "metrics.json", result)
    print(method, seed, best["epoch"], best["accuracy"]["n"], best["macro_f1"], flush=True)


def suite(config, rows, fast, encoded):
    # 整个预算完成后才发布运行目录。OOM 将整组缩小并从头重算，不混用批量。
    with TemporaryDirectory(dir=OUT.parent) as temp:
        directory = Path(temp) / "experiment"
        directory.mkdir()
        write(directory / "experiment-config.json", config)
        begin = time.perf_counter()
        for seed in config["seeds"]:
            order = orders(len(rows["train"]), seed, config["shared"]["epochs"])
            for method in config["methods"]:
                gc.collect()
                torch.cuda.empty_cache()
                run(directory, method, seed, config, rows, fast[method], encoded[method], order)
        write(directory / "runtime.json", dict(suite_seconds=time.perf_counter()-begin))
        directory.rename(OUT)


def main():
    if OUT.exists():
        raise FileExistsError("10B 已有产物，拒绝覆盖")
    require_cuda()
    config = read(ROOT / "configs/context-10b.json")
    if (config["source"] != SOURCE or config["revision"] != REVISION or config["label2id"] != LABEL_MAP
            or config["methods"] != list("EFG") or config["seeds"] != [42, 123, 2025, 3407, 7777]):
        raise ValueError("模型、标签或实验组不符")
    base = tokenizer()
    fast = {"E": base, "F": extended(base)[0], "G": extended(base)[0]}
    rows, audit = verified(fast["F"])
    print(audit["counts"], flush=True)
    cfg = config["shared"]
    if (cfg["optimizer"] != "AdamW" or cfg["scheduler"] != "linear" or not cfg["fp16"]
            or cfg["truncation"] or not cfg["dynamic_padding"] or cfg["num_workers"] != 0
            or cfg["effective_batch_size"] != 16 or cfg["batch_size"] != 8
            or cfg["gradient_accumulation_steps"] != 2 or cfg["epochs"] != 5):
        raise ValueError("不符合统一训练预算")
    encoded = {k: [encode(fast[k], k, r, cfg["max_length"]) for r in rows["train"]] for k in fast}
    for k in fast:
        for m in rows["dev"]:
            encode(fast[k], k, m, cfg["max_length"])
    config.update(dataset=audit, python=platform.python_version(), cuda=torch.version.cuda,
                  packages={k: version(k) for k in ("torch", "transformers", "tokenizers", "numpy", "safetensors")},
                  deterministic=True, cublas=os.environ["CUBLAS_WORKSPACE_CONFIG"], initial_scale=128,
                  oom_batches=[], loss="equal-weight hard label cross entropy")
    for size in (8, 4, 2):
        cfg.update(batch_size=size, gradient_accumulation_steps=16 // size)
        try:
            suite(config, rows, fast, encoded)
            return
        except torch.cuda.OutOfMemoryError:
            if size == 2:
                raise
            config["oom_batches"].append(size)
        gc.collect()
        torch.cuda.empty_cache()


if __name__ == "__main__":
    main()
