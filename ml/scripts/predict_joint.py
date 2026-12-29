"""命令行离线级联推理，仅需原文和两个方法选项。"""
import argparse
import json
import sys

from runtime import ROOT, configure, require_cuda

configure()
sys.path.insert(0, str(ROOT / "src"))
from joint_model import Joint


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--text", required=True)
    parser.add_argument("--decoder", choices=("raw", "bio"), required=True)
    parser.add_argument("--method", choices=("F", "G"), required=True)
    args = parser.parse_args()
    model = Joint(require_cuda(), [args.method])
    print(json.dumps(model.predict(args.text, args.decoder, args.method), ensure_ascii=False, indent=2))


if __name__ == "__main__":
    main()
