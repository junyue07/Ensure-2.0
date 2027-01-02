"""历史材料只读检查，摘要仅保存在本机。"""
import sys
import subprocess
from pathlib import Path

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[1]
sys.path.insert(0,str(HERE.parent/"14c"))
from plan import HOME as BASE, OLD, SEALED, SITE, read, sha, save, lines, require, check_plan

HOME = ROOT/"runtime/14d"
LAB = HOME/"lab"


def history():
    sources = [BASE, OLD, SEALED, *SEALED.parent.glob("*14a*"), SEALED.parent/"holdout-14b-backup",
               ROOT/"models", ROOT/"config", ROOT/"runtime/13d/ids.json", ROOT/"runtime/13d/window.json",
               *[SITE/f for f in ("mask.json","ai.json","rules.json","auth.json","proxy.properties")]]
    result = {}
    for entry in sources:
        for path in entry.rglob("*") if entry.is_dir() else [entry]:
            if path.is_file() and not path.is_relative_to(ROOT/"config/local"):
                result[path.relative_to(ROOT).as_posix()] = sha(path)
    return result


def verify():
    before = read(HOME/"before.json")
    after = history()
    require(before==after,"历史文件变动 "+str([k for k in before.keys()|after.keys() if before.get(k)!=after.get(k)]))
    check_plan()
    print("历史文件摘要一致",len(after))


def replay():
    subprocess.run([sys.executable,"-B","-X","utf8","experiments/14c/report.py","replay"],cwd=ROOT,check=True)
    verify()


if __name__=="__main__":
    HOME.mkdir(exist_ok=True)
    save(HOME/"before.json",history())
    replay()
