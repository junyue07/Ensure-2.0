"""从已核验的同源预测生成分析产物，无需重复训练。"""
import sys
import json
from collections import Counter

from run_09c import OUT, read, records, write, verified_split
from ner_data import DATASET, TYPES

sys.path.append(str(DATASET))
from ner_diagnostics import CATEGORIES, compare, errors, risk


def fmt(value):
    return "—" if value is None else f"{value:.2%}"


def labels(items):
    return "、".join(f"{e['type']} {e['surface']} [{e['start']},{e['end']})" for e in items) or "无"


def write_errors(rows):
    lines = ["# 09B 原始错误逐条复核", "",
             "按原文码点 [start,end) 计。先去除精确匹配，再按交集从长到短一对一配对。"
             "同分优先同类型、端点距离小、元组字典序小的配对。剩余重叠片段只附到交集最大的配对，"
             "同分按配对顺序。依次判定合并、拆分、类型、边界。无交集残项计漏检或多识别。",
             "每组只计一次主因。改善指严格 FP 与 FN 之和下降。诊断不改变严格分数，不推断因果。"]
    for i, r in enumerate(rows, 1):
        lines += ["", f"## {i}. {r['id']}", "", r["text"], "",
                  "- 金标 " + labels(r["gold"]), "- 原始 " + labels(r["predicted"]),
                  "- 约束 " + labels(r["constrained"]), "- 涉及 " + "、".join(r["affected"]),
                  "- 归因 " + "、".join(x["reason"] for x in r["events"]),
                  f"- 原始 FP {r['fp']}，FN {r['fn']}，非法转移 {r['invalid_bio']} 次。"
                  f"约束后{r['change']}，净减少 {r['delta_errors']} 个严格错误。"]
    (OUT / "error-analysis.md").write_text("\n".join(lines) + "\n", encoding="utf-8")


def report(base, sub, risks, seeds):
    lines = ["# 09C　中文 BERT 开发集诊断", "",
             f"固定 {base['samples']} 条人工确认文本。严格匹配样本 ID、类型及原文码点区间。"
             "所有种子按开发集选模，结果不能推断独立测试集表现。零分母用 — 表示。",
             "", "## 同一开发集上的 PROJECT", "",
             "A 复用原词尾扫描。B 分别提取成对 “”、‘’、《》、「」、双层直角引号和英文单双引号内的非空单行原文。"
             "C 沿用 09B 贪心预测，非法 I 视作 B。D 使用相同 logits，在合法 BIO 序列中最大化得分和。"
             "D 不含可训练转移参数。", "",
             "|方法|TP|FP|FN|P|R|F1|", "|---|---:|---:|---:|---:|---:|---:|"]
    for k, m in base["project"].items():
        lines.append(f"|{k}|{m['tp']}|{m['fp']}|{m['fn']}|{fmt(m['precision'])}|{fmt(m['recall'])}|{fmt(m['f1'])}|")
    lines += ["", "|解码|人名 F1|机构 F1|项目 F1|Micro-F1|Macro-F1|非法转移|",
              "|---|---:|---:|---:|---:|---:|---:|"]
    for k in "CD":
        m = base[k]
        fields = [fmt(m["classes"][t]["f1"]) for t in TYPES]
        lines.append(f"|{k}|{'|'.join(fields)}|{fmt(m['micro']['f1'])}|{fmt(m['macro_f1'])}|{m['invalid_bio']}|")
    lines += ["", "|解码|类别|真实数|TP|FP|FN|P|R|F1|", "|---|---|---:|---:|---:|---:|---:|---:|---:|"]
    for k in "CD":
        for t, m in {**base[k]["classes"], "Micro": base[k]["micro"]}.items():
            lines.append(f"|{k}|{t}|{m['support']}|{m['tp']}|{m['fp']}|{m['fn']}|"
                         f"{fmt(m['precision'])}|{fmt(m['recall'])}|{fmt(m['f1'])}|")
    lines += ["", f"原始解码有 {base['error_texts']} 条错误文本，约束后 {base['changed']} 条预测发生改变，"
              f"新增错误文本 {base['new_errors']} 条。配对归因按事件计数，与严格 FP/FN 分开统计。",
              "", "## 文本与实体分组", "",
              "按文本分组时，该文本全部预测均计入本组。下表列出 C/D 的总体 F1 和无 NER 文本误报数。"
              "无 NER 组包含全部无标注文本和仅有规则实体的文本。仅规则组的实体提及包括"
              + "、".join(f"{v} 次 {k}" for k, v in sorted(sub["structured"].items())) + "。",
              "", "|分组|文本|NER 实体|项目|C|D|误报文本 C/D|", "|---|---:|---:|---:|---:|---:|---:|"]
    for key, g in sub["text"].items():
        lines.append(f"|{key}|{g['samples']}|{g['support']}|{g['projects']}|"
                     f"{fmt(g['micro']['C']['f1'])}|{fmt(g['micro']['D']['f1'])}|"
                     f"{g['fp_texts']['C']}/{g['fp_texts']['D']}|")
    lines += ["", "按金标实体属性仅报严格召回。无可靠 FP 归属，文本可跨组。引号要求两端紧邻同一对定界符。"
              "英文和数字按规范化后 ASCII 字符判断。按类型比较 NFKC、大小写折叠、去空白的完整名称。",
              "", "|分组|文本|实体|A|B|C|D|", "|---|---:|---:|---:|---:|---:|---:|"]
    for key, g in sub["mention"].items():
        vals = "|".join(fmt(g["recall"].get(k)) for k in "ABCD")
        lines.append(f"|{key}|{g['samples']}|{g['support']}|{vals}|")
    lines.append("")
    for key, g in sub["name_overlap"].items():
        lines.append(f"- {key} 去重训练名 {g['train']} 个，开发名 {g['dev']} 个，共有 {len(g['shared'])} 个。")
    lines += ["", "## 开发集选模稳定性", "",
              "每个种子均使用原始解码。并列时保留最早轮次。时间仅计训练循环，显存取各轮最高分配量。",
              "", "|种子|轮次|人名 F1|机构 F1|项目 F1|Micro|Macro|项目 R|MiB|秒|",
              "|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|"]
    runs = [(r["seed"], r) for r in seeds["runs"]]
    for key, label in (("mean", "均值"), ("std", "样本标准差"), ("min", "最小"), ("max", "最大")):
        runs.append((label, {k: v[key] for k, v in seeds["summary"].items()}))
    for name, row in runs:
        fields = "|".join(fmt(row[k]) for k in ("person", "organization", "project", "micro", "macro", "project_recall"))
        lines.append(f"|{name}|{row['best_epoch']:.2f}|{fields}|{row['allocated_MiB']:.2f}|{row['train_seconds']:.2f}|")
    lines += ["", "## 仅按预测区间遮蔽的模拟", "",
              "按 Unicode 码点并集计数。不限类型时取全部预测。匹配类型时只有同类预测覆盖金标才算命中。"
              "误遮蔽分母是三类金标之外的全部字符，分子为落在其中的预测并集长度。分项不限类型时共享全局遮罩，"
              "同类分项只取该类预测。受影响文本比例以全部开发文本为分母。未模拟授权、规则或真实网关。", "",
              "|方法|口径|类别|完整|部分|遗漏|字符覆盖|误遮蔽|受影响文本|",
              "|---|---|---|---:|---:|---:|---:|---:|---:|"]
    for k, modes in risks.items():
        for mode, stats in modes.items():
            for kind, g in stats.items():
                lines.append(f"|{k}|{mode}|{kind}|{g['full']}|{g['partial']}|{g['missed']}|{fmt(g['coverage'])}|"
                             f"{fmt(g['false_mask_rate'])}|{g['affected']}/{g['total']} ({fmt(g['text_rate'])})|")
    lines += ["", "[逐条错误归因](error-analysis.md)", "", "## 实验图"]
    for name in ("loss", "project", "classes", "seeds", "errors"):
        lines += ["", f"![{name}](figures/{name}.svg)"]
    (OUT / "experiment-report.md").write_text("\n".join(lines) + "\n", encoding="utf-8")


def main():
    sides, summary = verified_split()
    if summary != read(OUT / "protocol.json")["dataset"]:
        raise ValueError("切分摘要发生变化")
    rows = {r["id"]: r for r in sides["dev"]}
    categories = {m["id"]: m["category"] for b in ("batch-01", "batch-02")
                  for m in records(DATASET / b / "metadata.jsonl")}
    paired = records(OUT / "paired-predictions.jsonl")
    overall, sub, methods = compare(rows, sides["train"], categories, paired)
    base = read(OUT / "replay.json")
    for k in "CD":
        if base[k]["classes"]["PROJECT"] != overall["project"][k] or base[k]["micro"] != overall["micro"][k]:
            raise ValueError("复验计数不一致")
    diagnostics = errors(paired)
    dist = Counter(e["reason"] for r in diagnostics for e in r["events"])
    base.update(project=overall["project"], errors={k: dist[k] for k in CATEGORIES},
                changed=sum(r["predicted"] != r["constrained"] for r in paired),
                new_errors=sum(r["predicted"] == r["gold"] != r["constrained"] for r in paired))
    risks = {k: {mode: {kind: risk(rows, methods["gold"], methods[k], typed, None if kind == "ALL" else kind)
                        for kind in ("ALL", *TYPES)}
                 for mode, typed in (("不限类型", False), ("同类", True))} for k in "CD"}
    write(OUT / "baseline-comparison.json", base)
    write(OUT / "subgroup-metrics.json", sub)
    write(OUT / "masking-risk.json", risks)
    with (OUT / "error-analysis.jsonl").open("w", encoding="utf-8") as f:
        for row in diagnostics:
            f.write(json.dumps(row, ensure_ascii=False) + "\n")
    write_errors(diagnostics)
    report(base, sub, risks, read(OUT / "seed-results.json"))


if __name__ == "__main__":
    main()
