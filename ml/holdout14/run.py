"""14B 一次性正式运行与只读重放。固定目录，禁止传入另一份测试集。"""
import argparse
from datetime import datetime, timezone
from importlib.metadata import version
from pathlib import Path
import subprocess
import sys

HERE = Path(__file__).resolve().parent
ML = HERE.parent
sys.path[:0] = [str(ML / "scripts"), str(ML / "src"), str(ML.parent / "dataset")]
from runtime import configure
configure()
from holdout_lock import encode, immutable, lines, read, require, sha
from seal14 import SEALED, BASE
from metrics import join, score, recount
from report import artifacts

OUT = ML / "runs/holdout-14b"
FILES = ("predictions.jsonl", "oracle.jsonl")
SEAL = "491eb70277f521c9e6442cf2cad23fd77bdf84697207e61ee7c14bdeb140cd79"


def gate():
    # 让独立进程完成原件和金标校验，推理器只消费核验后的输入。
    subprocess.run([sys.executable, "-B", "-X", "utf8", str(ML.parent / "dataset/seal14.py"),
                    "verify", "--sha256", SEAL], check=True)
    require(sha(SEALED / "manifest.json") == SEAL, "封存摘要不同")
    return read(SEALED / "manifest.json")


def consume(name, manifest):
    path = SEALED / name
    require(sha(path) == manifest["outputs"][name], "封存文件不符 " + name)
    return lines(path)


def write_rows(path, rows):
    # 逐行落盘，保留中断边界。已有目录和已有文件均不覆盖。
    with path.open("xb") as f:
        for row in rows:
            f.write(encode(row))
            f.flush()


def infer(engine, manifest, out):
    from predict import predict, oracle
    inputs = consume("inputs.jsonl", manifest)
    require(len(inputs) == manifest["text_count"] == len({r["id"] for r in inputs})
            and all(set(r) == {"id", "text"} for r in inputs), "预测输入字段或 ID 不符")
    write_rows(out / FILES[0], predict(engine, inputs))
    targets = consume("targets.jsonl", manifest)
    require(all(set(t) == {"id", "intervals"} for t in targets), "人工边界对照含多余字段")
    write_rows(out / FILES[1], oracle(engine, inputs, targets))


def stamp():
    return datetime.now(timezone.utc).isoformat()


def first_run(manifest):
    import torch
    import onnx_bundle
    require(not OUT.exists(), "已有记录，禁止再次推理，请使用 replay")
    torch.set_num_threads(6)
    torch.set_num_interop_threads(1)
    deployment = onnx_bundle.verify()
    require(deployment["contract"] == manifest["contract"], "部署版本不一致")
    info = dict(seal=SEAL, base=BASE, started=stamp(), backend="ONNX Runtime CPU FP32",
                intra=6, inter=1, batch=8, dependencies={k: version(k) for k in
                ("onnxruntime", "torch", "tokenizers", "transformers", "onnx")},
                scripts={p.name: sha(p) for p in HERE.glob("*.py")})
    OUT.mkdir(exist_ok=False)
    immutable(OUT / "started.json", encode(info))
    try:
        infer(onnx_bundle.OnnxJoint(6), manifest, OUT)
        immutable(OUT / "completed.json", encode(dict(start=sha(OUT / "started.json"), finished=stamp(),
                  outputs={name: sha(OUT / name) for name in FILES})))
    except BaseException as exc:
        immutable(OUT / "interruption.json", encode(dict(error=type(exc).__name__, time=stamp())))
        raise


def evaluate(manifest, out):
    require((out / "completed.json").is_file() and not (out / "interruption.json").exists(),
            "无完整首轮结果，禁止计分和自动重跑")
    start = read(out / "started.json")
    end = read(out / "completed.json")
    require(start["seal"] == SEAL and end["start"] == sha(out / "started.json") and
            end["outputs"] == {k: sha(out / k) for k in FILES}, "运行记录或预测摘要不符")
    # 只有预测和运行清单全部固化后，评分程序才能读取真值。
    inputs = consume("inputs.jsonl", manifest)
    gold = consume("gold.jsonl", manifest)
    rows = join(inputs, gold, *(lines(out / name) for name in FILES))
    result = score(rows)
    recount(join(inputs, gold, *(lines(out / name) for name in FILES)), result)
    types = manifest["distribution"]["types"]
    for method in ("raw", "bio"):
        scores = result["ner"][method]["scores"]
        require(all(scores[t]["support"] == n for t, n in types.items())
                and scores["micro"]["support"] == sum(types.values()), "NER 分母不符")
        joint = result["joint"][method]
        require(joint["tp"] + joint["fn"] == types["PROJECT"], "联合分母不符")
    require(result["context"]["accuracy"]["d"] == types["PROJECT"], "分类分母不符")
    result.update(seal=SEAL, predictions=end["outputs"], no_output=0, exceptions=0)
    return result, rows


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("action", choices=("run", "report", "replay"))
    args = parser.parse_args()
    manifest = gate()
    if args.action == "run":
        first_run(manifest)
    result, rows = evaluate(manifest, OUT)
    history = read(ML / "runs/onnx-11a/parity.json")
    reference = history["metrics"]["ort"] if history["manifest"] == sha(ML.parent / "models/manifest.json") else None
    for name, blob in artifacts(result, rows, manifest, reference).items():
        if args.action == "replay":
            require((OUT / name).read_bytes() == blob, "重放差异 " + name)
        else:
            immutable(OUT / name, blob)
    print("预测校验及两套计数一致", result["texts"], "篇", "只读复算" if args.action == "replay" else "报告已生成")


if __name__ == "__main__":
    main()
