"""在代理运行前独立生成业务映射和人工预期，禁止从模型输出生成答案。"""
import json
import subprocess
import sys
from pathlib import Path
from hashlib import sha256

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[1]
HOME = ROOT / "runtime/14c"
SEALED = ROOT / "dataset/runs/holdout-14b"
OLD = ROOT / "ml/runs/holdout-14b"
SITE = ROOT / "runtime/console-demo/education"
PROXY = ROOT / "ensure-proxy/target/ensure-proxy-2.0.0-SNAPSHOT.jar"
SCHOOL = ROOT / "examples/education-server/target/education-server.jar"
LOCK = "491eb70277f521c9e6442cf2cad23fd77bdf84697207e61ee7c14bdeb140cd79"


def require(ok, message):
    if not ok:
        raise ValueError(message)


def sha(path):
    h = sha256()
    with path.open("rb") as f:
        for part in iter(lambda: f.read(1024*1024), b""):
            h.update(part)
    return h.hexdigest()


def read(path):
    return json.loads(path.read_bytes())


def lines(path):
    return [json.loads(line) for line in path.read_bytes().splitlines()]


def save(path, obj):
    blob = (json.dumps(obj, sort_keys=True, ensure_ascii=False, allow_nan=False) + "\n").encode()
    if path.exists():
        require(path.read_bytes() == blob, "已有文件不同 " + path.name)
    else:
        with path.open("xb") as f:
            f.write(blob)


def mapping():
    return {f"P{i}": row for i, row in enumerate(sorted(lines(SEALED/"inputs.jsonl"),
                                                         key=lambda x: x["id"]), 100)}


def verify():
    subprocess.run([sys.executable, "-B", "-X", "utf8", "dataset/seal14.py", "verify", "--sha256", LOCK],
                   cwd=ROOT, check=True)
    for key, h in read(OLD/"completed.json")["outputs"].items():
        require(sha(OLD/key) == h, "14B 预测摘要不符")
    require(sha(SEALED/"manifest.json") == LOCK, "14B 版本不符")


def strict():
    mask = read(SITE/"mask.json")
    require(mask["sources"]["/api/research/projects"]["/data/*/description"] == "HYBRID", "非混合识别")
    return mask | {"freeTextMode": "STRICT"}


def prepare():
    verify()
    HOME.mkdir(parents=True, exist_ok=True)
    gold = {r["id"]:r["entities"] for r in lines(SEALED/"gold.jsonl")}
    expected = {}
    for key, row in mapping().items():
        es = gold.pop(row["id"])
        states = [e["disclosure"] for e in es if e["type"] == "PROJECT"]
        group = ("other" if es else "negative") if not states else "single" if len(states)==1 else (
            "same" if len(set(states)) == 1 else "different")
        expected[key] = dict(id=row["id"], group=group, canView=True, member=False,
                             entities=[dict(start=e["start"], end=e["end"], type=e["type"],
                                            A="protect", B="keep" if e.get("disclosure")=="DISCLOSED" else "protect")
                                       for e in es])
    require(not gold and len(expected)==60, "表不完整")
    targets = [e for r in expected.values() for e in r["entities"] if e["type"]=="PROJECT"]
    require(len(targets)==56 and sum(e["B"]=="keep" for e in targets)==13, "分母变化")
    save(HOME/"expected.json", expected)
    save(HOME/"strict.json", strict())
    paths = [SITE/name for name in ("mask.json","ai.json","auth.json","proxy.properties","rules.json")]
    paths += [PROXY,SCHOOL,HERE/"PLAN.md",HOME/"expected.json",HOME/"strict.json",OLD/"completed.json",
              OLD/"summary.json",ROOT/"models/manifest.json", ROOT/"runtime/console-demo/sites.json"]
    save(HOME/"plan.json", dict(version="14C.1", seal=LOCK, role="STUDENT", permissions=["education.read","project.read"],
                               A=dict(published=False, canViewPlaintext=False, protect=56, keep=0),
                               B=dict(published=True, canViewPlaintext=True, protect=43, keep=13),
                               contract=read(SEALED/"manifest.json")["contract"],
                               deployment=read(SEALED/"manifest.json")["deployment_files"],
                               hashes={p.relative_to(ROOT).as_posix():sha(p) for p in paths}))
    digest = sha(HOME/"plan.json")
    save(HOME/"digest.json", digest)
    print("计划版本 14C.1",digest)


def check_plan():
    require(sha(HOME/"plan.json")==read(HOME/"digest.json"), "计划摘要变化")
    plan = read(HOME/"plan.json")
    require(plan["seal"]==LOCK and sha(SEALED/"manifest.json")==LOCK, "封存不符")
    for path, h in plan["hashes"].items():
        require(sha(ROOT/path)==h, "版本变化 "+path)
    for name, h in read(SEALED/"manifest.json")["outputs"].items():
        require(sha(SEALED/name)==h, "封存文件变化")


if __name__=="__main__":
    prepare()
    check_plan()
