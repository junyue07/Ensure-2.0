"""从实际产物生成 10C 误差明细和汇总报告。"""
import json
from statistics import mean, median
from runtime import ROOT

OUT = ROOT / "runs/joint-10c"
GROUPS = dict(A="人工+F", B="人工+G", C="原始+F", D="原始+G", E="约束+F", F="约束+G")


def read(key):
    return json.loads((OUT / (key+".json")).read_bytes())


def pct(x):
    return "—" if x is None else f"{x:.2%}"


def rate(r):
    return f"{r['n']}/{r['d']} ({pct(r['rate'])})"


def table(header, rows):
    return ["", "|"+header+"|", "|"+("---|"*(1+header.count("|"))),
            *("|"+"|".join(map(str, row))+"|" for row in rows), ""]


def show(e):
    if e is None:
        return "—"
    return f"{e['surface']} [{e['start']},{e['end']}) {e.get('disclosure', e['type'])}"


def errors():
    lines = ["# 逐条误差传播", "",
             "每个组合逐条列出真实项目及无重叠的多报。边界主配对按精确项目优先，再按交集降序、同类型优先、端点距离及原顺序，预测不重复分配。合并拆分看完整重叠图。诊断不改变严格计分。",
             "分数差按预测边界输入减人工边界输入，依次为已公开、未公开、计划公开、未知。完整分数和其他重叠片段见同名 JSONL。"]
    for r in map(json.loads, (OUT / "error-propagation.jsonl").read_bytes().splitlines()):
        if not r["mentions"] and not r["spurious"]:
            continue
        lines += ["", f"## {r['group']} · {r['id']}", "", r["text"]]
        rows = []
        for m in r["mentions"]:
            delta = m["score_delta"]
            rows.append([show(m["gold"]), m["kind"], m["gold_input"]["disclosure"],
                         show(m["primary"]), " / ".join(show(e) for e in m["overlapping_projects"]),
                         " ".join(f"{x:+.4f}" for x in delta.values()) if delta else "—"])
        lines += table("人工|诊断|人工边界预测|主配对|所有重叠项目|分数差", rows)
        lines.extend("无重叠多报　"+show(e) for e in r["spurious"])
    (OUT / "error-propagation.md").write_text("\n".join(lines), encoding="utf8")


def report():
    metrics, pos, risk, bench, ref = map(read, ("joint-metrics", "position-analysis", "masking-risk",
                                                "inference-benchmark", "reference"))
    lines = ["# 10C　固定参考模型的联合评估", "",
             "同一批 94 篇已确认开发文本，72 次项目提及。均为开发集选模结果。模型、词表、配置摘要及版本见 reference.json。"]
    for method, r in ref["replay"].items():
        val = (f"NER Micro-F1 {pct(r['micro']['f1'])}" if method in ("raw", "bio")
               else f"人工边界准确率 {rate(r['accuracy'])}，Macro-F1 {pct(r['macro_f1'])}")
        lines.append(f"- {method}　种子 42 复验一致，{val}。")
    lines += ["", "## 严格匹配", "", "相同样本、PROJECT、起止码点和状态全部一致。双全对指两次真实提及均严格命中。"]
    lines += table("组|范围|TP|FP|FN|P|R|F1", (
        [k+" "+GROUPS[k], name, r["tp"], r["fp"], r["fn"], pct(r["precision"]), pct(r["recall"]), pct(r["f1"])]
        for k, d in metrics.items() for name, r in (("全体", d["joint"]), ("单项目", d["single"]),
                                                 ("双项目", d["dual"]), *d["classes"].items())))
    lines += table("组|双全对|条件分类正确|全提及联合正确|仅状态错|未定位|非精确预测区间|无重叠多报", (
        [k, rate(d["dual_correct"]), rate(d["conditional"]), rate(d["all_correct"]),
         d["state_errors"], d["unlocated"], d["false_spans"], d.get("spurious", 0)] for k, d in metrics.items()))
    lines += ["![联合](figures/joint.svg)", "", "## 误差传播", "", "[逐条诊断](error-propagation.md)"]
    for k in "CDEF":
        lines.append("- "+k+"　"+"，".join(f"{s} {n}" for s, n in metrics[k]["diagnosis"].items()))
    lines += ["", "![归因](figures/errors.svg)", "", "## 双目标位置", "",
              "18 篇均异态。五种子重复观察同样的 18 篇。分数为未校准 Softmax。按位置逐类的 n/d 同时给出真实状态分布。"]
    lines += table("模型|范围|位置|准确率|已公开|未公开|计划|未知|真类均分|最高分均值", (
        [k, which, i, rate(p["accuracy"]), *map(rate, p["classes"].values()),
         f"{p['mean_gold_score']:.4f}", f"{p['mean_top_score']:.4f}"]
        for k, stats in pos["stats"].items() for which, pair in [("42", stats["per_seed"]["42"]), ("五种子", stats["pooled"])]
        for i, p in enumerate(pair, 1)))
    lines += ["观察短语按这批文本逐项指定，未当作模型输入或人工证据标注。均取局部结论，两个冬季安排句另有目标前的未披露修饰。"
              "异态表示存在竞争线索，不等于同一目标自相矛盾。位置、类别和句式共同变化，不能据此推断因果。"]
    for k, stats in pos["stats"].items():
        # 用相同类别权重描述位置差异，避免将类别构成变化全部算作位置效应。
        balanced = [mean(v["rate"] for v in p["classes"].values()) for p in stats["per_seed"]["42"]]
        lines.append(f"- {k} 种子 42，按四类等权平均召回率，首位 {pct(balanced[0])}，次位 {pct(balanced[1])}。"
                     "各位置每类数量很少，未控制模板或其他因素。")
    for i in range(2):
        targets = [r["targets"][i] for r in pos["dev"]]
        lines.append(f"- 第 {i+1} 位与后置结论在同一分句的有 {sum(t['same_clause'] for t in targets)}/{len(targets)}，"
                     f"间隔中位数为 {median(t['gap'] for t in targets)} 个码点。")
    lines += table("文本|位置|分句|后置线索|间隔码点|转折词|证据矛盾|F/G 真类分差（次减首）", (
        [r["id"], i, t["clause"], t["cue"], t["gap"], "、".join(r["turn"]) or "—",
         "是" if r["conflicting_evidence"] else "否",
         " / ".join(f"{r[k]['42']['gold_score_gap']:+.3f}" for k in "FG")] for r in pos["dev"]
        for i, t in enumerate(r["targets"], 1)))
    lines += ["![位置](figures/position.svg)", "", "### 待复核对照", "",
              "[清单](position-review.md)与原始评估分开。交换追踪同一项目，替名追踪同一语义槽。分差为预期类变换后减变换前。预测一致不代表正确。"]
    lines += table("模型|来源|变化|一致|改变数|原首位分差|原次位分差", (
        [k, src, v, rate(s["consistent"]), s["changed"],
         *(f"{x['expected']:+.4f}" if x else "—" for x in s["mean_delta_by_original_position"])]
        for k, groups in pos["pending"].items() for src, variants in groups.items() for v, s in variants.items()))
    lines += ["开发文本衍生对照只交换完整且独立的分句。替名时两个名称同时互换，G 仍能看到另一个项目名，"
              "因此替名引起的变化不能单独归于目标自身名称。"]
    lines += ["## 离线遮蔽", "",
              "S1 遮蔽全部项目预测，S2 放行 G 判公开的预测，S3 再要求公开分达到 10B 预设值，S4 遮蔽全文。"
              "仅为模拟，未验证与 Java STRICT 等价，不代表访问授权或真实泄漏率。按原文码点并集统计，公开项目任何遮蔽计误遮。"
              "背景排除全部真实项目，非保护区包含公开项目。提高阈值不能覆盖 NER 遗漏的码点。"]
    lines += table("解码|策略|阈值|完整|部分|全未遮|字符覆盖|公开保留|公开误遮|背景误遮|非保护区误遮|受影响/含保护目标|受影响/全部", (
        [mode, p["policy"], p["cutoff"] or "—", *(rate(p[k]) for k in (
            "full", "partial", "missed", "coverage", "retained", "public_masked", "background",
            "nonprotected", "affected", "all_texts"))] for mode, points in risk.items() for p in points))
    lines += table("解码|策略|阈值|无项目命中|定位缺口|公开判断放行|两者共同", (
        [mode, p["policy"], p["cutoff"] or "—", *(p["causes"].get(k, 0) for k in
         ("无项目命中", "定位缺口", "公开判断放行", "定位与公开判断共同缺口"))]
        for mode, points in risk.items() for p in points))
    lines += ["![策略](figures/masking.svg)", "", "![阈值](figures/thresholds.svg)", "", "## 本地 FP32 性能", "",
              "BIO 约束与 G。按预测项目数分桶，循环取正文，独立分类复用预测区间。每次一批文本，双项目一次分类两倍目标。"
              "预热 10 批后按同步批耗时取最近秩，吞吐按总篇数除以总时间。峰值含两个常驻模型。构造含目标收集，分词含标记和补齐。"
              "前向含传输和同步。CPU 使用 4 线程。仅为 Python 离线测量，尾延迟受重复次数与负载影响。"]
    for device, data in bench.items():
        lines.append(f"- {device}　加载毫秒（含本地分词器）　"+str(data["loading_ms"]))
    stages = ("ner_tokenize", "ner_forward", "decode", "construct", "context_tokenize", "context_forward")
    lines += table("设备|流程|篇/批|项目/篇|池大小|批数|P50 ms|P95|P99|篇/s|峰值 MiB|NER 分词均值|前向|解码|构造|分类分词|分类前向", (
        [device, r["mode"], r["batch"], r["projects"], r["pool"], r["rounds"],
         *(round(r["batch_ms"]["total"][p], 2) for p in ("p50", "p95", "p99")), round(r["texts_per_s"], 2),
         round(r["peak_MiB"], 1) if r["peak_MiB"] else "—",
         *(round(r["batch_ms"][s]["mean"], 4) if s in r["batch_ms"] else "—" for s in stages)]
        for device, data in bench.items() for r in data["rows"]))
    lines += ["![性能](figures/benchmark.svg)", ""]
    (OUT / "experiment-report.md").write_text("\n".join(lines), encoding="utf8")


if __name__ == "__main__":
    errors()
    report()
