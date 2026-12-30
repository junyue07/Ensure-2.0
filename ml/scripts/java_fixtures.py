"""生成 Java 对照样本。使用 Python ORT 的原始输出，不修订预测。"""
import json
import sys
from runtime import ROOT, configure

configure()
sys.path.insert(0, str(ROOT / "src"))
import torch
from context_model import render
from ner_decode import viterbi
from onnx_bundle import DEPLOY, LABELS, INPUTS, OUTPUT, OnnxJoint, verify
from onnx_parity import wrap, ATOL, RTOL

CASES = {
    "person": "项目联络员林禾已提交材料。",
    "compound": "实验记录由欧阳清和签字确认。",
    "mixed": "项目“潮汐AI协作平台”尚未公布。",
    "code": "代号K-709的项目将在下周首次公开。",
    "emoji": "🧭星河计划已于上周向社会公开。",
    "supplementary": "𠀀字展区的讲解员林禾介绍了月汐课题。",
    "fullwidth": "项目《远舟工程》是否公开？暂未获得答复！",
    "spaces": "  林禾  参与了\t星河计划的研究。  ",
    "repeat": "星河计划去年已公开，星河计划今年再次展出。",
    "single": "星河计划已于上周向社会公开。",
    "double": "星河计划已公开，云帆工程未公开。",
    "none": "今日会议议程调整，周五再讨论。",
    "unknown": "甲🧭🧭乙与新符号𠮷一并登记。",
    "limit": "本次会议讨论资料归档流程。"*9 + "会后另行通知细节。",
}


def utf16_map(text):
    """原文第 i 个码点的左边界对应 Java String 的第几个 UTF-16 代码单元。"""
    offsets = [0]
    for char in text:
        offsets.append(offsets[-1]+1+(ord(char) > 0xffff))
    return offsets


def inputs(text, pair, index):
    capture, fast = pair
    width = capture.inputs["input_ids"].shape[1]
    encoded = fast(text, return_offsets_mapping=True, truncation=False, padding="max_length", max_length=width)
    values = {k: encoded[k] for k in INPUTS}
    for k, seq in values.items():
        if k in capture.inputs:
            if seq != capture.inputs[k][index].tolist():
                raise ValueError("样本编码不同于实际模型输入")
        elif k != "token_type_ids" or any(seq):
            raise ValueError("缺失输入张量")
    offsets = encoded["offset_mapping"]
    table = utf16_map(text)
    logits = capture.logits[index]
    return dict(text=text, tokens=encoded.tokens(), **values, offset_mapping=offsets,
                utf16_offsets=[(table[a], table[b]) for a, b in offsets],
                logits=logits.tolist(), scores=logits.softmax(-1).tolist())


def fixture(engine, key, text):
    ner, context = engine.ner, engine.context["G"]
    ner[0].reset()
    context[0].reset()
    doc = engine.predict(text, "bio", "G")
    info = inputs(text, ner, 0)
    path = viterbi(info["logits"], info["offset_mapping"])
    info["argmax_bio"] = [LABELS["ner"][i] for i in ner[0].logits[0].argmax(-1).tolist()]
    info["constrained_bio"] = [LABELS["ner"][i] for i in path]
    table = utf16_map(text)
    targets = []
    for i, e in enumerate(doc["entities"]):
        a, b = e["start"], e["end"]
        e.update(utf16_start=table[a], utf16_end=table[b])
        if e["type"] == "PROJECT":
            marked = render("G", text, a, b)
            values = inputs(marked, context, len(targets))
            targets.append(dict(entity_index=i, disclosure=e["disclosure"], **values))
    return dict(id=key, ner=info, entities=doc["entities"], context=targets)


@torch.inference_mode()
def main():
    torch.set_num_threads(6)
    manifest = verify()
    engine = wrap(OnnxJoint(6))
    cases = [fixture(engine, k, text) for k, text in CASES.items()]
    data = dict(format_version=1, backend="Python ORT CPU FP32", atol=ATOL, rtol=RTOL, labels=LABELS,
                models={k: v["files"]["model.onnx"] for k, v in manifest["models"].items()},
                offset_units="offset_mapping: Unicode code points; utf16_offsets: Java char; [start,end)",
                token_index="zero-based array index, including CLS and SEP", cases=cases)
    OUTPUT.mkdir(exist_ok=True)
    file = OUTPUT / "java-parity.json"
    file.write_text(json.dumps(data, ensure_ascii=False, allow_nan=False, indent=2)+"\n",
                    encoding="utf8", newline="\n")
    for c in cases:
        print(c["id"], len(c["ner"]["tokens"]), [e["surface"] for e in c["entities"]], len(c["context"]))


if __name__ == "__main__":
    main()
