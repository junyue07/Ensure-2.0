"""从项目根目录执行 python ml/scripts/install.py，无需激活环境。"""
import json
import os
import subprocess
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
VENV = ROOT / ".venv"
PYTHON = VENV / "Scripts" / "python.exe"


def main():
    if sys.platform != "win32" or sys.version_info[:3] != (3, 13, 2) or sys.maxsize <= 2**32:
        raise SystemExit("此安装清单面向 Windows x64、Python 3.13.2")
    if not VENV.exists():
        subprocess.run([sys.executable, "-I", "-m", "venv", VENV], check=True)
    # 保留已有环境，发现路径、版本或隔离配置异常时停止。
    probe = ("import json, site, sys, platform; "
             "print(json.dumps([sys.prefix, sys.base_prefix in site.PREFIXES, platform.python_version()]))")
    prefix, shared, version = json.loads(subprocess.check_output([PYTHON, "-I", "-c", probe]))
    if Path(prefix).resolve() != VENV or shared or version != "3.13.2":
        raise SystemExit("现有 ml/.venv 路径、隔离配置或版本不符，已停止安装")

    env = {k: v for k, v in os.environ.items() if not k.startswith("PIP_")}
    env["PIP_CONFIG_FILE"] = os.devnull

    def pip(*args):
        subprocess.run([PYTHON, "-I", "-m", "pip", "--isolated", "--require-virtualenv",
                        "--disable-pip-version-check", *args], env=env, check=True)

    options = ("install", "--only-binary=:all:", "--timeout", "120", "--no-cache-dir")
    # 单独选择 CUDA wheel，第二步再次精确约束本地版本，禁止替换为 CPU 版。
    pip(*options, "--index-url", "https://download.pytorch.org/whl/cu118",
        "--no-deps", "torch==2.7.1+cu118")
    pip(*options, "--index-url", "https://pypi.org/simple", "-r", ROOT / "requirements.txt")
    pip("check")


if __name__ == "__main__":
    main()
