"""两批合成候选的描述统计。词尾扫描只接收原文，不调用模板或读取标签。"""
import argparse
import json
from collections import Counter
from pathlib import Path

from checks import check_row, require
from templates import STATES

ROOT = Path(__file__).resolve().parent
SUFFIXES = ("计划", "工程", "课题")
KEYWORDS = ("首次", "第一次", "尚未", "内部", "公开", "计划", "拟于")
BANDS = ((2, 4), (5, 8), (9, 16), (17, 64))


def scan(text):
    return {("PROJECT", i - 2, i + 2) for i in range(2, len(text) - 1)
            if text[i:i + 2] in SUFFIXES}


def ratio(n, d):
    return round(n / d, 8) if d else None


def baseline(rows):
    tp = fp = fn = 0
    for row in rows:
        predicted = scan(row["text"])
        gold = {(e["type"], e["start"], e["end"]) for e in row["entities"] if e["type"] == "PROJECT"}
        tp += len(predicted & gold)
        fp += len(predicted - gold)
        fn += len(gold - predicted)
    return dict(tp=tp, fp=fp, fn=fn, precision=ratio(tp, tp + fp), recall=ratio(tp, tp + fn),
                f1=ratio(2 * tp, 2 * tp + fp + fn))


def frequencies(values):
    return dict(sorted(Counter(values).items()))


def describe(rows, meta):
    index = {m["id"]: m for m in meta}
    require(len(index) == len(rows) == len(meta) == len({r["id"] for r in rows})
            and set(index) == {r["id"] for r in rows}, "元数据与候选 ID 不一致")
    entities = {}
    keywords = {scope: {state: dict(samples=0, **dict.fromkeys(KEYWORDS, 0), neither_first=0)
                        for state in STATES} for scope in ("single", "dual")}
    for row in rows:
        check_row(row)
        text = row["text"]
        for entity in row["entities"]:
            entities.setdefault(entity["type"], []).append(entity["surface"])
        projects = [e for e in row["entities"] if e["type"] == "PROJECT"]
        if projects:
            scope = "single" if len(projects) == 1 else "dual"
            require(index[row["id"]]["category"] == scope, "项目数量与类别不符")
            # 每条文本对其所含的每种状态各计一次。双项目的整句词频不归因为某一具体项目。
            for state in {e["disclosure"] for e in projects}:
                counts = keywords[scope][state]
                counts["samples"] += 1
                for word in KEYWORDS:
                    counts[word] += int(word in text)
                counts["neither_first"] += int("首次" not in text and "第一次" not in text)

    by_type = {}
    for kind, names in sorted(entities.items()):
        unique = len(set(names))
        by_type[kind] = dict(mentions=len(names), distinct=unique, lengths=frequencies(map(len, names)),
                             repeat_rate=ratio(len(names) - unique, len(names)))
    projects = entities["PROJECT"]
    people = entities["PERSON"]
    lengths = [len(r["text"]) for r in rows]
    return dict(entities=by_type, text_lengths=frequencies(lengths), mean_length=ratio(sum(lengths), len(rows)),
                project_suffixes=frequencies(p[-2:] for p in projects),
                project_bands={f"{lo}-{hi}": sum(lo <= len(p) <= hi for p in projects) for lo, hi in BANDS},
                other_suffix_rate=ratio(sum(not p.endswith(SUFFIXES) for p in projects), len(projects)),
                person_3plus_rate=ratio(sum(len(p) >= 3 for p in people), len(people)),
                keyword_presence=keywords, families=frequencies(m["family"] for m in meta),
                source_groups=frequencies(m["source_id"] for m in meta), baseline=baseline(rows))


def analyze(directory):
    def read(name):
        return [json.loads(line) for line in (directory / name).read_text(encoding="utf-8").splitlines()]
    return describe(read("candidates.jsonl"), read("metadata.jsonl"))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("directories", nargs="*", type=Path, default=[ROOT / "batch-01", ROOT / "batch-02"])
    args = parser.parse_args()
    print(json.dumps({d.name: analyze(d) for d in args.directories}, ensure_ascii=False, indent=2))


if __name__ == "__main__":
    main()
