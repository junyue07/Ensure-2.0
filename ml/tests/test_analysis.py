"""09C 诊断逻辑使用手算小样例，不加载权重或个人复核文件。"""
import sys
import unittest
from itertools import product
from pathlib import Path

ML = Path(__file__).resolve().parents[1]
sys.path[:0] = [str(ML / "scripts"), str(ML / "src"), str(ML.parent / "dataset")]
from run_09c import summarize
from ner_decode import legal, viterbi
from ner_diagnostics import (quoted, scan, sample_group, mention_group, diagnose, union,
                             risk, groups, errors)


def project(a, b):
    return ("PROJECT", a, b)


class BaselineTest(unittest.TestCase):
    def test_rules(self):
        text = "🧭云灯计划与《山海》、“川流”和‘曙光’。"
        self.assertEqual(scan(text), {project(1, 5)})
        self.assertEqual({text[a:b] for _, a, b in quoted(text)}, {"山海", "川流", "曙光"})
        self.assertEqual(quoted("《》《未闭合"), set())
        self.assertEqual(quoted("「甲」和「甲」"), {project(1, 2), project(5, 6)})
        self.assertEqual(scan("计划工程课题"), {project(0, 4), project(2, 6)})

    def test_transitions(self):
        for i in range(7):
            self.assertEqual(legal(None, i), i in (0, 1, 3, 5))
            for j in range(7):
                self.assertEqual(legal(j, i), i in (0, 1, 3, 5) or j in (i, i - 1))

    def test_global_optimum(self):
        rows = [[4, 3, 9, -1, 0, 0, 0], [1, 0, 9, 0, 0, 0, 0], [1, 0, 3, 0, 0, 4, 8]]
        actual = viterbi(rows, [(0, 1), (1, 2), (2, 3)])
        paths = [p for p in product(range(7), repeat=3)
                 if legal(None, p[0]) and legal(p[0], p[1]) and legal(p[1], p[2])]
        self.assertEqual(tuple(actual), max(paths, key=lambda p: sum(row[i] for row, i in zip(rows, p))))
        self.assertEqual(actual, [1, 2, 5])

    def test_special_and_padding(self):
        pad = [0] * 6 + [999]
        rows = [pad, [0, 0, 0, 0, 0, 4, 8], pad, pad]
        self.assertEqual(viterbi(rows, [(0, 0), (2, 4), (0, 0), (0, 0)]), [0, 5, 0, 0])
        self.assertEqual(viterbi([pad], [(0, 0)]), [0])


class DiagnosticTest(unittest.TestCase):
    def test_empty(self):
        methods = {k: {} for k in ("gold", *"ABCD")}
        group = sample_group(set(), methods)
        self.assertEqual(group["support"], 0)
        self.assertIsNone(group["micro"]["C"]["f1"])
        self.assertIsNone(mention_group([], methods, "PROJECT")["recall"]["D"])
        for key in ("coverage", "text_rate", "false_mask_rate", "conditional"):
            self.assertIsNone(risk({}, {}, {}, True)[key])

    def test_subgroups(self):
        rows = {"i": dict(batch="batch-02", text="《Ａ 1》与甲乙计划", entities=[1])}
        methods = {k: {"i": {project(1, 4), project(6, 10)}} for k in ("gold", *"ABCD")}
        train = [dict(entities=[dict(type="PROJECT", surface="a1")])]
        result = groups(rows, train, {"i": "dual"}, methods)
        self.assertEqual(result["name_overlap"]["PROJECT"]["shared"], ["a1"])
        self.assertEqual(result["text"]["dual"]["support"], 2)
        for key in ("有引号", "无引号", "含英文或数字", "已见", "未见", "固定词尾"):
            self.assertEqual(result["mention"]["PROJECT/" + key]["support"], 1)
        self.assertEqual(result["mention"]["PROJECT/有引号"]["hits"]["A"], 1)

    def test_single_causes(self):
        for pred, reason in ((set(), "完全漏检"), ({project(2, 5)}, "左边界错误"),
                             ({project(1, 4)}, "右边界错误"), ({project(2, 4)}, "双边界错误"),
                             ({("PERSON", 1, 5)}, "实体类型错误"),
                             ({project(1, 2), project(2, 5)}, "实体拆分")):
            events = diagnose({project(1, 5)}, pred)
            self.assertEqual([e["reason"] for e in events], [reason])
        self.assertEqual(diagnose(set(), {project(1, 2)})[0]["reason"], "多识别实体")
        merged = diagnose({project(1, 2), project(2, 5)}, {project(1, 5)})
        self.assertEqual([e["reason"] for e in merged], ["实体合并"])

    def test_one_to_one(self):
        gold = {project(0, 1), project(2, 5), project(6, 8)}
        pred = {project(0, 1), project(2, 3), project(4, 5), project(9, 10)}
        events = diagnose(gold, pred)
        self.assertCountEqual([g for e in events for g in e["gold"]], gold - pred)
        self.assertCountEqual([p for e in events for p in e["predicted"]], pred - gold)

    def test_improvement(self):
        gold = [dict(type="PROJECT", start=0, end=1)]
        r = errors([dict(gold=gold, predicted=[], constrained=gold)])[0]
        self.assertEqual(r["change"], "改善")
        self.assertEqual(r["delta_errors"], 1)

    def test_sample_standard_deviation(self):
        result = summarize([dict(seed=i, value=x) for i, x in enumerate([1, 2, 3])])
        self.assertEqual(result["summary"]["value"], dict(mean=2, min=1, max=3, std=1))


class MaskTest(unittest.TestCase):
    def test_unicode_union(self):
        text = "甲🧭𠀀乙丙"
        indices = union([project(1, 3), project(2, 4)])
        self.assertEqual("".join(text[i] for i in sorted(indices)), "🧭𠀀乙")

    def test_partial_missing_background(self):
        g = {"i": {project(0, 2), project(3, 4)}}
        p = {"i": {project(1, 3)}}
        result = risk({"i": dict(text="甲🧭乙丙丁")}, g, p, True)
        self.assertEqual((result["full"], result["partial"], result["missed"]), (0, 1, 1))
        self.assertEqual(result["coverage"], 1/3)
        self.assertEqual(result["false_mask_rate"], .5)
        self.assertEqual(result["text_rate"], 1)

    def test_typed_vs_untyped(self):
        args = ({"i": dict(text="甲乙")}, {"i": {project(0, 2)}}, {"i": {("PERSON", 0, 2)}})
        self.assertEqual(risk(*args, True)["missed"], 1)
        self.assertEqual(risk(*args, False)["full"], 1)
        self.assertIsNone(risk(*args, True)["false_mask_rate"])
