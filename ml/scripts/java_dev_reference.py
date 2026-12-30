"""11B 仅为离线集成测试生成开发集对照，不进入 Java 运行时。"""
from java_fixtures import fixture, torch, verify, wrap, OnnxJoint, ROOT
from evaluate_joint import dev_data, records, OUT, projects
from onnx_parity import decisions
from onnx_bundle import write


@torch.inference_mode()
def main():
    torch.set_num_threads(6)
    torch.set_num_interop_threads(1)
    manifest = verify()
    dev, _, _ = dev_data()
    engine = wrap(OnnxJoint(6))
    cases = []
    for row, prev in zip(dev, records(OUT / "joint-predictions.jsonl"), strict=True):
        text = row["text"]
        # 先完全从原文生成级联结果。之后另做人工边界分类，两种路径绝不混用。
        c = fixture(engine, row["id"], text)
        if prev["id"] != row["id"] or decisions(prev["outputs"]["F"]) != [
                {k: v for k, v in e.items() if k not in ("scores", "utf16_start", "utf16_end")}
                for e in c["entities"]]:
            raise ValueError(f"10C 冻结预测不一致 {row['id']}")
        gold = projects(row["entities"])
        spans = [dict(type="PROJECT", start=e["start"], end=e["end"]) for e in gold]
        engine.context["G"][0].reset()
        predicted = engine.classify([text], [dict(entities=spans)], "G")[0]["entities"]
        c["manual"] = [dict(**p, expected=g["disclosure"]) for p, g in zip(predicted, gold, strict=True)]
        cases.append(c)
    directory = ROOT / "runs/onnx-11b"
    directory.mkdir(exist_ok=True)
    write(directory / "dev-reference.json",
          dict(models={k: v["files"]["model.onnx"] for k, v in manifest["models"].items()}, cases=cases))
    print("开发集篇数", len(cases), "人工边界", sum(len(c["manual"]) for c in cases))


if __name__ == "__main__":
    main()
