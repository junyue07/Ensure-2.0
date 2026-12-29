"""10C 位置分层与独立待复核对照。只读开发集和历史预测。"""
from evaluate_joint import OUT, Joint, CONTEXT, read, records, write, dev_data, require_cuda
from context_data import by_source
from context_model import classify_targets
from joint_position import controls, describe, position_stats, rename, summarize, swap


def case(uid, text, targets, states, source):
    moved, reason = swap(text, targets)
    names = [text[a:b] for a, b in targets]
    if moved and [moved[0][a:b] for a, b in moved[1]] != names:
        raise ValueError("移动后的名称与来源不符")
    variants = dict(original=(text, targets), rename=rename(text, targets, names[::-1]))
    if moved:
        variants["swap"] = moved
    return dict(id=uid, source=source, expected=states, variants=variants, skip=reason, outputs={})


def review(cases):
    path = OUT / "position-review.md"
    lines = ["# 位置和名称对照复核", "", "全部待人工确认，不计入开发指标。请核对状态与分句绑定、等义性及指代。"
             "交换按原项目追踪，替名按原分句追踪。", ""]
    for c in cases:
        lines.extend([f"## {c['id']} · {c['source']}", ""])
        for k, title in (("original", "原文"), ("swap", "完整位置交换"), ("rename", "仅对调名称")):
            if k not in c["variants"]:
                lines.append(f"- 暂不交换。{c['skip']}")
                continue
            text, targets = c["variants"][k]
            labels = " / ".join(f"{text[a:b]} [{a},{b}) {s}" for (a, b), s in zip(targets, c["expected"]))
            lines.append(f"- [ ] {title}　{text}　**{labels}**")
        lines.extend(["", "复核意见　", ""])
    content = "\n".join(lines)
    if path.exists() and path.read_text(encoding="utf8") != content:
        raise ValueError("已有复核文件发生变化，拒绝覆盖")
    if not path.exists():
        path.write_text(content, encoding="utf8")


def main():
    _, items, cfg = dev_data()
    groups = [g for g in by_source(items) if len(g) == 2]
    detail = [describe(g) for g in groups]
    stats = {}
    for method in "FG":
        all_pairs, per_seed = [], {}
        for seed in cfg["seeds"]:
            saved = records(CONTEXT / method / str(seed) / "predictions.jsonl")
            if any(any(p[k] != v for k, v in m.items()) for m, p in zip(items, saved, strict=True)):
                raise ValueError("历史预测样本不一致")
            pairs = [p for p in by_source(saved) if len(p) == 2]
            all_pairs.extend(pairs)
            per_seed[seed] = position_stats(pairs)
            for row, (a, b) in zip(detail, pairs, strict=True):
                row.setdefault(method, {})[seed] = dict(
                    predictions=[p["prediction"] for p in (a, b)], scores=[a["scores"], b["scores"]],
                    second_minus_first={k: b["scores"][k]-v for k, v in a["scores"].items()},
                    gold_score_gap=b["scores"][b["disclosure"]]-a["scores"][a["disclosure"]])
        stats[method] = dict(per_seed=per_seed, pooled=position_stats(all_pairs))
    cases = [case(g[0]["source_sample_id"], g[0]["text"],
                  [(m["target_start"], m["target_end"]) for m in g],
                  [m["disclosure"] for m in g], "开发文本衍生") for g in groups]
    cases.extend(case(*args, "合成同态" if args[-1][0] == args[-1][1] else "合成异态") for args in controls())
    diagnostic = OUT / "diagnostics"
    diagnostic.mkdir(parents=True, exist_ok=True)
    review(cases)
    engine = Joint(require_cuda())
    summary = {}
    for method in "FG":
        for c in cases:
            c["outputs"][method] = {k: classify_targets(*engine.context[method], text, offsets)
                                     for k, (text, offsets) in c["variants"].items()}
        summary[method] = {}
        for source in ("开发文本衍生", "合成同态", "合成异态", "全部"):
            summary[method][source] = {v: summarize([c for c in cases if v in c["variants"]
                                        and (source == "全部" or c["source"] == source)], method, v)
                                        for v in ("swap", "rename")}
    write(diagnostic / "pending.json", cases)
    write(OUT / "position-analysis.json", dict(dev=detail, stats=stats, pending=summary))
    print(len(groups), "dual", len(cases), "pending", sum(not c["skip"] for c in cases), "swaps")


if __name__ == "__main__":
    main()
