"""单 GPU 全参数微调与逐轮严格实体评估。"""
import gc
import math
import random
import time
from functools import partial
from itertools import batched

import numpy as np
import torch
from transformers import AutoModelForTokenClassification, get_linear_schedule_with_warmup

from fixtures import IGNORE
from ner_data import collate, decode
from ner_metrics import score
from ner_model import LABEL_OPTIONS, entities, save_best
from runtime import load_model, require_cuda


def initialize(cfg):
    seed = cfg["seed"]
    random.seed(seed)
    np.random.seed(seed)
    torch.manual_seed(seed)
    torch.cuda.manual_seed_all(seed)
    torch.backends.cudnn.benchmark = False
    torch.backends.cudnn.deterministic = True
    torch.use_deterministic_algorithms(True)
    model = load_model(AutoModelForTokenClassification, **LABEL_OPTIONS)
    model.requires_grad_(True)
    optimizer = torch.optim.AdamW(model.parameters(), lr=cfg["learning_rate"],
                                  weight_decay=cfg["weight_decay"])
    scaler = torch.amp.GradScaler("cuda", init_scale=128)
    if not scaler.is_enabled():
        raise RuntimeError("FP16 梯度缩放不可用")
    return model, optimizer, scaler


def groups(loader, steps):
    # 尾组按实际非忽略 token 总数归一化，避免短批或 padding 改变损失权重。
    for chunk in batched(loader, steps):
        count = sum(int((b["labels"] != IGNORE).sum()) for b in chunk)
        if not count:
            raise ValueError("无有效监督标签")
        yield chunk, count


def update(model, optimizer, scaler, chunk, count, max_norm):
    optimizer.zero_grad(set_to_none=True)
    total = 0.0
    for batch in chunk:
        n = int((batch["labels"] != IGNORE).sum())
        with torch.amp.autocast("cuda", dtype=torch.float16):
            loss = model(**{k: v.to(model.device) for k, v in batch.items()}).loss
        if not loss.is_cuda or not torch.isfinite(loss):
            raise RuntimeError("CUDA 训练损失异常")
        total += loss.item() * n
        scaler.scale(loss * (n / count)).backward()
    scaler.unscale_(optimizer)
    torch.nn.utils.clip_grad_norm_(model.parameters(), max_norm, error_if_nonfinite=True)
    scaler.step(optimizer)
    scaler.update()
    return total


def peaks():
    return {"allocated_MiB": round(torch.cuda.max_memory_allocated() / 2**20, 2),
            "reserved_MiB": round(torch.cuda.max_memory_reserved() / 2**20, 2)}


def probe(cfg, train, fast):
    # 用最长训练样本模拟最大张量形状，包含 AdamW 状态分配，不保留预检模型。
    model, optimizer, scaler = initialize(cfg)
    model.train()
    longest = max(train, key=lambda x: len(x.ids))
    b = collate([longest] * cfg["batch_size"], fast.pad_token_id)
    for key, fill in (("input_ids", fast.pad_token_id), ("attention_mask", 0), ("labels", IGNORE)):
        b[key] = torch.nn.functional.pad(b[key], (0, cfg["max_length"] - len(longest.ids)), value=fill)
    torch.cuda.reset_peak_memory_stats()
    chunk, n = next(groups([b] * cfg["gradient_accumulation_steps"], cfg["gradient_accumulation_steps"]))
    update(model, optimizer, scaler, chunk, n, cfg["max_grad_norm"])
    torch.cuda.synchronize()
    return peaks()


def preflight(cfg, train, fast):
    require_cuda()
    failed = []
    for size in (cfg["batch_size"], 4, 2):
        cfg.update(batch_size=size, gradient_accumulation_steps=cfg["effective_batch_size"] // size)
        try:
            measured = probe(cfg, train, fast)
        except torch.cuda.OutOfMemoryError:
            failed.append(size)
            if size == 2:
                raise
        else:
            gc.collect()
            torch.cuda.empty_cache()
            return dict(oom_batches=failed, batch_size=size, **measured)
        gc.collect()
        torch.cuda.empty_cache()


@torch.inference_mode()
def evaluate(model, dev, fast, batch_size):
    model.eval()
    total, count, invalid = 0.0, 0, 0
    truth, pred, records = {}, {}, []
    for chunk in batched(dev, batch_size):
        b = collate(chunk, fast.pad_token_id)
        labels = b.pop("labels").to(model.device)
        # 评分标签不进入预测，解码只使用预测标签和原文偏移。
        logits = model(**{k: v.to(model.device) for k, v in b.items()}).logits
        loss = torch.nn.functional.cross_entropy(logits.flatten(0, 1), labels.flatten(),
                                                 ignore_index=IGNORE, reduction="sum")
        if not torch.isfinite(loss) or not torch.isfinite(logits).all():
            raise RuntimeError("开发集前向传播异常")
        total += loss.item()
        count += int((labels != IGNORE).sum())
        for item, indices in zip(chunk, logits.argmax(-1).tolist(), strict=True):
            spans, bad = decode(indices[:len(item.ids)], item.offsets)
            invalid += bad
            truth[item.uid], pred[item.uid] = item.gold, spans
            records.append(dict(id=item.uid, text=item.text, predicted=entities(item.text, spans),
                                gold=entities(item.text, item.gold), invalid_bio=bad))
    return dict(**score(truth, pred), invalid_bio=invalid, dev_loss=total / count), records


def is_better(f1, previous):
    return previous is None or f1 > previous


def fit(cfg, data, fast, out):
    model, optimizer, scaler = initialize(cfg)
    loader = torch.utils.data.DataLoader(
        data["train"], batch_size=cfg["batch_size"], shuffle=True, num_workers=cfg["num_workers"],
        generator=torch.Generator().manual_seed(cfg["seed"]),
        collate_fn=partial(collate, pad_id=fast.pad_token_id))
    accumulation = cfg["gradient_accumulation_steps"]
    steps = math.ceil(len(loader) / accumulation)
    total_steps = cfg["epochs"] * steps
    scheduler = get_linear_schedule_with_warmup(
        optimizer, math.ceil(total_steps * cfg["warmup_ratio"]), total_steps)
    history, best, predictions = [], None, None
    torch.cuda.synchronize()
    started = time.perf_counter()
    for epoch in range(1, cfg["epochs"] + 1):
        model.train()
        torch.cuda.reset_peak_memory_stats()
        torch.cuda.synchronize()
        begin = time.perf_counter()
        loss_sum, tokens = 0.0, 0
        for chunk, n in groups(loader, accumulation):
            lr = optimizer.param_groups[0]["lr"]
            loss_sum += update(model, optimizer, scaler, chunk, n, cfg["max_grad_norm"])
            tokens += n
            scheduler.step()
        if optimizer.state[model.classifier.weight]["step"].item() != steps * epoch:
            raise RuntimeError("优化步数与计划不符")
        torch.cuda.synchronize()
        duration = time.perf_counter() - begin
        metrics, records = evaluate(model, data["dev"], fast, cfg["batch_size"])
        torch.cuda.synchronize()
        row = dict(epoch=epoch, train_loss=loss_sum / tokens, learning_rate=lr, steps=steps,
                   train_seconds=duration, eval_seconds=time.perf_counter() - begin - duration,
                   **peaks(), **metrics)
        history.append(row)
        f1 = metrics["micro"]["f1"]
        print(epoch, row["train_loss"], row["dev_loss"], f1, flush=True)
        if is_better(f1, best):
            best, predictions = f1, records
            save_best(model, fast, out / "best")
    return history, predictions, time.perf_counter() - started
