"""只读校验本地人工决定。清单和候选以仓库生成的数据为准，不从决定文件推导。"""
import argparse
import hashlib
import json
import re
from collections import Counter
from pathlib import Path

import build
from checks import require

ROOT = Path(__file__).resolve().parent
SCHEMA = "ensure-review-1"
STATES = ("pending", "ok", "revise")


def unique_object(pairs):
    result = {}
    for key, value in pairs:
        require(key not in result, "复核文件含重复属性")
        result[key] = value
    return result


def manifest(directory):
    return manifest_for_files(directory.name, build.verify(directory))


def manifest_for_files(batch, files):
    """让校验和切分消费同一份已验证的候选字节。"""
    raw = files["candidates.jsonl"]
    ids = [json.loads(line)["id"] for line in raw.splitlines()]
    sample = re.findall(r"^## .+ · ([a-z0-9-]+)$", files["review.md"].decode(), re.MULTILINE)
    require(sample and len(set(sample)) == len(sample) and set(sample) <= set(ids), "抽样清单 ID 错误")
    return dict(batch=batch, candidates_sha256=hashlib.sha256(raw).hexdigest(),
                count=len(ids), sample_ids=sample), set(ids)


def validate(review, manifest_data):
    info, ids = manifest_data
    require(isinstance(review, dict) and set(review) == {"schema", "candidates_sha256", "sample_ids", "decisions"}
            and review["schema"] == SCHEMA, "复核 schema 不符")
    require(review["candidates_sha256"] == info["candidates_sha256"], "候选 SHA-256 不匹配")
    require(review["sample_ids"] == info["sample_ids"], "抽样 ID 或顺序不匹配")
    decisions = review["decisions"]
    require(isinstance(decisions, dict) and set(decisions) == ids, "复核记录须逐条覆盖本批候选 ID，未复核项应显式为 pending")
    sample = set(info["sample_ids"])
    counts = {name: Counter(dict.fromkeys(STATES, 0)) for name in ("all", "sample", "outside")}
    for uid, record in decisions.items():
        require(isinstance(record, dict) and set(record) == {"status", "note"} and record["status"] in STATES
                and isinstance(record["note"], str), "复核记录格式或状态错误")
        counts["all"][record["status"]] += 1
        counts["sample" if uid in sample else "outside"][record["status"]] += 1
    return counts


def read_review(path, directory):
    if not path.is_file():
        raise ValueError("未找到本地复核文件，未导入任何决定")
    return parse_review(path.read_bytes(), manifest(directory))[0]


def parse_review(raw, manifest_data):
    data = json.loads(raw.decode("utf-8-sig"), object_pairs_hook=unique_object)
    counts = validate(data, manifest_data)
    return counts, {uid: record["status"] for uid, record in data["decisions"].items()}


def browser_manifest():
    # 仅提供公开的合成批次标识、候选摘要和抽样 ID。禁止读取或打包本地决定。
    known = [manifest(ROOT / name)[0] for name in ("batch-01", "batch-02")]
    return "const batches = " + json.dumps(known, indent=2) + ";\n"


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("file", nargs="?", type=Path)
    parser.add_argument("--batch", default=ROOT / "batch-01", type=Path)
    parser.add_argument("--manifest", action="store_true", help="仅打印浏览器所需的公开批次索引")
    args = parser.parse_args()
    try:
        if args.manifest:
            print(browser_manifest(), end="")
            return
        result = read_review(args.file or ROOT / "runs" / f"review-{args.batch.name}.json", args.batch)
    except (ValueError, OSError) as error:
        parser.error(str(error))
    print(json.dumps(result, indent=2))


if __name__ == "__main__":
    main()
