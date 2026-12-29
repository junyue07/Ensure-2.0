"""只加载本地最佳模型，按原始 Unicode 码点输出实体。"""
import argparse
import json
import sys
from pathlib import Path

from runtime import ROOT, configure, require_cuda

DEMO = (
    "请沈知夏参加答辩。",
    "澄宇大学发布招生简章。",
    "科研项目《霁光航标》获批。",
    "顾云舒就职于星屿研究院。",
    "青岚学院的许星野参与了流萤智图计划。",
    "本周五下午两点开会。",
    "🧭江遥，欢迎返校！",
    "苏望和苏望再次核对材料。",
    "雾桥实验室正在推进云梭-X9专项。",
    "课程《软件工程》共32学时。",
)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--model", type=Path, default=ROOT / "runs/ner-baseline/best")
    mode = parser.add_mutually_exclusive_group(required=True)
    mode.add_argument("--text", nargs="+")
    mode.add_argument("--demo", action="store_true")
    args = parser.parse_args()
    configure()
    sys.path.insert(0, str(ROOT / "src"))
    from ner_model import load_best, predict

    model, fast = load_best(args.model, require_cuda())
    for text in (DEMO if args.demo else args.text):
        print(json.dumps(predict(model, fast, text), ensure_ascii=False))


if __name__ == "__main__":
    main()
