"""11A 固定部署契约，清单内所有路径均相对项目或模型目录。"""
import hashlib
import json
from types import SimpleNamespace

import torch
from transformers import AutoTokenizer

from context_rules import LABELS as CONTEXT_LABELS
from fixtures import LABELS as BIO
from joint_model import Joint, NER, CONTEXT, RUNS
from runtime import ROOT

DEPLOY = ROOT.parent / "models"
OUTPUT = RUNS / "onnx-11a"
SOURCES = {"ner": NER / "best", "context": CONTEXT / "G/42/best"}
COMMITS = {"ner": "54f2cf457d76fd7f65042425892ac1c0995906d4",
           "context": "812df8328e36bd96e2fe9ca425ac5b2bc3b6d597"}
LABELS = {"ner": list(BIO), "context": list(CONTEXT_LABELS)}
INPUTS = ("input_ids", "attention_mask", "token_type_ids")
OPSET, LIMIT = 17, 128
TOKEN_FILES = ("tokenizer.json", "tokenizer_config.json", "special_tokens_map.json", "vocab.txt")
CONTRACT = dict(version="11A.1", seed=42, opset=OPSET, max_length=LIMIT,
                git_baseline="7adfad9c38fd167701905d67d34dfef590c75e0f",
                preprocessing="10C.1", postprocessing="10C.1",
                offsets="Unicode code points [start,end), original NER text or rendered context input",
                padding="right, zero token_type_ids, no truncation, length includes CLS and SEP",
                decoding="09C Viterbi sum of logits, ignore empty offsets, I-X follows B-X/I-X only, low ID wins ties",
                context_input="10B G: replace only the selected PROJECT with [E1][MASK][/E1]",
                classification="external softmax and argmax, low ID wins ties")


def read(path):
    return json.loads(path.read_bytes())


def write(path, obj):
    path.write_text(json.dumps(obj, ensure_ascii=False, indent=2, allow_nan=False)+"\n", encoding="utf8")


def sha(path):
    with path.open("rb") as f:
        return hashlib.file_digest(f, "sha256").hexdigest()


def resources(kind):
    return TOKEN_FILES + (("added_tokens.json",) if kind == "context" else ())


def tokenizer_info(fast, kind):
    ids = {"[PAD]": 0, "[UNK]": 100, "[CLS]": 101, "[SEP]": 102, "[MASK]": 103}
    context = kind == "context"
    if context:
        ids.update({"[E1]": 21128, "[/E1]": 21129})
    if (not fast.is_fast or len(fast) != (21130 if context else 21128)
            or any(fast.encode(t, add_special_tokens=False) != [i] or i not in fast.all_special_ids
                   for t, i in ids.items())):
        raise ValueError("分词器大小或特殊 Token 不符")
    return dict(vocab_size=len(fast), special_tokens=ids, embedding=[len(fast), 768])


def tokenizer(path):
    return AutoTokenizer.from_pretrained(path, local_files_only=True, trust_remote_code=False, use_fast=True)


def session(path, threads):
    import onnxruntime as ort
    options = ort.SessionOptions()
    options.intra_op_num_threads = threads
    options.inter_op_num_threads = 1
    options.execution_mode = ort.ExecutionMode.ORT_SEQUENTIAL
    return ort.InferenceSession(str(path), sess_options=options, providers=["CPUExecutionProvider"])


def signature(runtime, kind):
    def describe(args):
        return {a.name: dict(type=a.type, shape=a.shape) for a in args}
    inputs, outputs = describe(runtime.get_inputs()), describe(runtime.get_outputs())
    axes = ["batch_size", "sequence_length"]
    shape = axes + [7] if kind == "ner" else ["batch_size", 4]
    if (runtime.get_providers() != ["CPUExecutionProvider"]
            or inputs != {k: dict(type="tensor(int64)", shape=axes) for k in INPUTS}
            or outputs != {"logits": dict(type="tensor(float)", shape=shape)}):
        raise ValueError(f"实际 ONNX 接口不符 {inputs} {outputs}")
    return dict(inputs=inputs, outputs=outputs)


def check_files(path, kind, item):
    files = item["files"]
    if set(files) != {*resources(kind), "labels.json", "model.onnx"}:
        raise ValueError("部署资源清单不完整")
    for name, digest in files.items():
        file = path / name
        if file.is_symlink() or not file.is_file() or sha(file) != digest:
            raise ValueError(f"{kind}/{name} 缺失或摘要错误")
    if read(path / "labels.json") != LABELS[kind] or item["labels"] != LABELS[kind]:
        raise ValueError("标签顺序异常")


def check_graph(file, expected_embedding):
    import onnx
    graph = onnx.load(file, load_external_data=False)
    if ([(o.domain, o.version) for o in graph.opset_import] != [("", OPSET)]
            or any(t.external_data for t in graph.graph.initializer)
            or any("logits" in n.output and n.op_type == "Softmax" for n in graph.graph.node)):
        raise ValueError("导出格式不符合部署契约")
    embeddings = [list(t.dims) for t in graph.graph.initializer if t.name.endswith("word_embeddings.weight")]
    if embeddings != [expected_embedding]:
        raise ValueError("图内词嵌入形状错误")


def verify(root=DEPLOY):
    import onnx
    manifest = read(root / "manifest.json")
    if manifest["contract"] != CONTRACT or set(manifest["models"]) != set(SOURCES):
        raise ValueError("部署版本或模型集合错误")
    for kind, item in manifest["models"].items():
        path = root / kind
        check_files(path, kind, item)
        expected = item["source"]["best_sha256"]
        if (item["source_commit"] != COMMITS[kind]
                or item["source_path"] != SOURCES[kind].relative_to(ROOT.parent).as_posix()
                or any(expected[k] != item["files"][k] for k in resources(kind))
                or item["tokenizer"] != tokenizer_info(tokenizer(path), kind)
                or item["bytes"] != (path / "model.onnx").stat().st_size):
            raise ValueError("模型或分词器配置错误")
        check_graph(path / "model.onnx", item["tokenizer"]["embedding"])
        onnx.checker.check_model(str(path / "model.onnx"))
        if item["signature"] != signature(session(path / "model.onnx", 1), kind):
            raise ValueError("签名与清单不一致")
    return manifest


class RuntimeModel:
    """只适配前向接口，使两端沿用 10C 的完整编解码和目标回填。"""
    device = torch.device("cpu")
    config = SimpleNamespace(max_position_embeddings=LIMIT, context_limit=LIMIT, context_method="G")

    def __init__(self, path, kind, threads):
        self.runtime = session(path / "model.onnx", threads)
        signature(self.runtime, kind)

    def __call__(self, input_ids, attention_mask, token_type_ids=None):
        if input_ids.ndim != 2 or not 0 < input_ids.size(1) <= LIMIT:
            raise ValueError("非法序列长度")
        if token_type_ids is None:
            token_type_ids = torch.zeros_like(input_ids)
        inputs = dict(input_ids=input_ids.numpy(), attention_mask=attention_mask.numpy(),
                      token_type_ids=token_type_ids.numpy())
        output, = self.runtime.run(["logits"], inputs)
        return SimpleNamespace(logits=torch.from_numpy(output))


class OnnxJoint(Joint):
    def __init__(self, threads=4, root=DEPLOY):
        self.device = torch.device("cpu")
        self.loading_ms = {}

        def load(path, device):
            return RuntimeModel(path, path.name, threads), tokenizer(path)

        self.ner = self._load("NER", load, root / "ner")
        self.context = {"G": self._load("G", load, root / "context")}
