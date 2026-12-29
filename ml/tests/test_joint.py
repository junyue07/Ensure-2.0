"""10C 用可控 logits 和合成码点区间测试，离线且不训练。"""
import sys
import unittest
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import Mock

ML = Path(__file__).resolve().parents[1]
sys.path[:0] = [str(ML / "scripts"), str(ML / "src"), str(ML.parent / "dataset")]
from runtime import configure
configure()
import torch
from context_rules import LABELS, PRIVATE, PUBLIC
from joint_model import Joint
from joint_metrics import evaluate, diagnose, simulate, KINDS
from joint_position import swap, controls, rename


def entity(a, b, status=PRIVATE, kind="PROJECT"):
    return dict(type=kind, start=a, end=b, disclosure=status, scores={s: float(s == status) for s in LABELS})


def row(gold, pred):
    return dict(id="r", text="🌊舟𠀀甲乙丙", gold=gold, pred=pred)


class Pipeline(unittest.TestCase):
    def setUp(self):
        self.engine = Joint.__new__(Joint)
        self.ner = Mock(device="cpu", config=SimpleNamespace(max_position_embeddings=128))
        self.fast = Mock(return_value={"input_ids": list(range(8)),
                         "offset_mapping": [(0, 0), *((i, i+1) for i in range(6)), (0, 0)]}, pad_token_id=0)
        self.engine.ner = (self.ner, self.fast)
        self.classifier = Mock(device="cpu", config=SimpleNamespace(context_limit=128))
        fast = Mock(pad_token_id=0, mask_token_id=8)
        fast.encode.return_value = [101, 7, 8, 9, 102]
        fast.convert_tokens_to_ids.return_value = [7, 9]
        self.engine.context = {"G": (self.classifier, fast)}
        self.text = "🌊舟𠀀舟𠀀甲"

    def setup_logits(self, tags, labels):
        self.ner.return_value.logits = torch.nn.functional.one_hot(torch.tensor([[0]+tags+[0]]), 7).float()
        if labels:
            self.classifier.return_value.logits = torch.nn.functional.one_hot(torch.tensor(labels), 4).float()

    def test_unicode_repeat_batch(self):
        self.setup_logits([0, 5, 6, 5, 6, 1], [1, 0])
        result = self.engine.predict(self.text, "bio", "G")["entities"]
        self.assertEqual([(e["surface"], e["start"], e.get("disclosure")) for e in result],
                         [("舟𠀀", 1, PRIVATE), ("舟𠀀", 3, PUBLIC), ("甲", 5, None)])
        self.classifier.assert_called_once()

    def test_no_project(self):
        self.setup_logits([0, 3, 4, 0, 0, 0], [])
        self.assertEqual(self.engine.predict(self.text, "raw", "G")["entities"][0]["type"], "ORGANIZATION")
        self.setup_logits([0]*6, [])
        self.assertFalse(self.engine.predict(self.text, "raw", "G")["entities"])
        self.classifier.assert_not_called()

    def test_single(self):
        self.setup_logits([0, 0, 0, 5, 6, 0], [0])
        result = self.engine.predict(self.text, "raw", "G")["entities"]
        self.assertEqual((len(result), result[0]["start"], result[0]["end"]), (1, 3, 5))

    def test_invalid(self):
        for text in ("", None, "甲[E1]", "[/E1]"):
            with self.assertRaises(ValueError):
                self.engine.predict(text, "raw", "G")
        self.fast.return_value["input_ids"] = [1]*129
        with self.assertRaises(ValueError):
            self.engine.predict(self.text, "raw", "G")
        self.ner.assert_not_called()

    def test_failures(self):
        self.setup_logits([0, 0, 0, 5, 6, 0], [0])
        self.classifier.return_value.logits[0, 0] = float("nan")
        with self.assertRaises(RuntimeError):
            self.engine.predict(self.text, "raw", "G")
        self.ner.side_effect = RuntimeError("模拟失败")
        with self.assertRaises(RuntimeError):
            self.engine.predict(self.text, "raw", "G")


class Evaluation(unittest.TestCase):
    def test_strict(self):
        g = entity(0, 2)
        result = evaluate([row([g, entity(2, 4)], [g, g, entity(2, 4, PUBLIC)])])
        self.assertEqual([result["joint"][k] for k in ("tp", "fp", "fn")], [1, 2, 1])
        self.assertEqual(result["conditional"]["rate"], .5)
        self.assertEqual(result["dual_correct"]["n"], 0)

    def test_matching_id(self):
        g = entity(1, 3)
        self.assertEqual(evaluate([row([g], []), dict(row([], [g]), id="s")])["joint"]["tp"], 0)

    def test_diagnosis(self):
        gold = [entity(1, 4)]
        for i, pred in enumerate((gold, [entity(1, 4, PUBLIC)], [entity(1, 3)], [entity(2, 4, PUBLIC)],
                                  [], [entity(1, 4, kind="PERSON")], [entity(1, 2), entity(2, 4)])):
            r = row(gold, pred)
            self.assertEqual([d["kind"] for d in diagnose(r, gold)["mentions"]], [KINDS[i]])
            self.assertEqual(evaluate([r])["joint"]["tp"], int(i == 0))

    def test_merge(self):
        g = [entity(0, 2), entity(2, 5)]
        d = diagnose(row(g, [entity(1, 5), entity(5, 6)]), g)
        self.assertEqual(len(d["spurious"]), 1)
        self.assertEqual([m["kind"] for m in d["mentions"]], [KINDS[6]]*2)
        self.assertIsNone(d["mentions"][0]["primary"])

    def test_mask_union(self):
        r = row([entity(0, 3), entity(3, 5, PUBLIC)], [entity(0, 2), entity(1, 4)])
        result = simulate([r], "S1")
        self.assertEqual(result["coverage"]["n"], 3)
        self.assertEqual(result["public_masked"]["n"], 1)
        self.assertEqual(simulate([r], "S4")["background"]["n"], 1)

    def test_cause(self):
        g = [entity(0, 4)]
        for pred, cause in (([], "无项目命中"), ([entity(2, 4)], "定位缺口"),
                            ([entity(0, 4, PUBLIC)], "公开判断放行"), ([entity(1, 3, PUBLIC)], "定位与公开判断共同缺口")):
            self.assertEqual(simulate([row(g, pred)], "S2")["causes"], {cause: 1})

    def test_cutoff(self):
        e = entity(0, 2, PUBLIC)
        e["scores"][PUBLIC] = .5
        r = row([entity(0, 2)], [e])
        self.assertEqual(simulate([r], "S3", .5)["full"]["n"], 0)
        self.assertEqual(simulate([r], "S3", .6)["full"]["n"], 1)

    def test_empty(self):
        self.assertIsNone(evaluate([])["conditional"]["rate"])
        self.assertIsNone(simulate([row([], [])], "S2")["retained"]["rate"])

    def test_position(self):
        for _, text, targets, _ in controls():
            (moved, offsets), _ = swap(text, targets)
            self.assertGreater(offsets[0][0], offsets[1][0])
            for (a, b), (x, y) in zip(targets, offsets):
                self.assertEqual(text[a:b+3], moved[x:y+3])
        self.assertIsNone(swap("老师纠正了演示稿。", [])[0])

    def test_rename(self):
        text, targets = rename("甲未公开，乙丙已公开", [(0, 1), (5, 7)], ["乙丙", "甲"])
        self.assertEqual((text, targets), ("乙丙未公开，甲已公开", [(0, 2), (6, 7)]))
