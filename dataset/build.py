"""08B 命令入口。生成、核对和分层抽样均不写入人工意见。"""
import argparse
import hashlib
import json
import sys
from pathlib import Path

import checks
from generator import SEED, generate

DEFAULT = Path(__file__).with_name("batch-01")


def select(rows, metadata):
    """定向分层，不拆项目对照组。选项固定在家族和变体上，不依赖打乱后的行号。"""
    index = {m["id"]: (m["family"], m["variant"]) for m in metadata}
    lookup = {index[row["id"]]: row for row in rows}
    keys = [(f"single-{n:02}", v) for n in (1, 8) for v in range(1, 5)]
    keys += [(f"dual-{n:02}", v) for n in (5, 6, 8, 12) for v in (1, 2)]
    keys += [("case-01", 1), ("case-01", 2), ("case-04", 3), ("case-12", 4),
             ("case-01", 5), ("case-02", 5), ("case-05", 5), ("case-07", 7)]
    return [lookup[key] for key in keys]


def checklist(rows, metadata, digest):
    labels = {"single": "单项目", "dual": "双项目", "other": "非项目实体", "negative": "无目标实体"}
    meta = {m["id"]: m for m in metadata}
    lines = ["# 08B 离线复核清单 · 24 条合成候选", "", f"候选文件 SHA-256 `{digest}`。", "",
             "请另存本地副本记录意见。先读原文，独立判断实体和每次项目提及的状态，再核对候选标注。",
             "区间为零基码点 [start,end)。所有条目均待复核，勾选代表已检查，不代表同意标注。", ""]
    for i, row in enumerate(select(rows, metadata), 1):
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


def artifacts(rows, metadata):
    stats = checks.validate(rows, metadata)
    comparison = checks.compare(rows, checks.pilot(), {m["id"]: m["contrast"] for m in metadata})
    if any(comparison["normalized"].values()):
        raise ValueError(f"发现重复对，原文 {comparison['raw']}，规范化 {comparison['normalized']}")
    result = {"candidates.jsonl": b"".join(map(encode, rows)), "metadata.jsonl": b"".join(map(encode, metadata))}
    hashes = {name: hashlib.sha256(data).hexdigest() for name, data in result.items()}
    report = dict(samples=len(rows), sha256=hashes, **stats, **comparison)
    result["report.json"] = (json.dumps(report, ensure_ascii=False, sort_keys=True, indent=2) + "\n").encode()
    result["review.md"] = checklist(rows, metadata, hashes["candidates.jsonl"]).encode()
    return result


def write(directory, seed=SEED):
    directory.mkdir(parents=True, exist_ok=True)
    if any(directory.iterdir()):
        raise FileExistsError("输出目录非空，请指定新的空目录，已有数据和复核意见均未改动")
    files = artifacts(*generate(seed))
    for name, data in files.items():
        with (directory / name).open("xb") as output:
            output.write(data)
    return files


def verify(directory):
    def read(name):
        return [json.loads(line) for line in (directory / name).read_bytes().decode("utf-8").splitlines()]

    files = artifacts(read("candidates.jsonl"), read("metadata.jsonl"))
    for name, data in files.items():
        checks.require((directory / name).read_bytes() == data, name + " 内容或字节编码不符")
    return files


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="command", required=True)
    for name in ("generate", "check", "sample"):
        command = commands.add_parser(name)
        command.add_argument("--out", type=Path, default=DEFAULT)
        if name == "generate":
            command.add_argument("--seed", type=int, default=SEED)
    args = parser.parse_args()
    try:
        files = write(args.out, args.seed) if args.command == "generate" else verify(args.out)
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
