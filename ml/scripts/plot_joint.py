"""10C 实测图表。复用 10B 画布，输出仅写入本阶段。"""
import warnings

from plot_context import canvas, plt, font_manager, np, INK, BLUE, TEAL, GOLD, PercentFormatter
from report_joint import OUT, read, GROUPS


def export(fig, name, ax=None):
    directory = OUT / "figures"
    directory.mkdir(exist_ok=True)
    if ax is not None:
        fig.legend(*ax.get_legend_handles_labels(), ncol=4, loc="lower center", frameon=False)
    fig.savefig(directory / (name+".svg"), metadata={"Date": None})
    fig.savefig(directory / (name+".png"), dpi=300)
    plt.close(fig)


def grouped(ax, names, values, floor=0):
    width = .8/len(values)
    for i, (label, data) in enumerate(values.items()):
        ax.bar(np.arange(len(names))+(i-(len(values)-1)/2)*width, data, width*.95,
               label=label, color=[BLUE, TEAL, GOLD, "#77548A"][i])
    ax.set_xticks(range(len(names)), names)
    ax.set_ylim(floor, 1.04)
    ax.yaxis.set_major_formatter(PercentFormatter(1, decimals=0))


def main():
    font = next(f for f in ("Microsoft YaHei", "Noto Sans CJK SC", "SimHei", "SimSun")
                if f in font_manager.get_font_names())
    warnings.filterwarnings("error", message="Glyph .*missing.*")
    plt.rcParams.update({"font.family": font, "svg.fonttype": "path", "svg.hashsalt": "10C",
                         "text.color": INK, "axes.unicode_minus": False, "font.size": 11})
    metrics, pos, risk, bench = map(read, ("joint-metrics", "position-analysis", "masking-risk", "inference-benchmark"))
    fig, ax = canvas("01    项目区间和公开状态联合识别", "种子 42    /    94 篇开发文本，72 个目标    /    人工边界仅作参考")
    grouped(ax, [k+" "+v for k, v in GROUPS.items()], {name: [r["joint"][k] for r in metrics.values()]
            for k, name in zip(("precision", "recall", "f1"), ("精确率", "召回率", "F1"))})
    export(fig, "joint", ax)
    fig, ax = canvas("02    联合错误的互斥归因", "仅统计未严格命中的真实提及    /    不含多报    /    每组共有 72 次真实提及")
    names = ["仅状态错", "边界错状态对", "边界与状态错", "漏检", "类型错", "合并或拆分"]
    for i, k in enumerate("CDEF"):
        parts = ax.bar(np.arange(len(names))+(i-1.5)*.2,
                       [metrics[k]["diagnosis"].get(n, 0) for n in names], .19,
                       label=k+" "+GROUPS[k], color=[BLUE, TEAL, GOLD, "#77548A"][i])
        ax.bar_label(parts, labels=[str(int(b.get_height())) if b.get_height() else "" for b in parts], padding=2)
    ax.set_xticks(range(len(names)), names)
    ax.margins(y=.18)
    ax.set_ylabel("提及数")
    export(fig, "errors", ax)
    fig, ax = canvas("03    同一开发集上的两个目标位置", "18 篇均为异态    /    人工边界    /    五种子重复观测同一批文本")
    grouped(ax, ["F 种子 42", "F 五种子", "G 种子 42", "G 五种子"],
            {name: [pair[i]["accuracy"]["rate"] for d in pos["stats"].values()
                    for pair in (d["per_seed"]["42"], d["pooled"])] for i, name in enumerate(("第一目标", "第二目标"))})
    export(fig, "position", ax)
    fig, axes = canvas("04    完整遮蔽与公开信息保留", "保护目标 53 次，已公开项目 19 次    /    S3 展示全部预设值    /    S4 为全文遮蔽",
                       2, (14, 6))
    for ax, points, title in zip(axes, risk.values(), ("原始解码", "约束解码")):
        grouped(ax, [str(p["cutoff"]) if p["cutoff"] else p["policy"] for p in points],
                {name: [p[k]["rate"] for p in points] for name, k in (("完整遮蔽", "full"), ("公开保留", "retained"))})
        ax.set_title(title)
    export(fig, "masking", axes[0])
    fig, axes = canvas("05    公开分数阈值与残留风险", "仅回退原判已公开的项目    /    分数未经校准    /    无法补回 NER 遗漏的字符",
                       2, (12, 5.8))
    for ax, title, key in zip(axes, ("未完整遮蔽的项目数", "正确保留的公开项目数"), ("full", "retained")):
        for mode, name, color in (("raw", "原始", BLUE), ("bio", "约束", TEAL)):
            points = risk[mode][1:-1]
            ax.plot([p[key]["d"]-p[key]["n"] if key == "full" else p[key]["n"] for p in points],
                    label=name, color=color, marker="o" if mode == "raw" else "x", ls="-" if mode == "raw" else "--")
        ax.set_xticks(range(len(points)), ["无"]+[str(p["cutoff"]) for p in points[1:]], fontsize=9)
        ax.set_ylim(bottom=0)
        ax.set_title(title)
    export(fig, "thresholds", axes[0])
    fig, axes = canvas("06    GPU 级联推理", "每组预热 10 批，测量 500 批    /    BIO 约束与 G    /    每篇双项目一次提交两个目标",
                       2, (12, 5.8))
    for i, name in enumerate(("无项目", "单项目", "双项目")):
        rows = [r for r in bench["gpu"]["rows"] if r["mode"]=="joint" and r["projects"] == i]
        for ax, data in zip(axes, ([r["batch_ms"]["total"]["p50"] for r in rows], [r["texts_per_s"] for r in rows])):
            ax.plot([r["batch"] for r in rows], data, color=[BLUE, TEAL, GOLD][i], label=name, marker="os^"[i])
    for ax, title in zip(axes, ("每批 P50 延迟（毫秒）", "吞吐量（篇/秒）")):
        ax.set_title(title)
        ax.set_xticks([1, 4, 8, 16])
        ax.set_xlabel("每批文本数")
        ax.set_ylim(bottom=0)
    export(fig, "benchmark", axes[0])


if __name__ == "__main__":
    main()
