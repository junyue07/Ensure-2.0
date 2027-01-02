"""白名单收集本机部署资源，运行时只读校验。"""
import hashlib
import json
import shutil
import subprocess
import sys
import zipfile
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
VERSION = "2.0.0-SNAPSHOT"
DJL = "tokenizers/0.21.0-0.42.0-cpu-win-x86_64/89"
LIBS = ["tokenizers.dll", "libgcc_s_seh-1.dll", "libstdc++-6.dll", "libwinpthread-1.dll"]
JARS = {"proxy": f"ensure-proxy/target/ensure-proxy-{VERSION}.jar",
        "admin": f"ensure-admin/target/ensure-admin-{VERSION}.jar",
        "customer": "examples/education-server/target/education-server.jar"}


def sha(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def read(path):
    return json.loads(path.read_bytes())


def check(ok, message):
    if not ok:
        raise RuntimeError(message)


def verify(root):
    manifest = read(root / "package.json")
    files = manifest["files"]
    for name, item in files.items():
        path = root / name
        check(path.is_file() and path.resolve().is_relative_to(root), "缺少或越界 " + name)
        check(path.stat().st_size == item["bytes"] and sha(path) == item["sha256"], "摘要不符 " + name)
    for name in [*(f"app/{k}.jar" for k in JARS), *(f"djl/{DJL}/{f}" for f in LIBS), "models/manifest.json"]:
        check(name in files, "清单缺少 " + name)
    model = read(root / "models/manifest.json")
    for kind in ("ner", "context"):
        for filename, digest in model["models"][kind]["files"].items():
            key = f"models/{kind}/{filename}"
            check(files.get(key, {}).get("sha256") == digest, "模型或分词器不符 " + key)
    with zipfile.ZipFile(root / "app/admin.jar") as z:
        check("BOOT-INF/classes/static/index.html" in z.namelist(), "需使用 console profile 构建")
    with zipfile.ZipFile(root / "app/proxy.jar") as z:
        check("ai/onnxruntime/OrtSession.class" in z.namelist(), "需使用 ai profile 构建")
    for role, props in {"proxy": "com.ensure/ensure-proxy", "admin": "com.ensure/ensure-admin",
                        "customer": "example.education/education-server"}.items():
        with zipfile.ZipFile(root / f"app/{role}.jar") as z:
            data = z.read(f"META-INF/maven/{props}/pom.properties").decode().splitlines()
            check("version=" + manifest["versions"][role] in data, "构建版本不符 " + role)
    print("离线清单", manifest["version"], model["contract"]["version"], len(files), "项通过")


def prepare(dest, build):
    dest.mkdir(parents=True, exist_ok=False)
    (dest / ".gitignore").write_text("*\n", encoding="ascii")
    items = {}

    def add(src, name, origin):
        check(src.is_file() and src.resolve().is_relative_to(origin), "缺少或越界 " + name)
        path = dest / name
        path.parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(src, path)
        items[name] = dict(source=src.relative_to(origin).as_posix(), bytes=src.stat().st_size, sha256=sha(src))

    for name, rel in JARS.items():
        add(build / rel, f"app/{name}.jar", build)
    for script in ("education_demo", "multisite_demo", "admin_demo", "offline", "offline_pack", "offline_probe", "stage"):
        rel = f"scripts/{script}.py"
        add(ROOT / rel, rel, ROOT)
    add(ROOT / "scripts/offline.ps1", "ensure.ps1", ROOT)
    for page in ("card.html", "evidence.html"):
        add(ROOT / "docs/15b" / page, page, ROOT)
    for name in ("sites.example.json", "rules.json", "proxy-education-remote.example.properties",
                 "auth-remote.example.json", "masking-education-remote.example.json", "ai-tuned.example.json"):
        add(ROOT / "config" / name, "config/" + name, ROOT)
    for name in LIBS:
        rel = f"djl/{DJL}/{name}"
        add(ROOT / "ml/runs/onnx-11c" / rel, rel, ROOT)
    add(ROOT / "models/manifest.json", "models/manifest.json", ROOT)
    for kind, data in read(ROOT / "models/manifest.json")["models"].items():
        check(kind in ("ner", "context"), "模型类型错误")
        for name in data["files"]:
            check(Path(name).name == name, "非法模型文件名")
            rel = f"models/{kind}/{name}"
            add(ROOT / rel, rel, ROOT)
    commit = subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=ROOT, text=True).strip()
    meta = dict(version="15B.1", sourceBase=commit, files=items,
                versions=dict(proxy=VERSION, admin=VERSION, customer="1.0", model="11A.1",
                              javaOnnxRuntime="1.17.3", djlTokenizers="0.42.0"))
    (dest / "package.json").write_text(json.dumps(meta, indent=2), encoding="utf8")
    verify(dest)
    print(dest, sum(v["bytes"] for v in items.values()), "bytes")


if __name__ == "__main__":
    prepare(*(Path(s).resolve() for s in sys.argv[1:]))
