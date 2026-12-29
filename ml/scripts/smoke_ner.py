"""只在内存中用四条虚构样本验证 NER 训练，退出即释放权重。"""
import gc
import random
import time
from itertools import cycle

from fixtures import LABELS, LENGTH, examples
from runtime import configure, load_model, model_info, report, require_cuda, tokenizer

SEED = 42
LR = 2e-5
STEPS = 10


def run(fast, batch_size):
    import numpy as np
    import torch
    from transformers import AutoModelForTokenClassification

    device = require_cuda()
    random.seed(SEED)
    np.random.seed(SEED)
    torch.manual_seed(SEED)
    model = load_model(AutoModelForTokenClassification, num_labels=len(LABELS),
                       id2label=dict(enumerate(LABELS)),
                       label2id={label: i for i, label in enumerate(LABELS)})
    model.train()
    optimizer = torch.optim.AdamW(model.parameters(), lr=LR)
    scaler = torch.amp.GradScaler("cuda", init_scale=128)
    if not scaler.is_enabled():
        raise RuntimeError("CUDA 梯度缩放未启用")

    def batches(full):
        dataset = [{k: torch.tensor(v, dtype=torch.long) for k, v in row.items()}
                   for row in examples(fast, full)]
        return torch.utils.data.DataLoader(dataset, batch_size=batch_size, num_workers=0)

    def update(batch, step):
        optimizer.zero_grad(set_to_none=True)
        inputs = {k: v.to(device) for k, v in batch.items()}
        weight = model.classifier.weight
        before = weight.detach().clone()
        with torch.amp.autocast("cuda", dtype=torch.float16):
            output = model(**inputs)
        loss = output.loss
        if loss.device != device or output.logits.dtype != torch.float16 or not torch.isfinite(loss):
            raise RuntimeError("FP16 前向传播异常")
        scaler.scale(loss).backward()
        scaler.unscale_(optimizer)
        # 仅检查全局范数，不裁剪梯度。非有限值直接中止，禁止把跳步计作更新。
        if any(p.grad is None for p in model.parameters() if p.requires_grad):
            raise RuntimeError("存在缺失梯度")
        norm = torch.nn.utils.clip_grad_norm_(model.parameters(), float("inf"), error_if_nonfinite=True)
        if norm.item() <= 0:
            raise RuntimeError("梯度全零")
        scaler.step(optimizer)
        scaler.update()
        if (optimizer.state[weight]["step"].item() != step or torch.equal(weight, before)
                or not torch.isfinite(weight).all()):
            raise RuntimeError("未发生有效的优化器更新")
        return loss.item()

    def peaks():
        return {"allocated_MiB": round(torch.cuda.max_memory_allocated(device) / 2**20, 2),
                "reserved_MiB": round(torch.cuda.max_memory_reserved(device) / 2**20, 2)}

    stream = cycle(batches(False))
    torch.cuda.reset_peak_memory_stats(device)
    torch.cuda.synchronize(device)
    start = time.perf_counter()
    losses = [update(next(stream), i + 1) for i in range(STEPS)]
    torch.cuda.synchronize(device)
    elapsed = time.perf_counter() - start
    metrics = {**model_info(model), "seed": SEED, "batch_size": batch_size,
               "max_length": LENGTH, "lr": LR, "precision": "fp16",
               "steps": STEPS, "losses": losses, "initial_loss": losses[0],
               "final_loss": losses[-1], "mean_step_ms": round(elapsed * 1000 / STEPS, 2),
               "finite_nonzero_gradients": True, "parameters_updated": True, **peaks()}

    # 实际满长的额外一步单独统计，不混入短文本计时和 loss。
    full = next(iter(batches(True)))
    if full["attention_mask"].sum().item() != batch_size * LENGTH:
        raise RuntimeError("满长输入包含 padding")
    torch.cuda.reset_peak_memory_stats(device)
    full_loss = update(full, STEPS + 1)
    torch.cuda.synchronize(device)
    if not all(torch.isfinite(p).all().item() for p in model.parameters()):
        raise RuntimeError("训练后出现非有限参数")
    metrics["full_length_step"] = {"tokens_per_sample": LENGTH, "loss": full_loss, **peaks()}
    return metrics


def main():
    configure()
    import torch

    require_cuda()
    fast = tokenizer()
    failed = []
    for size in (4, 2, 1):
        try:
            metrics = run(fast, size)
        except torch.cuda.OutOfMemoryError:
            failed.append(size)
            print(f"CUDA OOM, batch_size={size}", flush=True)
            if size == 1:
                raise
        else:
            report("smoke", {**metrics, "oom_batches": failed})
            return
        # 离开异常作用域再清理，释放上次尝试引用的模型与优化器状态。
        gc.collect()
        torch.cuda.empty_cache()


if __name__ == "__main__":
    main()
