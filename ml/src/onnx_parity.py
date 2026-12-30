"""逐批验证数值与离散决策。原始模型是相对误差的参考端。"""
from collections import defaultdict

import numpy as np
import torch

from ner_decode import viterbi

ATOL = RTOL = 1e-4


class Capture:
    """透明记录 10C 实际送入模型的输入与原始 logits，支持两套独立级联。"""
    def __init__(self, model):
        self.model = model
        self.device, self.config = model.device, model.config
        self.reset()

    def reset(self):
        self.inputs = self.logits = None

    def __call__(self, **inputs):
        if self.inputs is not None:
            raise ValueError("重复前向")
        self.inputs = inputs
        result = self.model(**inputs)
        self.logits = result.logits
        return result


def wrap(engine):
    ner, fast = engine.ner
    ctx, other = engine.context["G"]
    engine.ner, engine.context["G"] = (Capture(ner), fast), (Capture(ctx), other)
    return engine


def stats(expected, actual):
    if expected.shape != actual.shape or expected.dtype != torch.float32 or actual.dtype != torch.float32:
        raise ValueError("输出形状或精度错误")
    a, b = (v.detach().cpu().numpy().astype(np.float64) for v in (expected, actual))
    with np.errstate(invalid="ignore"):
        errors = np.abs(a-b)
    finite = np.isfinite(errors)
    absolute = errors[finite]
    relative = absolute/np.maximum(np.abs(a[finite]), 1e-12)
    peak = None
    if relative.size:
        i = relative.argmax()
        peak = dict(reference=float(a[finite][i]), actual=float(b[finite][i]), absolute=float(absolute[i]))
    matched = a.argmax(-1) == b.argmax(-1)
    return dict(values=a.size, max_abs=float(absolute.max(initial=0)), sum_abs=float(absolute.sum()),
                max_rel=float(relative.max(initial=0)), sum_rel=float(relative.sum()), peak_relative=peak,
                nan=sum(int(np.isnan(v).sum()) for v in (a, b)),
                inf=sum(int(np.isinf(v).sum()) for v in (a, b)),
                outside=int((~finite | ~np.isclose(b, a, atol=ATOL, rtol=RTOL)).sum()),
                argmax_equal=int(matched.sum()), argmax_total=matched.size)


def merge(rows):
    result = {k: sum(r[k] for r in rows) for k in ("values", "nan", "inf", "outside", "argmax_equal", "argmax_total")}
    for k in ("abs", "rel"):
        result["max_"+k] = max(r["max_"+k] for r in rows)
        result["mean_"+k] = sum(r["sum_"+k] for r in rows)/result["values"]
    result["argmax_rate"] = result["argmax_equal"]/result["argmax_total"]
    result["peak_relative"] = max(rows, key=lambda r: r["max_rel"])["peak_relative"]
    return result


def decisions(doc):
    # 保留原文、类型、两个端点和状态。浮点分数单独检查。
    return [{k: v for k, v in e.items() if k != "scores"} for e in doc["entities"]]


class Comparison:
    def __init__(self):
        self.series = defaultdict(list)
        self.issues = []
        self.tokens = self.paths = self.token_hits = self.path_hits = 0

    def compare(self, name, a, b, ids):
        result = stats(a, b)
        self.series[name].append(result)
        if result["outside"] or result["argmax_total"] != result["argmax_equal"]:
            close = torch.isfinite(a) & torch.isfinite(b) & torch.isclose(a, b, atol=ATOL, rtol=RTOL)
            mask = ~close.all(-1) | (a.argmax(-1) != b.argmax(-1))
            for pos in mask.nonzero().tolist():
                self.issues.append(dict(stage=name, id=ids[pos[0]], position=pos,
                                        torch=str(a[tuple(pos)].tolist()), ort=str(b[tuple(pos)].tolist())))
        return result

    def compare_inputs(self, name, pair, ids):
        a, b = pair
        if a.inputs is None and b.inputs is None:
            return
        if (a.inputs is None or b.inputs is None or a.inputs.keys() != b.inputs.keys()
                or any(v.dtype != b.inputs[k].dtype or not torch.equal(v, b.inputs[k]) for k, v in a.inputs.items())):
            self.issues.append(dict(stage=name, ids=ids, cause="输入张量不同"))
            return
        self.compare(name, a.logits, b.logits, ids)
        if name.endswith("context"):
            self.compare(name+"_scores", a.logits.softmax(-1), b.logits.softmax(-1), ids)

    def compare_tokens(self, pair, texts, ids):
        for i, (text, uid) in enumerate(zip(texts, ids, strict=True)):
            values = []
            for capture, fast in pair:
                encoded = fast(text, return_offsets_mapping=True, truncation=False)
                offsets = encoded["offset_mapping"]
                logits = capture.logits[i, :len(offsets)]
                raw = logits.argmax(-1).tolist()
                path = viterbi(logits.tolist(), offsets)
                values.append((offsets, raw, path))
            if values[0] != values[1]:
                self.issues.append(dict(stage="tokens", id=uid, torch=values[0], ort=values[1]))
            offsets, raw, path = values[0]
            for j, (a, b) in enumerate(offsets):
                if a != b:
                    self.tokens += 1
                    if j < len(values[1][0]) and values[1][0][j] == (a, b):
                        self.token_hits += raw[j] == values[1][1][j]
                        self.path_hits += path[j] == values[1][2][j]
            self.paths += 1

    def report(self):
        return dict(atol=ATOL, rtol=RTOL, relative_denominator="max(abs(torch),1e-12)",
                    stats={k: merge(v) for k, v in self.series.items()},
                    texts=self.paths, valid_tokens=self.tokens, raw_equal=self.token_hits,
                    constrained_equal=self.path_hits, differences=self.issues)
