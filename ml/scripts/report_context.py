"""只读取 10B 结果，生成逐种子和配对报告。"""
import json
from pathlib import Path

OUT = Path(__file__).resolve().parents[1] / "runs/context-10b"


def read(name):
    return json.loads((OUT / name).read_bytes())


def pct(x):
    return "—" if x is None else f"{x:.2%}"


def spread(r):
    return f"{pct(r['mean'])} ± {pct(r['std'])}"


def fraction(r):
    return f"{r['n']}/{r['d']} ({pct(r['rate'])})"


def table(lines, headers, rows):
    lines.extend(["", "|" + "|".join(map(str, headers)) + "|", "|" + "---|"*len(headers)])
    lines.extend("|" + "|".join(map(str, row)) + "|" for row in rows)
    lines.append("")


def main():
    data = read("seed-results.json")
    result = read("experiment-summary.json")
    summary = result["best"]
    comparison = read("baseline-comparison.json")
    cfg = read("experiment-config.json")
    labels = list(cfg["label2id"])
    lines = ["# 10B　目标项目公开状态分类", "",
             "三组共用 312 次训练提及、72 次已确认开发提及和相同种子的样本顺序。"
             "E 保留每次提及的独立硬标签，按正文评估一次，整句上限 54/72。F 标记目标，G 仅隐藏目标名。"
             "每次以开发集 Macro-F1 选模，同分留早。± 为五种子的样本标准差。重复观测不构成独立测试。"
             "公开状态不授予权限。", "", "## 单次规则和五种子均值"]
    table(lines, ["方法", "准确率", "Macro-F1", "末轮 Macro-F1"],
          [(k, pct(v["accuracy"]), pct(v["macro_f1"]), "—") if k in "ABCD" else
           (k, spread(summary[k]["accuracy"]), spread(summary[k]["macro_f1"]),
            spread(result["last"][k]["macro_f1"])) for k, v in comparison.items()])
    lines += ["![七种方法](figures/methods.svg)", "", "## 逐种子对照"]
    table(lines, ["组", "种子", "轮次", "准确率", "最佳 Macro-F1", "末轮 Macro-F1", "训练秒", "峰值 MiB"],
          [(k, r["seed"], r["best"]["epoch"], fraction(r["best"]["accuracy"]), pct(r["best"]["macro_f1"]),
            pct(r["last"]["macro_f1"]), round(r["train_seconds"], 2), r["peak_MiB"])
           for k in data for r in data[k]])
    lines += ["![训练损失](figures/loss.svg)", "![稳定性](figures/seeds.svg)", "", "## 同种子差值（百分点）"]
    table(lines, ["差值", "指标", *cfg["seeds"], "平均差值", "改善次数"],
          [(name, key, *(f"{v*100:+.2f}" for v in values[key]["values"].values()),
            f"{100*values[key]['mean']:+.2f}", values[key]["improved"])
           for name, values in result["paired"].items()
           for key in ("accuracy", "macro_f1", "dual", "dual_exact", "non_public_as_public")])
    lines += ["错误公开率以降低为改善。其他表中比例合并五次观测，逐次数据见 seed-results.json。",
              "", "## 分类指标", "", "每类支持数按单次开发集计。P、R、F1 分别计算种子均值。"]
    table(lines, ["组", "状态", "P", "R", "F1", "支持数"],
          [(k, label, *(spread(summary[k][f"{label}_{key}"]) for key in ("precision", "recall", "f1")),
            data[k][0]["best"]["classes"][label]["support"]) for k in data for label in labels])
    lines += ["![混淆矩阵](figures/confusion.svg)", "", "## 分场景", "",
              "第一和第二位置只统计双项目。每个种子少于 10 次提及的场景加 *，须谨慎解读。"]
    scenarios = {"single": "单项目", "dual": "双项目逐提及", "both": "双项目全对", "first": "首位",
                 "second": "次位", "batch-01": "第一批", "batch-02": "第二批",
                 "planned_no_first": "无首次或第一次的计划公开召回", "plan_in_name": "名称含计划"}
    table(lines, ["场景", "每次分母", *data],
          [(name + (" *" if summary["E"][key]["pooled"]["d"] < 50 else ""),
            summary["E"][key]["pooled"]["d"]//5,
            *(fraction(summary[k][key]["pooled"]) for k in data)) for key, name in scenarios.items()])
    lines += ["![双项目](figures/dual.svg)", "", "## 目标关联", "",
              "18 篇双项目文本全部异态。预测不同仍可能互换或只对一个。没有同状态双目标的正式验证。"]
    table(lines, ["组", "双对", "仅首对", "仅次对", "双错", "同判", "异判", "互换"],
          [(k, *(fraction(summary[k][key]["pooled"]) for key in
                 ("both", "first_only", "second_only", "neither", "same", "different", "swap"))) for k in data])
    lines += ["[全部双目标逐项对照与分数](target-association.json)", "", "## 误判公开与阈值",
              "", "前三项按真实状态统计误判公开。Softmax 仅为未校准分数，不能视为真实概率。"
              "仅当原判已公开且分数不足才回退未知。未选择上线阈值，未测量真实网关泄漏。"]
    table(lines, ["组", *labels[1:], "合计误判公开", "已公开判其他"],
          [(k, *(fraction(summary[k][key]["pooled"]) for key in
                 (*labels[1:], "non_public_as_public", "public_as_other"))) for k in data])
    table(lines, ["组", "阈值", "错误公开", "公开召回", "回退未知"],
          [(k, p["cutoff"] or "原始", fraction(p["false_public"]), fraction(p["recall"]), fraction(p["fallback"]))
           for k, rows in read("threshold-analysis.json").items() for p in rows["pooled"]])
    lines += ["![公开阈值](figures/thresholds.svg)", "",
              "[挑战样本待人工确认](challenge-review.md)。未混入任何训练、选模或评估统计。",
              "", "## 附表　逐种子分子与分母", "",
              "P 分母为该类预测数，R 分母为真实数。F1 按两倍 TP 除以两者之和。"]
    rows = []
    for k, runs in data.items():
        for r in runs:
            matrix = r["best"]["matrix"]
            for i, name in enumerate(labels):
                tp, actual = matrix[i][i], sum(matrix[i])
                predicted = sum(row[i] for row in matrix)
                rows.append([k, r["seed"], name, f"{tp}/{predicted}", f"{tp}/{actual}",
                             f"{2*tp}/{actual+predicted}"])
    table(lines, ["方法", "种子", "状态", "P", "R", "F1"], rows)
    for k, runs in data.items():
        lines.append(f"### {k} 分场景正确次数")
        table(lines, ["场景", *cfg["seeds"]],
              [(name, *(fraction({**r["best"], **r["best"]["association"],
                                 **r["best"]["subgroups"]}[key]) for r in runs))
               for key, name in scenarios.items()])
    (OUT / "experiment-report.md").write_text("\n".join(lines) + "\n", encoding="utf-8")


if __name__ == "__main__":
    main()
