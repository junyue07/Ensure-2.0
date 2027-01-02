"""14B 人工定稿封存。verify 不创建、更新或恢复任何文件。"""
import argparse
from datetime import datetime, timezone
from hashlib import sha256
from pathlib import Path
from tempfile import TemporaryDirectory

import holdout
from holdout_lock import BATCH, DATA, HOME, ROOT, encode, immutable, read, require, sha

SEALED = DATA / "runs/holdout-14b"
REVIEW = HOME / "review-14a.json"
BACKUP = DATA / "runs/holdout-14b-backup/review-14a.json"
BASE = "23507224ff20c276275a7f20dd6ae48fe1bc8934"
VERSION = "ensure-seal-14b.1"


def digest(blob):
    return sha256(blob).hexdigest()


def backup():
    immutable(BACKUP, REVIEW.read_bytes())
    require(REVIEW.read_bytes() == BACKUP.read_bytes(), "备份不一致")
    print("人工原件与备份 SHA-256", sha(BACKUP))


def payload(rows):
    """正文与答案分离。人工边界对照另用一个不含类别和状态的区间文件。"""
    ids = set()
    inputs, targets, gold = [], [], []
    for row in rows:
        uid = row["id"]
        require(uid not in ids, "重复 ID")
        ids.add(uid)
        inputs.append(dict(id=uid, text=row["text"]))
        targets.append(dict(id=uid, intervals=[[e["start"], e["end"]] for e in row["entities"]
                                               if e["type"] == "PROJECT"]))
        gold.append(dict(id=uid, entities=row["entities"]))
    return {name + ".jsonl": b"".join(map(encode, items))
            for name, items in (("inputs", inputs), ("targets", targets), ("gold", gold))}


def sources():
    paths = [REVIEW, BACKUP, DATA / "PLAN-14A.md", ROOT / "models/manifest.json",
             HOME / "source.txt", HOME / "candidates.jsonl", HOME / "manifest.json",
             HOME / "isolation.json", HOME / "freeze.json",
             *(DATA / (k + ".py") for k in ("holdout", "holdout_history", "holdout_lock", "seal14"))]
    return {p.relative_to(ROOT).as_posix(): sha(p) for p in paths}


def prepare():
    before = sources()
    require(REVIEW.read_bytes() == BACKUP.read_bytes(), "人工原件与备份不一致")
    require(holdout.check(REVIEW), "人工复核、版本、分词或隔离条件未通过")
    proposed = holdout.source()
    counts, rows = holdout.check_progress(read(REVIEW), proposed, sha(HOME / "candidates.jsonl"))
    require(len(rows) == len(proposed) == 60 and counts["confirmed"] == 60, "人工定稿不完整")
    rows.sort(key=lambda r: r["id"])
    stats = holdout.distribution(rows)
    tokens = holdout.lengths(rows)
    lock = read(HOME / "freeze.json")
    deployment = read(ROOT / "models/manifest.json")
    require(not tokens["issues"] and before == sources(), "分词异常或校验期间数据变化")
    meta = dict(schema=VERSION, batch=BATCH, base_commit=BASE, sources=before,
                contract=deployment["contract"], models=lock["models"],
                deployment_files={k: v["files"] for k, v in deployment["models"].items()},
                progress=counts, distribution=stats, text_count=len(rows),
                isolation_scope=read(HOME / "isolation.json")["scope"],
                conflicts=[], token_issues=[], max_tokens={k: max(tokens[k]) for k in ("ner", "context")})
    return meta, payload(rows)


def manifest(meta, files, timestamp):
    return dict(meta, sealed_at_utc=timestamp, outputs={k: digest(v) for k, v in files.items()})


def inspect(folder, meta, files, expected=None):
    """从源文件重新推导金标和无答案输入，逐字节核对，不能只信清单内的摘要。"""
    path = folder / "manifest.json"
    require(path.is_file(), "未封存，禁止评测")
    actual = sha(path)
    require((folder / "manifest.sha256").read_bytes() == (actual + "\n").encode(), "清单摘要不一致")
    require(expected is None or actual == expected, "与指定封存版本不匹配")
    data = read(path)
    timestamp = data["sealed_at_utc"]
    require(datetime.fromisoformat(timestamp).tzinfo == timezone.utc, "封存时间错误")
    rebuilt = manifest(meta, files, timestamp)
    diff = sorted(k for k in set(rebuilt) | set(data) if data.get(k) != rebuilt.get(k))
    require(path.read_bytes() == encode(rebuilt), f"封存清单差异 {diff}，禁止覆盖")
    for name, blob in files.items():
        require((folder / name).read_bytes() == blob, f"{name} 与定稿不一致")
    return actual


def publish(folder, meta, files):
    if not folder.exists():
        # 在同一卷内发布完整目录，失败不留下可消费的半成品。
        with TemporaryDirectory(dir=folder.parent) as tmp:
            stage = Path(tmp) / "snapshot"
            for name, blob in files.items():
                immutable(stage / name, blob)
            data = manifest(meta, files, datetime.now(timezone.utc).isoformat())
            immutable(stage / "manifest.json", encode(data))
            immutable(stage / "manifest.sha256", (digest(encode(data)) + "\n").encode())
            inspect(stage, meta, files)
            stage.rename(folder)
    return inspect(folder, meta, files)


def verify(expected=None):
    require(SEALED.is_dir(), "未封存，禁止评测")
    return inspect(SEALED, *prepare(), expected)


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("action", choices=["backup", "seal", "verify"])
    parser.add_argument("--sha256")
    args = parser.parse_args()
    if args.action == "backup":
        backup()
    elif args.action == "seal":
        print("已封存并核对", publish(SEALED, *prepare()))
    else:
        print("只读验证通过", verify(args.sha256))
