"""14A 只读取 JSON、源码与文件字节；不加载模型或导入推理代码。"""
from collections import Counter
import hashlib
import json
from pathlib import Path

import checks
import review

DATA = Path(__file__).resolve().parent
ROOT = DATA.parent
HOME = DATA / "runs/holdout-14a"
BATCH = "ensure-holdout-14a-v1"
SCHEMA = "ensure-blind-1"
require = checks.require


def read(path):
    return json.loads(path.read_text(encoding="utf-8-sig"), object_pairs_hook=review.unique_object)


def lines(path):
    return [json.loads(line, object_pairs_hook=review.unique_object)
            for line in path.read_text(encoding="utf-8-sig").splitlines()]


def sha(path):
    h = hashlib.sha256()
    with path.open("rb") as f:
        for chunk in iter(lambda:f.read(1024*1024), b""):
            h.update(chunk)
    return h.hexdigest()


def encode(data):
    return (json.dumps(data, ensure_ascii=False, sort_keys=True, separators=(",", ":")) + "\n").encode()


def immutable(path, data):
    path.parent.mkdir(parents=True, exist_ok=True)
    if path.exists():
        require(path.read_bytes() == data, f"{path.name} 已存在且内容不同，禁止覆盖")
    else:
        with path.open("xb") as f:
            f.write(data)


def evidence():
    paths = ["dataset/PLAN-14A.md", "dataset/ANNOTATION.md", "dataset/SPLIT.md",
             "dataset/pilot.jsonl", "models/manifest.json", "ml/tests/fixtures/java-parity.json",
             "ml/runs/context-10b/challenge-predictions.json", "ml/runs/joint-10c/diagnostics/pending.json",
             "ml/runs/joint-10c/position-analysis.json", "dataset/diagnose.py", "dataset/checks.py",
             "config/ai.json", "config/masking-policies.json", "config/masking-semantic.example.json",
             "runtime/console-demo/sites.json"]
    for site in ("education", "research"):
        paths.extend(f"runtime/console-demo/{site}/{file}" for file in
                     ("mask.json", "ai.json", "proxy.properties", "auth.json", "rules.json"))
    for glob in ("ml/configs/*.json", "ml/src/*.py", "ensure-inference/src/main/**/*.java",
                 "ensure-engine/src/main/**/masking/*.java", "ensure-proxy/src/main/**/ai/*.java"):
        paths.extend(p.relative_to(ROOT).as_posix() for p in ROOT.glob(glob))
    result = {"baseline": "d9fdfb8", "reviews": {}, "splits": {}, "models": {}, "missing": []}
    original = {}
    for batch in ("batch-01", "batch-02"):
        folder = DATA / batch
        paths.extend("dataset/" + batch + "/" + name for name in ("candidates.jsonl", "metadata.jsonl"))
        for row in lines(folder / "candidates.jsonl"):
            checks.check_row(row)
            require(row["id"] not in original, "旧批次 ID 冲突")
            original[row["id"]] = row
        for suffix in ("", "-next"):
            file = f"review-{batch}{suffix}.json"
            paths.append("dataset/runs/" + file)
            if (DATA / "runs" / file).exists():
                result["reviews"][file] = review.read_review(DATA / "runs" / file, folder)["all"]
    require(len(original) == 480, "旧数据量变化")
    previous = None
    for name in ("split-08d", "split-09b"):
        folder = DATA / "runs" / name
        paths.extend(f"dataset/runs/{name}/{file}" for file in ("train.jsonl", "dev.jsonl", "split-manifest.json"))
        if not (folder / "split-manifest.json").exists():
            continue
        m = read(folder / "split-manifest.json")
        for file, digest in m["outputs"].items():
            require(sha(folder / file) == digest, "切分产物摘要不符")
        assigned = {}
        for split in ("train", "dev"):
            for row in lines(folder / (split + ".jsonl")):
                uid = row["id"]
                require(uid not in assigned and uid in original and
                        all(row[k] == v for k, v in original[uid].items()), "旧划分来源不符")
                assigned[uid] = split
        require(set(assigned) == set(original) and assigned == {k:v["split"] for k,v in m["assignments"].items()}
                and previous in (None, assigned), "旧划分不一致")
        previous = assigned
        result["splits"][name] = Counter(assigned.values())
    if (ROOT / "models/manifest.json").exists():
        manifest = read(ROOT / "models/manifest.json")
        require(manifest["contract"]["seed"] == 42 and manifest["contract"]["max_length"] == 128, "部署合同变化")
        for k, model in manifest["models"].items():
            result["models"][k] = {field:model[field] for field in ("source_path", "experiment", "tokenizer", "labels")}
            for directory, values in ((f"models/{k}", model["files"]),
                                      (model["source_path"], model["source"]["best_sha256"])):
                for file, digest in values.items():
                    key = directory + "/" + file
                    paths.append(key)
                    if (ROOT / key).is_file():
                        require(sha(ROOT / key) == digest, "部署文件与清单不同 " + key)
    result["hashes"] = {key:sha(ROOT / key) for key in sorted(paths) if (ROOT / key).is_file()}
    result["missing"] = sorted(set(paths) - result["hashes"].keys())
    return result


def verify():
    current = evidence()
    require((HOME / "freeze.json").read_bytes() == encode(current), "版本变化，禁止封存")
    return current


if __name__ == "__main__":
    snapshot = evidence()
    immutable(HOME / "freeze.json", encode(snapshot))
    print(snapshot["reviews"], snapshot["splits"], "摘要数", len(snapshot["hashes"]), "缺失", snapshot["missing"])
