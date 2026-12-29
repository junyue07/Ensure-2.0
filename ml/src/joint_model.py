"""冻结的离线级联。推理只接收正文，不读取数据集或答案。"""
from time import perf_counter

import torch

from runtime import ROOT
from context_model import encode, padded, load_saved
from context_rules import LABELS
from context_data import OPEN, CLOSE
from ner_data import decode, tokenize
from ner_decode import viterbi
from ner_model import entities, load_best

RUNS = ROOT / "runs"
NER = RUNS / "ner-baseline"
CONTEXT = RUNS / "context-10b"
OUT = RUNS / "joint-10c"


def check(text):
    if not isinstance(text, str) or not text.strip() or OPEN in text or CLOSE in text:
        raise ValueError("正文为空或与目标标记冲突")


def forward(model, inputs):
    logits = model(**{k: v.to(model.device) for k, v in inputs.items()}).logits.float()
    if not torch.isfinite(logits).all():
        raise RuntimeError("推理输出非有限值")
    return logits


class Joint:
    def __init__(self, device, methods=("F", "G")):
        self.loading_ms = {}
        self.device = device
        self.ner = self._load("NER", load_best, NER / "best")
        self.context = {}
        for method in methods:
            if method not in ("F", "G"):
                raise ValueError("未知分类方法")
            pair = self._load(method, load_saved, CONTEXT / method / "42/best")
            if pair[0].config.context_method != method:
                raise ValueError("参考模型与方法不符")
            self.context[method] = pair

    def _load(self, name, loader, path):
        start = perf_counter()
        pair = loader(path, self.device)
        if self.device.type == "cuda":
            torch.cuda.synchronize(self.device)
        self.loading_ms[name] = (perf_counter()-start)*1000
        return pair

    @torch.inference_mode()
    def locate(self, texts, decoder, times=None):
        if decoder not in ("raw", "bio") or not texts:
            raise ValueError("解码方式或批次错误")
        times = {} if times is None else times
        start = perf_counter()
        model, fast = self.ner
        for text in texts:
            check(text)
        items = [tokenize(fast, t) for t in texts]
        ids = [item["input_ids"] for item in items]
        if max(map(len, ids)) > min(128, model.config.max_position_embeddings):
            raise ValueError("超过 NER 长度上限，拒绝截断")
        batch = padded(ids, fast.pad_token_id)
        times["ner_tokenize"] = perf_counter()-start
        start = perf_counter()
        # 复制至 CPU 完成同步，计入前向和数据传输时间。
        logits = forward(model, batch).cpu()
        times["ner_forward"] = perf_counter()-start
        start = perf_counter()
        results = []
        for text, item, matrix in zip(texts, items, logits, strict=True):
            offsets = item["offset_mapping"]
            scores = matrix[:len(offsets)]
            labels = (viterbi(scores.tolist(), offsets) if decoder == "bio"
                      else scores.argmax(-1).tolist())
            spans, invalid = decode(labels, offsets)
            results.append(dict(entities=entities(text, spans), invalid_bio=invalid))
        times["decode"] = perf_counter()-start
        return results

    @torch.inference_mode()
    def classify(self, texts, located, method, times=None):
        """按文档号和实体序号回填。相同名称可以有多个互不相同的状态。"""
        if method not in self.context:
            raise ValueError("未加载指定分类器")
        times = {} if times is None else times
        start = perf_counter()
        model, fast = self.context[method]
        output, targets = [], []
        for i, (text, doc) in enumerate(zip(texts, located, strict=True)):
            check(text)
            copied = [dict(e) for e in doc["entities"]]
            output.append(dict(doc, entities=copied))
            for j, e in enumerate(copied):
                if e["type"] == "PROJECT":
                    targets.append((i, j, dict(text=text, target_start=e["start"], target_end=e["end"])))
        times["construct"] = perf_counter()-start
        if not targets:
            return output
        start = perf_counter()
        ids = [encode(fast, method, row, model.config.context_limit) for _, _, row in targets]
        batch = padded(ids, fast.pad_token_id)
        times["context_tokenize"] = perf_counter()-start
        start = perf_counter()
        logits = forward(model, batch)
        guesses = logits.argmax(-1).tolist()
        scores = logits.softmax(-1).tolist()
        times["context_forward"] = perf_counter()-start
        for (i, j, _), guess, probs in zip(targets, guesses, scores, strict=True):
            output[i]["entities"][j].update(disclosure=LABELS[guess], scores=dict(zip(LABELS, probs, strict=True)))
        return output

    def batch(self, texts, decoder, method, times=None):
        return self.classify(texts, self.locate(texts, decoder, times), method, times)

    def predict(self, text, decoder, method):
        return self.batch([text], decoder, method)[0]
