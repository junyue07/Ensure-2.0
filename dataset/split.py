"""从两个已验证的合成批次和本地复核决定生成开发切分，产物仅供本地使用。"""
import argparse
import hashlib
import json
import math
from collections import Counter
from pathlib import Path

import build
import checks
import review
from grouping import ALGORITHM, Sample, audit, plan
from templates import STATES

RUNS = review.ROOT / "runs"
BATCHES = ("batch-01", "batch-02")
DEFAULT_OUT = RUNS / "split-08d"


def digest(data):
    return hashlib.sha256(data).hexdigest()


def pretty(value):
    return (json.dumps(value, ensure_ascii=False, sort_keys=True, indent=2) + "\n").encode()


def load_inputs(paths):
    samples, inputs = [], {}
    for batch in BATCHES:
        directory = review.ROOT / batch
        files = build.verify(directory)
        raw = paths[batch].read_bytes()
        _, statuses = review.parse_review(raw, review.manifest_for_files(batch, files))
        inputs[batch] = {name: digest(data) for name, data in files.items()}
        inputs[batch]["review_sha256"] = digest(raw)
        metadata = {m["id"]: m for m in map(json.loads, files["metadata.jsonl"].splitlines())}
        for row in map(json.loads, files["candidates.jsonl"].splitlines()):
            uid = row["id"]
            samples.append(Sample(batch, row, metadata[uid], statuses[uid]))
    return samples, inputs


def distribution(values, keys):
    counts = Counter(values)
    return {key: counts[key] for key in keys}


def names(samples, kind):
    return {checks.normalize(e["surface"]) for s in samples for e in s.row["entities"] if e["type"] == kind}


def describe(samples, assignments, total):
    lengths = sorted(len(s.row["text"]) for s in samples)
    groups = Counter(assignments[s.uid]["group"] for s in samples)
    entities = [e for s in samples for e in s.row["entities"]]
    n = len(samples)
    return dict(samples=n, ratio=round(n / total, 6),
                batches=distribution((s.batch for s in samples), BATCHES),
                categories=distribution((s.meta["category"] for s in samples), checks.QUOTAS),
                entities=distribution((e["type"] for e in entities), checks.TYPES),
                distinct_names={kind: len(names(samples, kind)) for kind in checks.TYPES},
                disclosure=distribution((e["disclosure"] for e in entities if e["type"] == "PROJECT"), STATES),
                review=distribution((s.status for s in samples), review.STATES),
                length=dict(mean=round(sum(lengths) / n, 2), max=max(lengths),
                            p50=lengths[math.ceil(n * .50) - 1], p95=lengths[math.ceil(n * .95) - 1]),
                groups=len(groups), max_group=max(groups.values()))


def rows_bytes(samples):
    # 仅 text 可作为预测输入。标签和人工复核状态保留在独立字段，不拼入正文。
    return b"".join(build.encode(dict(s.row, batch=s.batch, annotation_source="synthetic_template",
                                     review_status=s.status)) for s in samples)


def checklist(dev, isolated):
    todo = [s for s in dev if s.status == "pending"]
    lines = ["# 开发集待复核清单", "", f"尚待确认 {len(todo)} 条，另有 {len(isolated)} 条待修改隔离。",
             "请在离线复核页分别载入原批次候选、已有进度和同目录的 split-manifest.json，按 ID 核对。",
             "本清单仅记录生成时的状态。导出进度后重新生成切分以更新统计。", ""]
    for batch in BATCHES:
        items = [s for s in todo if s.batch == batch]
        lines += [f"## {batch} · {len(items)} 条", ""]
        for s in items:
            lines.append(f"- [ ] \x60{s.uid}\x60　{s.row['text']}")
        lines.append("")
    if isolated:
        lines += ["## 已隔离，不用于评估", ""]
        lines.extend(f"- {s.batch} · {s.uid}" for s in isolated)
    return ("\n".join(lines).rstrip() + "\n").encode()


def markdown(report):
    a, b = report["train"], report["dev"]
    lines = ["# 08D 开发切分报告", "", f"算法 {ALGORITHM}，种子 {report['seed']}。按关联闭包分配，复核状态不参与分组。",
             "原文按 Unicode 码点计数。P50 和 P95 采用最近秩法，比例以未隔离的样本数为分母。", "",
             "| 指标 | train | dev |", "| --- | ---: | ---: |",
             f"| 样本 | {a['samples']} | {b['samples']} |",
             f"| 占比 | {a['ratio']:.2%} | {b['ratio']:.2%} |"]
    for field, label in (("batches", "来源"), ("categories", "类别"), ("entities", "实体提及"),
                         ("distinct_names", "不同名称"), ("disclosure", "披露状态"),
                         ("review", "复核"), ("length", "长度")):
        for key in a[field]:
            lines.append(f"| {label} · {key} | {a[field][key]} | {b[field][key]} |")
    for key, label in (("groups", "组数"), ("max_group", "最大组")):
        lines.append(f"| {label} | {a[key]} | {b[key]} |")
    lines += ["", "## 跨集合检查", "",
              "强约束覆盖隔离前全部样本。人员和机构仅报告未隔离样本的规范化名称交集。", ""]
    for key, count in {**report["overlap"], **report["name_overlap"]}.items():
        lines.append(f"- {key}　{count}")
    lines += ["", f"隔离 {len(report['quarantine'])} 条。候选区间、原文及码点切片校验通过。",
              "开发集全部确认。" if report["dev_ready"] else "**开发集尚未全部确认，不能用于正式评估。**",
              "仅允许 text 作为 NER 预测输入。来源、分组、分配、复核与答案字段均不得作为特征。"]
    return ("\n".join(lines) + "\n").encode()


def artifacts(samples, inputs, seed=42):
    checks.require(all(s.status in review.STATES for s in samples), "未知复核状态")
    assignments, reasons = plan(samples, seed)
    overlap = audit(samples, assignments)
    # 先固定全体分配，再隔离待修改项。即使中间节点被移除也不改变关联闭包。
    sides = {"train": [], "dev": []}
    quarantine = []
    for s in sorted(samples, key=lambda s: (s.batch, s.uid)):
        if s.status == "revise":
            quarantine.append(s)
        else:
            sides[assignments[s.uid]["split"]].append(s)
    checks.require(all(sides.values()), "隔离待修改样本后至少一个集合为空，停止导出")
    train, dev = sides.values()
    dev_isolated = [s for s in quarantine if assignments[s.uid]["split"] == "dev"]
    eligible = len(train) + len(dev)
    membership = digest(build.encode(assignments))
    report = dict(algorithm=ALGORITHM, seed=seed, assignment_sha256=membership,
                  train=describe(train, assignments, eligible), dev=describe(dev, assignments, eligible),
                  overlap=overlap, name_overlap={k: len(names(train, k) & names(dev, k))
                                                for k in ("PERSON", "ORGANIZATION")},
                  review=distribution((s.status for s in samples), review.STATES),
                  quarantine=[s.uid for s in quarantine],
                  dev_ready=not dev_isolated and all(s.status == "ok" for s in dev))
    outputs = {"train.jsonl": rows_bytes(train), "dev.jsonl": rows_bytes(dev),
               "split-report.json": pretty(report), "split-report.md": markdown(report),
               "dev-review.md": checklist(dev, dev_isolated)}
    manifest = dict(schema="ensure-split-1", algorithm=ALGORITHM, seed=seed, inputs=inputs,
                    assignment_sha256=membership, assignments=assignments, shared_keys_by_group=reasons,
                    quarantine=report["quarantine"], outputs={k: digest(v) for k, v in outputs.items()})
    outputs["split-manifest.json"] = pretty(manifest)
    return outputs


def save(files, directory, verify=False):
    if verify:
        for name, data in files.items():
            checks.require((directory / name).read_bytes() == data, name + " 与重新计算结果不一致")
        return
    directory.mkdir(parents=True, exist_ok=True)
    if any(directory.iterdir()):
        raise FileExistsError("输出目录非空，请另选空目录或使用 --check")
    for name, data in files.items():
        with (directory / name).open("xb") as output:
            output.write(data)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--seed", type=int, default=42)
    parser.add_argument("--out", type=Path, default=DEFAULT_OUT)
    parser.add_argument("--check", action="store_true", help="只读重算，并核对所有输出字节")
    for i, batch in enumerate(BATCHES, 1):
        parser.add_argument(f"--review{i}", type=Path, default=RUNS / f"review-{batch}.json")
    args = parser.parse_args()
    try:
        data, inputs = load_inputs(dict(zip(BATCHES, (args.review1, args.review2))))
        files = artifacts(data, inputs, args.seed)
        save(files, args.out, args.check)
        print(files["split-report.json"].decode(), end="")
    except (ValueError, OSError) as error:
        parser.error(str(error))


if __name__ == "__main__":
    main()
