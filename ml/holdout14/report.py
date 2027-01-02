"""从复算后的汇总生成报告、CSV 和本地错例。"""
import csv
import io

from context_rules import LABELS
from holdout_lock import encode


def pct(v):
    return "不适用" if v is None else f"{v:.2%}"


def frac(v):
    return f"{v['n']}/{v['d']}" if v["d"] else "不适用"


def table(header, rows):
    return ["|" + "|".join(map(str, row)) + "|" for row in (header, ["---"] * len(header), *rows)]


def summary_csv(data):
    output = io.StringIO()
    writer = csv.writer(output, lineterminator="\n")
    writer.writerow(["指标路径", "值"])

    def write(key, value):
        if isinstance(value, (dict, list)):
            for k, v in (value.items() if isinstance(value, dict) else enumerate(value)):
                write(f"{key}/{k}", v)
        else:
            writer.writerow([key, value if value is not None else "不适用"])
    write("", data)
    return output.getvalue().encode("utf-8-sig")


def errors(rows):
    for r in rows:
        for m in ("suffix", "quote", "raw", "bio", "oracle"):
            def keys(field):
                return {(e["type"], e["start"], e["end"],
                         None if m in ("suffix", "quote") else e.get("disclosure"))
                        for e in r[field] if m in ("raw", "bio") or e["type"] == "PROJECT"}
            g, p = keys("gold"), keys(m)
            if g != p:
                yield dict(id=r["id"], method=m, text=r["text"], missed=sorted(g-p), extra=sorted(p-g))


def report(data, manifest, history):
    c, risk = data["context"], data["risk"]
    names = dict(suffix="固定词尾", quote="引号", raw="原始解码", bio="约束解码", oracle="人工边界")
    header = ["方法", "类型", "TP", "FP", "FN", "P", "R", "F1"]

    def metrics(label, kind, d):
        return [label, kind, d["tp"], d["fp"], d["fn"], pct(d["precision"]), pct(d["recall"]), pct(d["f1"])]

    parts = [
        "# 14B 人工复核独立合成留出集 · 冻结模型离线评测", "",
        f"封存清单 SHA-256 {data['seal']}。仅用于一致性核对，不提供防篡改保证。",
        f"14A 基线 {manifest['base_commit']}。共 {data['texts']} 篇，Unicode 码点区间 [start,end)。",
        "11A.1 ONNX CPU FP32，09B 与 10B G 均为 seed 42。每批最多 8 篇，长度上限 128，不截断。",
        "原始与约束路径共用 logits。G 仅隐藏当前目标。分组、ID 和标签不参与模型输入。",
        "正文为分层编写的合成材料，不能据此推算高校真实场景的发生率。",
        manifest["isolation_scope"], "", "## 严格实体匹配", "",
        "词尾和引号仅支持 PROJECT。micro 合并三类。无目标是无项目的子集，不相加。", "",
        *table(header, [metrics(names[m], k, v) for m, d in data["ner"].items() for k, v in d["scores"].items()]),
        "", *table(["方法", "无目标误报篇数", "无项目误报项目篇数"],
                  [[names[m], frac(v["empty"]), frac(v["no_project"])] for m, v in data["ner"].items()]),
        "", "## 人工项目边界加 G", "",
        f"Accuracy {frac(c['accuracy'])}（{pct(c['accuracy']['rate'])}），Macro-F1 {pct(c['macro_f1'])}。"
        f"无输出 {data['no_output']}，异常 {data['exceptions']}。", "",
        *table(["真实 / 预测", *LABELS], [[label, *row] for label, row in zip(LABELS, data["matrix"], strict=True)]),
        "", *table(["状态", "支持数", "P", "R", "F1"],
                  [[k, v["support"], pct(v["precision"]), pct(v["recall"]), pct(v["f1"])]
                   for k, v in c["classes"].items()]),
        "", "文本状态误判不代表真实业务泄漏。", "",
        *table(["误判为已公开", "次数", "比例"],
               [[k, frac(risk[k]), pct(risk[k]["rate"])] for k in (*LABELS[1:], "non_public_as_public")]),
        "", f"已公开召回 {data['matrix'][0][0]}/{sum(data['matrix'][0])}。", "",
        "## 真实级联", "", "定位与状态须同时正确。状态错误同时计 FP、FN，漏检仍计 FN。", "",
        *table(header, [metrics(names[k]+" + G", "PROJECT", v) for k, v in data["joint"].items()]),
        "", *table(["路径", "正确定位", "定位后分类正确", "条件准确率"],
                  [[names[k], v["located"], frac(v["conditional"]), pct(v["conditional"]["rate"])]
                   for k, v in data["joint"].items()]),
        "", "## 双项目", "",
        "按真实提及的码点顺序定位。整篇全对要求无多检、漏检或错判。同态仅 4 篇，仅作描述。", "",
        *table(["方法", "分组", "第一位置", "第二位置", "逐实体", "整篇"],
               [[names[m]+" + G", {"all":"全部", "same":"同态", "different":"异态"}[k],
                 *(frac(v[key]) for key in ("first", "second", "mentions", "exact"))]
                for m, groups in data["dual"].items() for k, v in groups.items()]),
        "", "## 解释边界", "",
        "未预置独立逐记录业务资格和明文许可。离线完整遮蔽、部分遮蔽、未遮蔽、"
        "应保留及实际保留、整字段隐藏、异常回退与 HTTP 交付均未测。不能从状态反推权限。",
        "开发集参与过选模，只作历史对照。"
    ]
    if history:
        parts.append("同部署清单的 11A 开发集历史值见 ml/runs/onnx-11a/parity.json。"
                     f"约束 NER Micro-F1 {pct(history['ner']['micro']['f1'])}，"
                     f"人工边界 G {frac(history['context']['accuracy'])}，"
                     f"约束联合 F1 {pct(history['joint']['joint']['f1'])}。")
    else:
        parts.append("未能对齐历史部署清单，不作开发集比较。")
    fence = chr(96)*3
    parts.extend(["", "## PowerShell 7 只读验证", "", fence+"powershell",
                  r"Set-Location E:\Ensure\ensure-waf-v2",
                  r".\ml\.venv\Scripts\python.exe -B -X utf8 dataset/seal14.py verify --sha256 " + data["seal"],
                  r".\ml\.venv\Scripts\python.exe -B -X utf8 ml/holdout14/run.py replay", fence,
                  "", "本目录 predictions.jsonl 为首轮预测，oracle.jsonl 为独立对照。"
                  "errors.jsonl 按方法保留错例。二次计数逐篇移除已命中项，核对分母、混淆矩阵和双项目结果。"])
    return ("\n".join(parts)+"\n").encode()


def artifacts(data, rows, manifest, history):
    return {"summary.json": encode(data), "summary.csv": summary_csv(data),
            "errors.jsonl": b"".join(map(encode, errors(rows))),
            "report.md": report(data, manifest, history)}
