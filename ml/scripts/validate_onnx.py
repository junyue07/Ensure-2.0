"""CPU FP32 形状矩阵、独立模型与原文级联复验。"""
from itertools import batched, product

import torch

from evaluate_joint import (OUT, CONTEXT, Joint, TYPES, classify_score, dev_data, evaluate, projects, records,
                            score, span)
from onnx_bundle import OnnxJoint, INPUTS, OUTPUT, verify, read, write, sha, DEPLOY, SOURCES
from onnx_parity import Comparison, decisions, wrap


def shape_input(fast, kind, size, width):
    # 第一行填满，余行混合不同有效长度。每条上下文都经过实际扩展词表。
    prefix = "" if kind == "ner" else "[E1][MASK][/E1]"
    room = width-2-len(fast.encode(prefix, add_special_tokens=False))
    texts = [prefix+("科研平台公开状态验证"*16)[:room-i % room] for i in range(size)]
    inputs = fast(texts, padding=True, truncation=False, return_tensors="pt")
    if any(inputs[k].shape != (size, width) for k in INPUTS):
        raise ValueError("动态输入形状异常")
    return {k: inputs[k] for k in INPUTS}


def matrix(engines, comparison):
    grid = []
    for kind in SOURCES:
        (model, fast), (runtime, deployed) = [e.ner if kind == "ner" else e.context["G"] for e in engines]
        for n, width in product((1, 2, 4, 8, 16), (8, 16, 32, 64, 128)):
            batch = shape_input(fast, kind, n, width)
            check = shape_input(deployed, kind, n, width)
            if any(not torch.equal(batch[k], check[k]) for k in INPUTS):
                raise ValueError("部署分词不一致")
            a, b = model(**batch).logits, runtime(**check).logits
            if a.shape != ((n, width, 7) if kind == "ner" else (n, 4)):
                raise ValueError("原模型输出形状错误")
            ids = [f"{kind}-{n}x{width}-{i}" for i in range(n)]
            result = comparison.compare("grid_"+kind, a, b, ids)
            grid.append(dict(kind=kind, batch=n, length=width, **result))
    return grid


def run_dev(engines, dev, items, comparison):
    for e in engines:
        wrap(e)
    results = {k: [[], []] for k in ("ner", "context", "joint")}
    ner = [e.ner[0] for e in engines]
    ctx = [e.context["G"][0] for e in engines]
    matching = {}
    for stage, samples in (("ner", dev), ("context", items), ("joint", dev)):
        same = 0
        for chunk in batched(samples, 8):
            for model in ner+ctx:
                model.reset()
            texts = [r["text"] for r in chunk]
            ids = [r["mention_id" if stage == "context" else "id"] for r in chunk]
            if stage == "ner":
                pair = [e.locate(texts, "bio") for e in engines]
                comparison.compare_inputs("dev_ner", ner, ids)
                comparison.compare_tokens([e.ner for e in engines], texts, ids)
            elif stage == "context":
                # 仅独立分类取人工区间，剥离答案及元数据。
                targets = [dict(entities=[dict(type="PROJECT", start=r["target_start"], end=r["target_end"])])
                           for r in chunk]
                pair = [e.classify(texts, targets, "G") for e in engines]
                comparison.compare_inputs("dev_context", ctx, ids)
            else:
                pair = [e.batch(texts, "bio", "G") for e in engines]
                comparison.compare_inputs("joint_ner", ner, ids)
                targets = [f"{uid}:{p['start']}-{p['end']}" for uid, r in zip(ids, pair[0], strict=True)
                           for p in projects(r["entities"])]
                comparison.compare_inputs("joint_context", ctx, targets)
            for uid, a, b in zip(ids, *pair, strict=True):
                if decisions(a) == decisions(b):
                    same += 1
                else:
                    comparison.issues.append(dict(stage=stage, id=uid, torch=a, ort=b))
            for dest, docs in zip(results[stage], pair, strict=True):
                dest.extend(docs)
        matching[stage] = [same, len(samples)]
    return results, matching


def assess(dev, items, outputs, idx):
    truth = {r["id"]: [span(e) for e in r["entities"] if e["type"] in TYPES] for r in dev}
    found = {r["id"]: [span(e) for e in p["entities"]] for r, p in zip(dev, outputs["ner"][idx], strict=True)}
    classification = [p["entities"][0]["disclosure"] for p in outputs["context"][idx]]
    joint = [dict(id=r["id"], gold=r["entities"], pred=p["entities"])
             for r, p in zip(dev, outputs["joint"][idx], strict=True)]
    return dict(ner=score(truth, found), context=classify_score(items, classification)[0], joint=evaluate(joint))


@torch.inference_mode()
def main():
    torch.set_num_threads(6)
    torch.set_num_interop_threads(1)
    manifest = verify()
    for k, directory in SOURCES.items():
        if any(sha(directory / f) != h for f, h in manifest["models"][k]["source"]["best_sha256"].items()):
            raise ValueError("原始参考模型摘要已变化")
    dev, items, _ = dev_data()
    engines = Joint(torch.device("cpu"), ["G"]), OnnxJoint(6)
    comparison = Comparison()
    grid = matrix(engines, comparison)
    outputs, matching = run_dev(engines, dev, items, comparison)
    metrics = {name: assess(dev, items, outputs, i) for i, name in enumerate(("torch", "ort"))}
    previous = records(OUT / "joint-predictions.jsonl")
    saved = records(CONTEXT / "G/42/predictions.jsonl")
    for item, old, doc in zip(items, saved, outputs["context"][0], strict=True):
        if (item["mention_id"] != old["mention_id"]
                or old["prediction"] != doc["entities"][0]["disclosure"]):
            comparison.issues.append(dict(stage="10B", id=item["mention_id"], previous=old["prediction"], current=doc))
    for r, old, new in zip(dev, previous, outputs["joint"][0], strict=True):
        if r["id"] != old["id"] or decisions(new) != decisions(old["outputs"]["F"]):
            comparison.issues.append(dict(stage="10C", id=r["id"], previous=old["outputs"]["F"], current=new))
    replay = read(OUT / "reference.json")["replay"]
    if (metrics["torch"]["ner"]["classes"] != replay["bio"]["classes"]
            or metrics["torch"]["context"]["accuracy"] != replay["G"]["accuracy"]
            or metrics["torch"]["joint"]["joint"] != read(OUT / "joint-metrics.json")["F"]["joint"]
            or metrics["torch"] != metrics["ort"]):
        comparison.issues.append(dict(stage="metrics", cause="严格指标与参考端不同"))
    OUTPUT.mkdir(exist_ok=True)
    write(OUTPUT / "predictions.json", dict(backends=["torch", "ort"], text_ids=[r["id"] for r in dev],
                                             mention_ids=[r["mention_id"] for r in items], outputs=outputs))
    report = dict(**comparison.report(), matching=matching, metrics=metrics, grid=grid,
                  manifest=sha(DEPLOY / "manifest.json"))
    write(OUTPUT / "parity.json", report)
    print(matching, metrics["ort"]["joint"]["joint"], flush=True)
    if comparison.issues:
        raise ValueError("出现差异，请查阅 parity.json")


if __name__ == "__main__":
    main()
