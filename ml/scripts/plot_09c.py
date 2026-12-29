"""从本次分析 JSON 导出中文矢量图和 300 dpi 位图。"""
import json
import os
import warnings

from runtime import ROOT, configure

configure()
OUT = ROOT / "runs/ner-analysis-09c"
os.environ["MPLCONFIGDIR"] = str(ROOT / ".cache" / "matplotlib")
import matplotlib
matplotlib.use("Agg")
from matplotlib import font_manager, pyplot as plt
from matplotlib.ticker import PercentFormatter, FixedLocator, FuncFormatter

INK, BLUE, JADE, GOLD = "#173451", "#3568B1", "#007F78", "#B96922"


def canvas(title, hint, bottom=.16):
    fig, ax = plt.subplots(figsize=(10, 5.6))
    fig.subplots_adjust(left=.11, right=.94, bottom=bottom, top=.76)
    fig.text(.06, .905, title, fontsize=20, weight="bold", color=INK)
    fig.text(.06, .839, hint, fontsize=11, color="#506D81")
    ax.spines[:].set_visible(False)
    ax.set_axisbelow(True)
    ax.tick_params(length=0, pad=8)
    ax.grid(axis="y", color="#DDE6ED")
    return fig, ax


def export(fig, name):
    directory = OUT / "figures"
    directory.mkdir(exist_ok=True)
    fig.savefig(directory / f"{name}.svg", metadata={"Date": None})
    fig.savefig(directory / f"{name}.png", dpi=300)
    plt.close(fig)


def bars(name, title, hint, labels, series):
    fig, ax = canvas(title, hint, .21)
    width = .81 / len(series)
    for i, (label, values) in enumerate(series.items()):
        positions = [j + (i - (len(series)-1)/2) * width for j in range(len(values))]
        rects = ax.bar(positions, values, width * .88, color=[BLUE, JADE, GOLD][i], label=label)
        ax.bar_label(rects, labels=[f"{v:.1%}" for v in values], fontsize=9, padding=4)
    ax.set_xticks(range(len(labels)), labels)
    ax.set_ylim(0, 1.12)
    ax.yaxis.set_major_formatter(PercentFormatter(1, decimals=0))
    ax.legend(loc="upper center", bbox_to_anchor=(.5, -.15), ncol=len(series), frameon=False)
    export(fig, name)


def main():
    font = next((f for f in ("Microsoft YaHei", "Noto Sans CJK SC", "SimHei", "SimSun")
                 if f in font_manager.get_font_names()), None)
    if not font:
        raise RuntimeError("需要可用的中文字体")
    warnings.filterwarnings("error", message="Glyph .*missing.*")
    plt.rcParams.update({"font.family": font, "svg.fonttype": "path", "svg.hashsalt": "09C",
                         "text.color": INK, "xtick.color": INK, "ytick.color": INK,
                         "axes.unicode_minus": False, "font.size": 11})
    scores = json.loads((OUT / "baseline-comparison.json").read_bytes())
    history = json.loads((ROOT / "runs/ner-baseline/training-history.json").read_bytes())
    seeds = json.loads((OUT / "seed-results.json").read_bytes())
    print(font)
    fig, ax = canvas("01    训练与开发损失", "种子 42    /    有效 token 平均交叉熵，纵轴为对数刻度")
    epochs = [r["epoch"] for r in history]
    for key, label, color in (("train_loss", "训练", BLUE), ("dev_loss", "开发", GOLD)):
        vals = [r[key] for r in history]
        ax.plot(epochs, vals, "o-", color=color, lw=2.6, ms=7, label=label)
        ax.annotate(f"{vals[-1]:.4f}", (epochs[-1], vals[-1]), (10, -4),
                    textcoords="offset points", color=color)
    ax.set_yscale("log")
    ax.yaxis.set_major_locator(FixedLocator([.005, .01, .025, .05, .1, .25, .5, 1]))
    ax.yaxis.set_major_formatter(FuncFormatter(lambda x, pos: f"{x:g}"))
    ax.minorticks_off()
    ax.set_xticks(epochs)
    ax.set_xlim(.9, 5.5)
    ax.set_xlabel("训练轮次")
    ax.legend(frameon=False, ncol=2)
    export(fig, "loss")
    bars("project", "02    科研项目名称识别", "94 条开发文本    /    72 次项目提及，按完整区间严格匹配",
         ["A  固定词尾", "B  引号及书名号", "C  原始解码", "D  BIO 约束"],
         {title: [scores["project"][k][metric] for k in "ABCD"]
          for metric, title in (("precision", "精确率"), ("recall", "召回率"), ("f1", "F1"))})
    kinds = ["PERSON", "ORGANIZATION", "PROJECT"]
    bars("classes", "03    各实体类型的 F1", "原始最佳模型    /    两种方法共享同一份 logits",
         [f"{title}  (n={scores['C']['classes'][kind]['support']})"
          for kind, title in zip(kinds, ("人名", "组织机构", "科研项目"))],
         {title: [scores[k]["classes"][t]["f1"] for t in kinds]
          for k, title in (("C", "原始解码"), ("D", "BIO 约束"))})
    fig, ax = canvas("04    不同随机种子的开发集 Micro-F1",
                     "每次均取开发集最优轮次    /    虚线为均值，色带为均值上下一个样本标准差")
    runs = seeds["runs"]
    mean, std = (seeds["summary"]["micro"][k] for k in ("mean", "std"))
    ax.axhspan(mean - std, mean + std, color="#E0F1F0")
    ax.axhline(mean, ls="--", color=JADE)
    for i, r in enumerate(runs):
        val = r["micro"]
        ax.plot(i, val, "o", ms=11, color=BLUE)
        ax.annotate(f"{val:.2%}", (i, val), (0, 12), ha="center", textcoords="offset points")
    ax.set_ylim(.85, 1)
    ax.set_xlim(-.5, len(runs)-.5)
    ax.set_xticks(range(len(runs)), [str(r["seed"]) for r in runs])
    ax.yaxis.set_major_formatter(PercentFormatter(1, decimals=0))
    ax.set_xlabel("随机种子")
    export(fig, "seeds")
    dist = sorted(scores["errors"].items(), key=lambda x: -x[1])
    fig, ax = canvas("05    原始解码错误归因",
                     f"{scores['error_texts']} 条错误文本    /    {sum(v for _, v in dist)} 个诊断事件，拆分或合并按一组计")
    fig.subplots_adjust(left=.18)
    ax.grid(False)
    ax.grid(axis="x", color="#DDE6ED")
    rects = ax.barh([k for k, _ in dist], [v for _, v in dist], color=BLUE, height=.63)
    ax.invert_yaxis()
    ax.bar_label(rects, padding=7)
    ax.set_xticks(range(1 + max(v for _, v in dist)))
    ax.set_xlim(0, max(v for _, v in dist) + .5)
    export(fig, "errors")


if __name__ == "__main__":
    main()
