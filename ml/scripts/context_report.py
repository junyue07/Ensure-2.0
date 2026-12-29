"""从 10A JSON 生成可重复的本地报告和中文图。"""
import json
import os
import warnings

from context_10a import OUT, ROOT, rules

os.environ["MPLCONFIGDIR"] = str(ROOT / ".cache" / "matplotlib")
import matplotlib
matplotlib.use("Agg")
from matplotlib import font_manager, pyplot as plt
import numpy as np

NAMES = ("已公开", "未公开", "计划公开", "未知")
METHODS = dict(A="训练多数类", B="整句关键词", C="目标前后各 20 码点", D="目标所在分句")


def read(name):
    return json.loads((OUT / name).read_bytes())


def pct(v):
    return "—" if v is None else f"{v:.2%}"


def fraction(d):
    return f"{d['n']}/{d['d']} ({pct(d['rate'])})"


def table(lines, columns, body):
    lines.extend(["", "| " + " | ".join(columns) + " |", "|" + "---|" * len(columns)])
    lines.extend("| " + " | ".join(map(str, row)) + " |" for row in body)
    lines.append("")


def report(dist, bias, base, risk):
    lines = ["# 10A　逐项目公开状态诊断", "",
             "每次提及沿用原有切分、原文和码点半开区间。公开状态只描述文本，不授予访问权限。"
             "各表和矩阵均按已公开、未公开、计划公开、未知排序。", "", "## 数据与分词", ""]
    for side in ("train", "dev"):
        d = dist[side]
        lines.append(f"### {side}")
        lines += ["", f"{d['texts']} 篇，单项目 {d['single']} 篇、双项目 {d['dual']} 篇。"
                  f"{d['mentions']} 次提及中人工确认 {d['review']['ok']} 次。"
                  f"{d['unique_names']} 个不同项目名中，{d['multi_status_names']} 个对应多个状态。"]
        table(lines, ["状态", "数量", "占比", "不同名称", "第一批", "第二批", "双项目首位", "双项目次位"],
              [(s, d["status"][s], pct(d["shares"][s]), d["distinct_by_status"][s],
                d["batches"]["batch-01"][s], d["batches"]["batch-02"][s],
                d["pairs"]["first"][s], d["pairs"]["second"][s]) for s in rules.LABELS])
        p = d["pairs"]
        lines += [f"按目标中心将所在句分为三等份。句首、句中、句尾依次为 "
                  + "、".join(map(str, d["position_totals"].values())) + " 次。",
                  f"双项目同状态 {p['same']} 篇、异状态 {p['different']} 篇。"
                  f"首位与次位状态分布总变差距离为 {pct(p['total_variation'])}，仅作描述性比较。", ""]
    lines += [f"开发集只有 {dist['dev']['dual']} 篇双项目文本，位置差异不能直接外推。"
              f"训练与开发的完整项目名称交集为 {len(dist['shared_names'])}。", ""]
    lengths = dist["token_length"]
    v = dist["tokenizer"]
    lines += [f"独立副本词表从 {v['before']} 扩展至 {v['after']}。后续标记组需执行 "
              "`resize_token_embeddings(len(tokenizer))`。未训练模型，未截断。"
              f"标记后长度含特殊 token，最小、P50、P95、最大为 {lengths['min']}、{lengths['p50']}、"
              f"{lengths['p95']}、{lengths['max']}，超过 128 的有 {lengths['over128']} 次。", "",
              "![分布](figures/distribution.svg)", "", "## 仅训练集的偏差诊断", "",
              "每次目标提及计一次，双项目全文可能贡献给两类。保留原文、等长隐藏目标、等长隐藏所有项目三种口径。"
              "高频词按固定词表，二元和三元组合不跨标点或掩码。邻近表达取目标两侧各 12 码点。"
              "完整词频、否定、时间、分批与单项目统计见 [偏差 JSON](bias-report.json)。"]
    table(lines, ["项目名处理", "状态", "提及", "已公开", "尚未", "首次", "计划", "首次或计划", "最高频三元组"],
          [(label, s, f["n"], f["words"]["已公开"], f["negation"]["尚未"], f["words"]["首次"],
            f["words"]["计划"], f["first_or_plan"], next(iter(f["trigrams"]), "—"))
           for mode, label in (("visible", "保留"), ("hide_target", "隐藏目标"), ("hide_all", "全部隐藏"))
           for s, f in bias["profiles"][mode]["all"].items()])
    visible = bias["profiles"]["visible"]
    lines.append("计划公开样本含“首次”或“第一次”的提及数为 " +
                 "、".join(f"{visible[b]['PLANNED']['first_or_first_time']}/{visible[b]['PLANNED']['n']}"
                          for b in ("batch-01", "batch-02")) + "（第一、二批）。")
    terms, conflicts = bias["cues"], bias["conflicts"]
    lines += [f"目标名含“计划”共 {sum(bias['plan_in_target'].values())} 次，其中计划公开 "
              f"{bias['plan_in_target'].get('PLANNED', 0)} 次。"
              f"隐藏项目后精确出现“内部发布”{terms['内部发布']['mentions']} 次、“对外公开”"
              f"{terms['对外公开']['mentions']} 次、“并非未公开”{terms['并非未公开']['mentions']} 次。"
              "零次表示字面样本不足，不能排除同义或双重否定表达。"
              f"“并非从未”在已公开语境出现 {bias['profiles']['hide_all']['all']['DISCLOSED']['negation']['并非从未']} 次。"
              f"含“内部”的 {terms['内部']['mentions']} 次提及中，金标已公开 "
              f"{terms['内部']['truth'].get('DISCLOSED', 0)} 次，整句规则判已公开 "
              f"{terms['内部']['full_sentence_as_public']} 次。",
              f"同文含肯否两种候选线索的有 {conflicts['opposing_cues']} 篇，"
              f"异状态双项目有 {conflicts['different_labels']} 篇。线索共现不代表同一目标存在逻辑矛盾。", "",
              "句式骨架将标注实体换为类型，另标目标位置。仅统计重复组内多数标签集中度，不用名称或骨架预测。"]
    table(lines, ["分组键", "不同组", "重复组", "重复组中单一状态组", "重复组内多数标签占比"],
          [(key, g["groups"], g["repeated_groups"], g["single_status_groups"],
            fraction(g["repeated_majority_share"])) for key, g in bias["concentration"].items()])
    lines.append("语料未标决定性证据区间。下表以目标到最近同状态候选短语的间隔估算，"
                 "可能对应其他项目。P50、P95 只计算匹配到候选的提及。")
    table(lines, ["状态", "不同骨架", "最大骨架频数", "命中", "未命中", "P50", "P95", "超过20"],
          [(s, bias["templates"][s]["skeletons"], bias["templates"][s]["largest"],
            g["n"], g["missing"], g["p50"], g["p95"], g["beyond20"]) for s, g in bias["nearest_cue"].items()])
    lines += ["## 开发集规则结果", "", f"A 组训练多数类为 {base['majority']}，并列按标签编号从小到大选取。"
              "B 使用全文，C、D 去掉目标名称。先判不确定，再处理双重否定。肯定与否定或未来计划冲突时回退未知。"
              "有效未来计划可与当前未公开并存。无证据回退未知。未预测类别的精确率记 —，宏 F1 固定四类。",
              "", "每篇只输出一类的逐提及理论上限为 " + fraction(base["sentence_ceiling"]) +
              "。按正文取真实状态最大频数求和，仅为事后上限。"]
    table(lines, ["方法", "准确率", "Macro-F1", "单项目", "双项目", "双全对", "异态逐项", "异态全对"],
          [(k, fraction(base[k]["accuracy"]), pct(base[k]["macro_f1"]),
            *(fraction(base[k][i]) for i in ("single", "dual", "dual_exact", "different", "different_exact")))
           for k in METHODS])
    table(lines, ["方法", "状态", "P", "R", "F1", "支持数"],
          [(k, s, pct(c["precision"]), pct(c["recall"]), pct(c["f1"]), c["support"])
           for k in METHODS for s, c in base[k]["classes"].items()])
    lines += ["![混淆矩阵](figures/confusion.svg)", "", "## 错误公开判断", "",
              "前三列表示各真实状态误判为已公开，第四列汇总这三类。分母为对应真实状态提及数。"
              "仅诊断语义分类风险，不代表实际数据泄漏率。"]
    table(lines, ["方法", "未公开", "计划公开", "未知", "未明确公开合计", "已公开判其他"],
          [(k, *(fraction(risk[k][s]) for s in (*rules.LABELS[1:], "non_public_as_public", "public_as_other")))
           for k in METHODS])
    lines.append("[10B 设计（尚未执行）](experiment-plan.md)")
    (OUT / "analysis-report.md").write_text("\n".join(lines) + "\n", encoding="utf-8")


def heatmap(ax, mat, title, upper, paired):
    ax.imshow(mat, cmap="Blues", vmin=0, vmax=upper)
    ax.set_xticks(range(4), NAMES)
    ax.set_yticks(range(4), NAMES)
    ax.set_title(title, pad=10, weight="bold", color="#183957")
    ax.set_xlabel("第二目标" if paired else "预测")
    ax.set_ylabel("第一目标" if paired else "真实")
    ax.tick_params(length=0)
    ax.spines[:].set_visible(False)
    for i, row in enumerate(mat):
        for j, count in enumerate(row):
            ax.text(j, i, str(count), ha="center", va="center", fontsize=12,
                    color="white" if count > .55*upper else "#113B55")


def export(fig, name):
    directory = OUT / "figures"
    directory.mkdir(exist_ok=True)
    fig.savefig(directory / f"{name}.svg", metadata={"Date": None}, bbox_inches="tight")
    fig.savefig(directory / f"{name}.png", dpi=300, bbox_inches="tight")
    plt.close(fig)


def plot(dist, matrices):
    font = next(f for f in ("Microsoft YaHei", "Noto Sans CJK SC", "SimHei", "SimSun")
                if f in font_manager.get_font_names())
    warnings.filterwarnings("error", message="Glyph .*missing.*")
    plt.rcParams.update({"font.family": font, "svg.fonttype": "path", "svg.hashsalt": "10A",
                         "text.color": "#183957", "font.size": 11, "axes.unicode_minus": False})
    fig = plt.figure(figsize=(10, 8.5), layout="constrained")
    grid = fig.add_gridspec(2, 2, height_ratios=[.82, 1])
    ax = fig.add_subplot(grid[0, :])
    ax.set_title("目标提及的公开状态分布", fontsize=17, pad=14, weight="bold")
    ax.spines[:].set_visible(False)
    ax.set_axisbelow(True)
    ax.grid(axis="y", color="#DDE6ED")
    for j, (side, title, color) in enumerate((("train", "训练集", "#285793"), ("dev", "开发集", "#007D74"))):
        d = dist[side]
        values = [100*d["shares"][s] for s in rules.LABELS]
        rects = ax.bar(np.arange(4)+(j-.5)*.36, values, .34, color=color, label=f"{title}  n={d['mentions']}")
        ax.bar_label(rects, labels=[f"{d['status'][s]} ({v:.1f}%)" for s, v in zip(rules.LABELS, values)],
                     padding=4, fontsize=10)
        heatmap(fig.add_subplot(grid[1, j]), d["pairs"]["matrix"], f"{title}双项目组合（篇）",
                max(max(map(max, dist[x]["pairs"]["matrix"])) for x in ("train", "dev")), True)
    ax.set_xticks(range(4), NAMES)
    ax.set_ylabel("提及占比 (%)")
    ax.set_ylim(0, 35)
    ax.legend(loc="upper center", ncol=2, frameon=False)
    export(fig, "distribution")
    fig, axes = plt.subplots(2, 2, figsize=(10, 9), layout="constrained")
    fig.suptitle("开发集混淆矩阵    /    72 次项目提及", fontsize=17, weight="bold")
    upper = max(max(map(max, m)) for m in matrices.values())
    for ax, (k, title) in zip(axes.flat, METHODS.items()):
        heatmap(ax, matrices[k], f"{k}    {title}", upper, False)
    export(fig, "confusion")


if __name__ == "__main__":
    dist = read("distribution.json")
    report(dist, read("bias-report.json"), read("rule-baselines.json"), read("risk-analysis.json"))
    plot(dist, read("confusion-matrices.json"))
