"""用本地参考权重对一篇正文的一个或多个码点区间分类。"""
import argparse
import json
import sys

from runtime import ROOT, configure, require_cuda

configure()
sys.path.insert(0, str(ROOT / "src"))
from context_model import classify_targets, load_saved


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--method", choices=list("EFG"), required=True)
    parser.add_argument("--text", required=True)
    parser.add_argument("--target", action="append", type=int, nargs=2, required=True,
                        metavar=("START", "END"))
    args = parser.parse_args()
    path = ROOT / "runs/context-10b" / args.method / "42/best"
    model, fast = load_saved(path, require_cuda())
    if model.config.context_method != args.method:
        raise ValueError("模型方法与参数不一致")
    print(json.dumps(classify_targets(model, fast, args.text, args.target), ensure_ascii=False))


if __name__ == "__main__":
    main()
