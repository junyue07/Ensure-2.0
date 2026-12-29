"""固定预热和观测次数，重复循环同一组开发正文，仅用于本地性能测量。"""
import json
import math
import sys
from collections import defaultdict
from statistics import mean
from time import perf_counter

from runtime import ROOT, configure, require_cuda

configure()
sys.path.insert(0, str(ROOT / "src"))
import torch
from joint_model import Joint, OUT
from ner_data import SPLIT


def summary(seconds):
    values = sorted(s*1000 for s in seconds)
    return dict(mean=mean(values), **{f"p{p}": values[math.ceil(len(values)*p/100)-1] for p in (50, 95, 99)})


def measure(engine, pool, count, size, mode, rounds):
    gpu = engine.device.type == "cuda"
    series = defaultdict(list)
    for i in range(-10, rounds):
        pairs = [pool[(i*size+j) % len(pool)] for j in range(size)]
        texts, located = zip(*pairs)
        if gpu:
            torch.cuda.synchronize()
            if i == 0:
                torch.cuda.reset_peak_memory_stats()
        times = {}
        start = perf_counter()
        if mode == "joint":
            output = engine.batch(texts, "bio", "G", times)
        elif mode == "ner":
            output = engine.locate(texts, "bio", times)
        else:
            output = engine.classify(texts, located, "G", times)
        if gpu:
            torch.cuda.synchronize()
        times["total"] = perf_counter()-start
        if any(sum(e["type"] == "PROJECT" for e in d["entities"]) != count for d in output):
            raise ValueError("分桶数量变化")
        if i >= 0:
            for k, v in times.items():
                series[k].append(v)
    return dict(mode=mode, projects=count, pool=len(pool), batch=size, targets=count*size,
                rounds=rounds, warmup=10, texts_per_s=size/mean(series["total"]),
                peak_MiB=torch.cuda.max_memory_allocated()/2**20 if gpu else None,
                reserved_MiB=torch.cuda.max_memory_reserved()/2**20 if gpu else None,
                batch_ms={k: summary(v) for k, v in series.items()})


@torch.inference_mode()
def run(device):
    engine = Joint(device, ["G"])
    pool = defaultdict(list)
    for line in (SPLIT / "dev.jsonl").read_bytes().splitlines():
        text = json.loads(line)["text"]
        located = engine.locate([text], "bio")[0]
        count = sum(e["type"] == "PROJECT" for e in located["entities"])
        pool[count].append((text, located))
    rows = []
    gpu = device.type == "cuda"
    for size in ([1, 4, 8, 16] if gpu else [1]):
        for count in (0, 1, 2):
            for mode in ("ner", "context", "joint"):
                if not count and mode == "context":
                    continue
                row = measure(engine, pool[count], count, size, mode, 500 if gpu else 300)
                rows.append(row)
                print(device, size, count, mode, round(row["texts_per_s"], 2), flush=True)
    return dict(device=torch.cuda.get_device_name() if gpu else "cpu", loading_ms=engine.loading_ms,
                threads=torch.get_num_threads(), decoder="bio", classifier="G", dtype="float32", rows=rows)


if __name__ == "__main__":
    OUT.mkdir(exist_ok=True)
    result = {"gpu": run(require_cuda())}
    torch.set_num_threads(4)
    result["cpu"] = run(torch.device("cpu"))
    (OUT / "inference-benchmark.json").write_text(json.dumps(result, indent=2), encoding="utf8")
