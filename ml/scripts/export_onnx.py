"""冻结 09B NER 和 10B G。先在临时目录校验，通过后发布，拒绝覆盖。"""
import argparse
import shutil
import sys
from importlib.metadata import version
from pathlib import Path
from tempfile import TemporaryDirectory

from runtime import ROOT, configure

configure()
sys.path.insert(0, str(ROOT / "src"))
import torch
from context_model import load_saved
from ner_model import load_best
from joint_model import OUT
from onnx_bundle import (DEPLOY, SOURCES, COMMITS, INPUTS, LABELS, CONTRACT, OPSET, read, write, sha,
                         resources, tokenizer_info, signature, session, verify, check_graph)


class Logits(torch.nn.Module):
    def __init__(self, model):
        super().__init__()
        self.model = model

    def forward(self, input_ids, attention_mask, token_type_ids):
        return self.model(input_ids=input_ids, attention_mask=attention_mask,
                          token_type_ids=token_type_ids).logits


def export(model, example, kind, file):
    axes = {0: "batch_size", 1: "sequence_length"}
    dynamic = {name: axes for name in INPUTS}
    dynamic["logits"] = axes if kind == "ner" else {0: "batch_size"}
    torch.onnx.export(Logits(model.cpu().float()).eval(), tuple(example[k] for k in INPUTS), str(file),
                      input_names=list(INPUTS), output_names=["logits"], dynamic_axes=dynamic,
                      opset_version=OPSET, dynamo=False, external_data=False)
    check_graph(file, list(model.get_input_embeddings().weight.shape))


def build(root, kind, frozen):
    source, path = SOURCES[kind], root / kind
    path.mkdir()
    ner = kind == "ner"
    ref = frozen["models"]["NER" if ner else "G"]
    if frozen["seed"] != 42 or any(sha(source / k) != v for k, v in ref["best_sha256"].items()):
        raise ValueError("与 10C 参考模型不符")
    model, fast = (load_best if ner else load_saved)(source, torch.device("cpu"))
    info = tokenizer_info(fast, kind)
    if (list(model.get_input_embeddings().weight.shape) != info["embedding"]
            or not ner and model.config.context_method != "G"):
        raise ValueError("模型与分词器不符")
    for name in resources(kind):
        shutil.copyfile(source / name, path / name)
    write(path / "labels.json", LABELS[kind])
    sample = "云岸计划尚未公开。" if ner else "[E1][MASK][/E1]尚未公开。"
    example = fast([sample, sample+"请核实。"], padding=True, return_tensors="pt")
    file = path / "model.onnx"
    export(model, example, kind, file)
    del model
    item = dict(experiment="09B" if ner else "10B-G", source_commit=COMMITS[kind],
                source_path=source.relative_to(ROOT.parent).as_posix(), source=ref,
                tokenizer=info, labels=LABELS[kind], signature=signature(session(file, 1), kind),
                bytes=file.stat().st_size, files={f.name: sha(f) for f in sorted(path.iterdir())})
    print(kind, item["bytes"], item["signature"], flush=True)
    return item


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--check", action="store_true")
    args = parser.parse_args()
    torch.set_num_threads(4)
    if args.check:
        verify()
    else:
        if DEPLOY.exists():
            raise FileExistsError("部署目录已存在，使用 --check 复核")
        frozen = read(OUT / "reference.json")
        with TemporaryDirectory(dir=ROOT / "runs") as temp:
            root = Path(temp) / "models"
            root.mkdir()
            models = {k: build(root, k, frozen) for k in SOURCES}
            versions = {k: version(k) for k in ("onnx", "onnxruntime", "torch", "transformers", "tokenizers")}
            write(root / "manifest.json", dict(contract=CONTRACT, models=models, versions=versions,
                                                pretrained_revision=frozen["revision"]))
            verify(root)
            root.rename(DEPLOY)
    print("部署资源检查通过")


if __name__ == "__main__":
    main()
