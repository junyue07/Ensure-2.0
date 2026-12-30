"""11A 在独立子进程中顺序测量两个 CPU 后端，使用相同的短文本和线程预算。"""
import ctypes
import subprocess
import sys
from collections import defaultdict
from time import perf_counter

from benchmark_joint import torch, Joint, summary
from onnx_bundle import OnnxJoint, OUTPUT, SOURCES, DEPLOY, read, write, sha

THREADS = 6
WARMUP, REPEATS = 8, 100
TEXTS = ("今日会议议程调整，周五再讨论。", "星河计划已于上周向社会公开。", "星河计划已公开，云帆工程未公开。")


def working_set():
    """Windows PROCESS_MEMORY_COUNTERS，当前与进程启动以来的峰值工作集。"""
    class Counters(ctypes.Structure):
        _fields_ = [("cb", ctypes.c_uint32), ("faults", ctypes.c_uint32),
                    ("peak", ctypes.c_size_t), ("current", ctypes.c_size_t),
                    ("rest", ctypes.c_size_t * 6)]
    data = Counters()
    data.cb = ctypes.sizeof(data)
    if not ctypes.windll.psapi.GetProcessMemoryInfo(ctypes.c_void_p(-1), ctypes.byref(data), data.cb):
        raise ctypes.WinError()
    return dict(current_MiB=data.current/2**20, peak_MiB=data.peak/2**20)


def measure(engine, size, count, mode, located):
    series = defaultdict(list)
    texts = [TEXTS[count]] * size
    spans = [located] * size
    for i in range(-WARMUP, REPEATS):
        timing = {}
        start = perf_counter()
        if mode == "joint":
            output = engine.batch(texts, "bio", "G", timing)
        elif mode == "context":
            output = engine.classify(texts, spans, "G", timing)
        else:
            output = engine.locate(texts, "bio", timing)
        timing["total"] = perf_counter()-start
        if any(sum(e["type"] == "PROJECT" for e in doc["entities"]) != count for doc in output):
            raise ValueError("场景项目数不符")
        if i >= 0:
            for key, value in timing.items():
                series[key].append(value)
    return dict(batch=size, projects=count, mode=mode, batch_ms={k: summary(v) for k, v in series.items()},
                texts_per_second=size*REPEATS/sum(series["total"]), memory=working_set())


@torch.inference_mode()
def run(backend):
    torch.set_num_threads(THREADS)
    torch.set_num_interop_threads(1)
    before = working_set()
    is_ort = backend == "ort"
    engine = OnnxJoint(THREADS) if is_ort else Joint(torch.device("cpu"), ["G"])
    after = working_set()
    files = {k: DEPLOY / k / "model.onnx" if is_ort else v / "model.safetensors" for k, v in SOURCES.items()}
    result = dict(backend=backend, intra_op=THREADS, inter_op=1, execution="ORT_SEQUENTIAL" if is_ort else "eager",
                  provider="CPUExecutionProvider" if is_ort else "cpu", dtype="float32", warmup=WARMUP,
                  repeats=REPEATS, loading_ms=engine.loading_ms, bytes={k: v.stat().st_size for k, v in files.items()},
                  manifest=sha(DEPLOY / "manifest.json"), before=before, loaded=after,
                  memory_method="Windows GetProcessMemoryInfo WorkingSetSize / PeakWorkingSetSize",
                  texts=TEXTS, lengths=[len(engine.ner[1].encode(t)) for t in TEXTS], rows=[])
    located = engine.locate(TEXTS, "bio")
    OUTPUT.mkdir(exist_ok=True)
    for size in (1, 4, 8, 16):
        for count in range(3):
            for mode in ("ner", "context", "joint"):
                if count == 0 and mode == "context":
                    continue
                row = measure(engine, size, count, mode, located[count])
                result["rows"].append(row)
                write(OUTPUT / (backend+"-cpu.json"), result)
                print(backend, size, count, mode, round(row["texts_per_second"], 2), flush=True)


def report():
    """中断后可单独重测一个后端。只汇总模型、输入与计时口径一致的完整实验。"""
    data = {k: read(OUTPUT / (k+"-cpu.json")) for k in ("torch", "ort")}
    expected = [(size, count, mode) for size in (1, 4, 8, 16) for count in range(3)
                for mode in ("ner", "context", "joint") if count or mode != "context"]
    settings = dict(intra_op=THREADS, inter_op=1, dtype="float32", warmup=WARMUP, repeats=REPEATS,
                    texts=list(TEXTS), manifest=sha(DEPLOY / "manifest.json"))
    lines = ["# 11A CPU 推理测量", "",
             "固定短文本重复填满一批。单位为每批毫秒和每秒文本数，延迟按最近秩计算。"
             "独立分类使用 NER 预先得到的目标，双项目一次送入两倍目标，无项目跳过分类。"
             "分词均值含补齐及目标标记。Windows 工作集峰值包含解释器、依赖、模型与运行时。", ""]
    for name, d in data.items():
        if (d["backend"] != name or any(d[k] != v for k, v in settings.items())
                or [(r["batch"], r["projects"], r["mode"]) for r in d["rows"]] != expected
                or d["lengths"] != data["torch"]["lengths"]):
            raise ValueError("性能文件不完整或实验口径不同")
        peak = max(r["memory"]["peak_MiB"] for r in d["rows"])
        lines += [f"## {name}", "",
                  f"模型与分词器加载耗时 NER {d['loading_ms']['NER']:.2f} ms，G {d['loading_ms']['G']:.2f} ms。"
                  f"加载前工作集 {d['before']['current_MiB']:.2f} MiB，加载后 {d['loaded']['current_MiB']:.2f} MiB，"
                  f"峰值 {peak:.2f} MiB。每组预热 {WARMUP} 次，实测 {REPEATS} 次。", "",
                  "|批量|项目/篇|流程|分词均值|P50|P95|P99|篇/秒|",
                  "|---:|---:|---|---:|---:|---:|---:|---:|"]
        for r in d["rows"]:
            times = r["batch_ms"]
            tok = sum(t["mean"] for k, t in times.items() if k.endswith("_tokenize"))
            total = times["total"]
            lines.append(f"|{r['batch']}|{r['projects']}|{r['mode']}|{tok:.3f}|{total['p50']:.2f}|"
                         f"{total['p95']:.2f}|{total['p99']:.2f}|{r['texts_per_second']:.2f}|")
        lines.append("")
    write(OUTPUT / "benchmark.json", data)
    (OUTPUT / "benchmark.md").write_text("\n".join(lines), encoding="utf8")


if __name__ == "__main__":
    import argparse
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("action", choices=("all", "torch", "ort", "report"), nargs="?", default="all")
    action = parser.parse_args().action
    if action in ("torch", "ort"):
        run(action)
    else:
        if action == "all":
            for name in ("torch", "ort"):
                subprocess.run([sys.executable, "-B", "-X", "utf8", __file__, name], check=True)
        report()
