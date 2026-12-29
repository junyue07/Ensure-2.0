"""10B 六张实验图，所有系列均从核验后的本地产物读取。"""
import json
import os
import warnings

from runtime import ROOT, configure

configure()
os.environ["MPLCONFIGDIR"] = str(ROOT / ".cache" / "matplotlib")
import matplotlib
matplotlib.use("Agg")
from matplotlib import font_manager, pyplot as plt
from matplotlib.ticker import PercentFormatter
import numpy as np

OUT = ROOT / "runs/context-10b"
INK, BLUE, TEAL, GOLD = "#143351", "#305F9F", "#007D74", "#B15D1D"
COLORS = [BLUE, TEAL, GOLD]
METHODS = {"E": "整句", "F": "标记目标", "G": "隐藏目标名"}
LABELS = ["已公开", "未公开", "计划公开", "未知"]


def read(file):
    return json.loads((OUT / file).read_bytes())


def canvas(title, note, n=1, size=(11, 5.6)):
    fig, ax = plt.subplots(1, n, figsize=size)
    fig.subplots_adjust(left=.09, right=.97, bottom=.21, top=.77, wspace=.28)
    fig.text(.055, .91, title, size=19, weight="bold", color=INK)
    fig.text(.055, .842, note, size=11, color="#42627D")
    for a in np.atleast_1d(ax):
        a.spines[:].set_visible(False)
        a.set_axisbelow(True)
        a.grid(axis="y", color="#DFE7EE")
        a.tick_params(length=0, pad=6)
    return fig, ax


def export(fig, key, legend=None):
    path = OUT / "figures"
    path.mkdir(exist_ok=True)
    if legend is not None:
        fig.legend(*legend.get_legend_handles_labels(), loc="lower center", ncol=4, frameon=False)
    fig.savefig(path / f"{key}.png", dpi=300)
    fig.savefig(path / f"{key}.svg", metadata={"Date": None})
    plt.close(fig)


def bars(ax, labels, series):
    for idx, (label, values) in enumerate(series.items()):
        parts = ax.bar(np.arange(len(values)) + (idx-.5)*.36, values, .34, color=COLORS[idx], label=label)
        ax.bar_label(parts, labels=[f"{v:.1%}" for v in values], padding=3, size=9)
    ax.set_xticks(range(len(labels)), labels)
    ax.set_ylim(0, 1.08)
    ax.yaxis.set_major_formatter(PercentFormatter(1, decimals=0))


def main():
    font = next(f for f in ("Microsoft YaHei", "Noto Sans CJK SC", "SimHei", "SimSun")
                if f in font_manager.get_font_names())
    warnings.filterwarnings("error", message="Glyph .*missing.*")
    plt.rcParams.update({"font.family": font, "svg.fonttype": "path", "svg.hashsalt": "10B",
                         "text.color": INK, "axes.unicode_minus": False, "font.size": 11})
    runs = read("seed-results.json")
    summary = read("experiment-summary.json")["best"]
    ref = read("baseline-comparison.json")
    thresholds = read("threshold-analysis.json")
    fig, axes = canvas("01    每轮交叉熵损失", "五个种子的均值    /    训练集 312 次提及，开发集 72 次提及", 3)
    for ax, (k, name) in zip(axes, METHODS.items()):
        histories = [read(f"{k}/{r['seed']}/training-history.json") for r in runs[k]]
        for key, label, color in (("train_loss", "训练", BLUE), ("dev_loss", "开发", GOLD)):
            vals = np.array([[r[key] for r in h] for h in histories]).mean(axis=0)
            ax.plot(range(1, 6), vals, "o-", label=label, color=color, lw=2)
        ax.set_xticks(range(1, 6))
        ax.set_xlabel("轮次")
        ax.set_title(k + "  " + name)
    for ax in axes:
        ax.set_ylim(0, max(a.get_ylim()[1] for a in axes))
    export(fig, "loss", axes[0])
    fig, ax = canvas("02    四类公开状态预测", "A 至 D 为固定规则单次结果，E 至 G 为五个种子的开发集选模均值",
                     size=(12, 5.7))
    bars(ax, ["A 多数类", "B 全句", "C 窗口", "D 分句", "E 整句", "F 标记", "G 隐藏"],
         {name: [ref[k][metric] for k in "ABCDEFG"] for metric, name in
          (("accuracy", "准确率"), ("macro_f1", "Macro-F1"))})
    ax.axvline(3.5, color="#ADBACC", ls="--")
    export(fig, "methods", ax)
    fig, axes = canvas("03    开发集混淆矩阵", "行是真实状态，列是预测状态    /    每格为五个种子的平均提及次数",
                       3, (13, 5.4))
    matrices = [np.mean([r["best"]["matrix"] for r in v], axis=0) for v in runs.values()]
    upper = np.max(matrices)
    for ax, (k, name), mat in zip(axes, METHODS.items(), matrices):
        ax.grid(False)
        ax.set_title(k + "  " + name)
        ax.imshow(mat, vmin=0, vmax=upper, cmap="Blues")
        ax.set_xticks(range(4), LABELS, fontsize=9)
        ax.set_yticks(range(4), LABELS, fontsize=9)
        for (i, j), val in np.ndenumerate(mat):
            ax.text(j, i, f"{val:.1f}", ha="center", va="center", color="white" if val > .55*upper else INK)
    export(fig, "confusion")
    fig, ax = canvas("04    双项目文本的目标关联", "五种子均值    /    每个种子 18 篇双项目文本，共 36 次提及，全部异态")
    bars(ax, [f"{k}  {v}" for k, v in METHODS.items()],
         {label: [summary[k][key]["mean"] for k in METHODS] for key, label in
          (("dual", "逐实体正确"), ("dual_exact", "两个目标均正确"))})
    export(fig, "dual", ax)
    fig, ax = canvas("05    开发集选模的种子差异", "每个点对应一次独立训练的最佳 Macro-F1，同一列使用相同的样本顺序")
    for j, (k, name) in enumerate(METHODS.items()):
        vals = [r["best"]["macro_f1"] for r in runs[k]]
        ax.scatter(np.arange(5)+(j-1)*.13, vals, label=k + "  " + name, color=COLORS[j], s=80)
    ax.set_xticks(range(5), [str(r["seed"]) for r in runs["E"]])
    ax.set_xlabel("随机种子")
    ax.yaxis.set_major_formatter(PercentFormatter(1))
    ax.margins(y=.18)
    export(fig, "seeds", ax)
    fig, axes = canvas("06    提高公开判断阈值的影响", "仅回退原判已公开且低于阈值的提及    /    五种子合计，分数未经校准",
                       2, (12, 5.6))
    for ax, metric, label in zip(axes, ("false_public", "recall"), ("未明确公开判作已公开", "已公开召回率")):
        for j, (k, name) in enumerate(METHODS.items()):
            points = thresholds[k]["pooled"]
            ax.plot([p[metric]["rate"] for p in points], marker="os^"[j], lw=2,
                    label=k + "  " + name, color=COLORS[j])
        ax.set_xticks(range(len(points)), ["原始" if p["cutoff"] is None else f"{p['cutoff']:.2f}"
                                          for p in points], fontsize=9)
        ax.yaxis.set_major_formatter(PercentFormatter(1))
        ax.set_ylim(bottom=0)
        ax.set_title(label)
        ax.set_xlabel("预设阈值")
    export(fig, "thresholds", axes[0])


if __name__ == "__main__":
    main()
