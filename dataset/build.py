"""合成批次命令入口。生成、核对和分层抽样均不写入人工意见。"""
import argparse
import hashlib
import json
import sys
from pathlib import Path

import checks
from generator import VERSIONS, generate

DEFAULT = Path(__file__).with_name("batch-01")


def select(rows, metadata):
    """定向分层，不拆项目对照组。选项固定在家族和变体上，不依赖打乱后的行号。"""
    index = {m["id"]: (m["family"], m["variant"]) for m in metadata}
    lookup = {index[row["id"]]: row for row in rows}
    keys = [(f"single-{n:02}", v) for n in (1, 8) for v in range(1, 5)]
    keys += [(f"dual-{n:02}", v) for n in (5, 6, 8, 12) for v in (1, 2)]
    keys += [("case-01", 1), ("case-01", 2), ("case-04", 3), ("case-12", 4),
             ("case-01", 5), ("case-02", 5), ("case-05", 5), ("case-07", 7)]
    if metadata[0]["version"] == VERSIONS[2]:
        keys = [(f"b02-single-{n:02}", v) for n in (1, 4, 12) for v in range(1, 5)]
        keys += [(f"b02-dual-{n:02}", v) for n in (2, 7, 11, 18, 24) for v in (1, 2)]
        keys += [("b02-case-01", 1), ("b02-case-04", 3), ("b02-case-08", 3), ("b02-case-12", 4),
                 ("b02-case-01", 5), ("b02-case-02", 6), ("b02-case-03", 6), ("b02-case-04", 7),
                 ("b02-case-05", 5), ("b02-case-09", 7)]
    return [lookup[key] for key in keys]


def checklist(rows, metadata, digest):
    labels = {"single": "单项目", "dual": "双项目", "other": "非项目实体", "negative": "无目标实体"}
    meta = {m["id"]: m for m in metadata}
    sample = select(rows, metadata)
    stage = metadata[0]["version"].split(".")[0]
    lines = [f"# {stage} 离线复核清单 · {len(sample)} 条合成候选", "", f"候选文件 SHA-256 `{digest}`。", "",
             "请另存本地副本记录意见。先读原文，独立判断实体和每次项目提及的状态，再核对候选标注。",
             "区间为零基码点 [start,end)。所有条目均待复核，勾选代表已检查，不代表同意标注。", ""]
    for i, row in enumerate(sample, 1):
        uid = row["id"]
        m = meta[uid]
        lines += [f"## {i:02} · {labels[m['category']]} · {m['family']} · {uid}", "",
                  row["text"], "", "<details><summary>查看候选标注</summary>", ""]
        for e in row["entities"]:
            lines.append(f"- [{e['start']},{e['end']}) {e['surface']} · {e['type']}"
                         + (" · " + e["disclosure"] if "disclosure" in e else ""))
        if not row["entities"]:
            lines.append("无目标实体")
        lines += ["", "</details>", "", "- [ ] 待复核　结论与修改意见 __________", ""]
    return "\n".join(lines)


def encode(value):
    return (json.dumps(value, sort_keys=True, ensure_ascii=False, separators=(",", ":")) + "\n").encode()


def artifacts(rows, metadata, batch=1):
    stats = checks.validate(rows, metadata, batch)
    reference = checks.pilot()
    if batch == 2:
        prior = verify(DEFAULT)
        earlier = [json.loads(line) for line in prior["candidates.jsonl"].splitlines()]
        previous = [json.loads(line) for line in prior["metadata.jsonl"].splitlines()]
        reference += earlier
        checks.check_links(rows, metadata, reference, previous)
        stats["references"] = {"pilot": len(reference) - len(earlier), "batch-01": len(earlier)}
    comparison = checks.compare(rows, reference, {m["id"]: m["contrast"] for m in metadata})
    if any(comparison["normalized"].values()):
        raise ValueError(f"发现重复对，原文 {comparison['raw']}，规范化 {comparison['normalized']}")
    result = {"candidates.jsonl": b"".join(map(encode, rows)), "metadata.jsonl": b"".join(map(encode, metadata))}
    hashes = {name: hashlib.sha256(data).hexdigest() for name, data in result.items()}
    report = dict(samples=len(rows), sha256=hashes, **stats, **comparison)
    result["report.json"] = (json.dumps(report, ensure_ascii=False, sort_keys=True, indent=2) + "\n").encode()
    result["review.md"] = checklist(rows, metadata, hashes["candidates.jsonl"]).encode()
    return result


def write(directory, seed=None, batch=1):
    directory.mkdir(parents=True, exist_ok=True)
    if any(directory.iterdir()):
        raise FileExistsError("输出目录非空，请指定新的空目录，已有数据和复核意见均未改动")
    files = artifacts(*generate(seed, batch), batch)
    for name, data in files.items():
        with (directory / name).open("xb") as output:
            output.write(data)
    return files


def verify(directory, batch=None):
    def read(name):
        return [json.loads(line) for line in (directory / name).read_bytes().decode("utf-8").splitlines()]

    meta = read("metadata.jsonl")
    if batch is None:
        checks.require(meta and isinstance(meta[0], dict), "缺少批次元数据")
        batch = next((key for key, version in VERSIONS.items() if version == meta[0].get("version")), None)
        checks.require(batch is not None, "未知批次版本")
    files = artifacts(read("candidates.jsonl"), meta, batch)
    for name, data in files.items():
        checks.require((directory / name).read_bytes() == data, name + " 内容或字节编码不符")
    return files


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="command", required=True)
    for name in ("generate", "check", "sample"):
        command = commands.add_parser(name)
        command.add_argument("--out", type=Path)
        command.add_argument("--batch", type=int, choices=VERSIONS)
        if name == "generate":
            command.add_argument("--seed", type=int)
    args = parser.parse_args()
    try:
        batch = args.batch or 1
        directory = args.out or DEFAULT.with_name(f"batch-{batch:02}")
        files = write(directory, args.seed, batch) if args.command == "generate" else verify(directory, args.batch)
    except (OSError, ValueError) as error:
        parser.error(str(error))
    if args.command == "sample":
        sys.stdout.buffer.write(files["review.md"])
    else:
        report = json.loads(files["report.json"])
        pairs = report.pop("near")
        report.update(near_pairs=len(pairs), intentional=sum(p["intentional"] for p in pairs))
        print(json.dumps(report, indent=2))


if __name__ == "__main__":
    main()
