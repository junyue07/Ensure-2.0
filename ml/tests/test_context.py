"""10A 离线验证。全部夹具仅用于单元测试，不写入语料。"""
import sys
import unittest
from pathlib import Path

ML = Path(__file__).resolve().parents[1]
sys.path[:0] = [str(ML / "scripts"), str(ML / "src")]
from runtime import configure, tokenizer
configure()
from context_data import OPEN, CLOSE, mark, restore, convert, extended, token_length, position
from context_bias import analyze
from context_rules import PUBLIC, PRIVATE, PLAN, UNKNOWN, classify, predict, contexts, majority
from context_metrics import evaluate, ceiling


def row(text, spans):
    return dict(id="x", text=text, batch="batch-01", group="test", review_status="ok",
                annotation_source="synthetic_template",
                entities=[dict(type="PROJECT", start=a, end=b, surface=text[a:b], disclosure=s)
                          for a, b, s in spans])


def extract(r):
    return convert(r, "train", {"batch": "batch-01", "split": "train"})


def targets(*labels):
    return [dict(source_sample_id="1", text="同一正文", disclosure=s, split="train") for s in labels]


class ConversionTest(unittest.TestCase):
    def test_single(self):
        m, = extract(row("星河计划已公开。", [(0, 4, PUBLIC)]))
        self.assertEqual((m["split"], m["label"], m["target_surface"]), ("train", 0, "星河计划"))
        self.assertEqual(m["marked_text"], "[E1]星河计划[/E1]已公开。")

    def test_two_projects(self):
        a, b = extract(row("星河计划已对外公开，而云帆工程尚未发布。",
                           [(0, 4, PUBLIC), (11, 15, PRIVATE)]))
        self.assertEqual(a["source_sample_id"], b["source_sample_id"])
        self.assertNotEqual(a["mention_id"], b["mention_id"])
        self.assertEqual(b["marked_text"], "星河计划已对外公开，而[E1]云帆工程[/E1]尚未发布。")

    def test_repeated_name_unicode(self):
        text = "🧭𠀀星河，星河"
        a, b = extract(row(text, [(2, 4, PLAN), (5, 7, UNKNOWN)]))
        self.assertEqual([m["label"] for m in (a, b)], [2, 3])
        self.assertEqual(b["marked_text"], "🧭𠀀星河，[E1]星河[/E1]")
        self.assertNotEqual(a["marked_text"], b["marked_text"])
        for m in (a, b):
            self.assertEqual(restore(m["marked_text"]), text)

    def test_markers_reserved(self):
        for s in (OPEN, CLOSE):
            with self.assertRaises(ValueError):
                mark("星河" + s, 0, 2)
        with self.assertRaises(ValueError):
            restore("[E1]重复[E1]名称[/E1]")

    def test_invalid_data(self):
        for spans in ([(-1, 1, PLAN)], [(0, 3, UNKNOWN)], [(1, 1, PRIVATE)],
                      [(True, 2, PLAN)], [(0, 2, "bad")], [(0, 2, PLAN), (1, 2, PUBLIC)]):
            with self.assertRaises(ValueError):
                extract(row("项目", spans))
        bad = row("项目", [(0, 2, PLAN)])
        bad["entities"][0]["surface"] = "目"
        with self.assertRaises(ValueError):
            extract(bad)

    def test_split_and_filter(self):
        item = row("甲乙", [])
        item["entities"] = [dict(type="PERSON", surface="甲乙", start=0, end=2)]
        self.assertEqual(extract(item), [])
        with self.assertRaises(ValueError):
            convert(item, "dev", {"split": "train", "batch": "batch-01"})

    def test_tokenizer_independent(self):
        base = tokenizer()
        before = len(base)
        fast, meta = extended(base)
        self.assertEqual((len(base), len(fast)), (before, before + 2))
        for special in (OPEN, CLOSE):
            self.assertEqual(fast.encode(special, add_special_tokens=False), [meta["ids"][special]])
            self.assertNotIn(special, base.get_vocab())
        m, = extract(row("🧭𠀀R-8" + "甲" * 128, [(2, 5, PLAN)]))
        self.assertGreater(token_length(fast, m), 128)

    def test_sentence_position(self):
        m, = extract(row("一二三。甲乙丙丁戊己。", [(4, 5, PLAN)]))
        self.assertEqual(position(m), "句首")


class ContextRulesTest(unittest.TestCase):
    def test_conflict_and_fallback(self):
        self.assertEqual(classify("已公开，但尚未对外公开"), UNKNOWN)
        self.assertEqual(classify("已经公开与否无法核实"), UNKNOWN)
        self.assertEqual(classify("内部发布"), PRIVATE)
        self.assertEqual(classify("尚未公开，定于下周向社会公布"), PLAN)
        self.assertEqual(classify("首次公开计划取消，仍未公开"), PRIVATE)
        self.assertEqual(classify("并非未公开"), PUBLIC)
        self.assertEqual(classify("完成登记"), UNKNOWN)

    def test_shared_prediction_different_clause(self):
        text = "甲已公开，乙尚未公开"
        a = predict(text, 0, 1, PLAN)
        b = predict(text, 5, 6, PLAN)
        self.assertEqual(a["B"], b["B"])
        self.assertEqual((a["D"], b["D"]), (PUBLIC, PRIVATE))

    def test_window_and_name_removal(self):
        text = "🧭" * 21 + "公开计划" + "𠀀" * 22
        w, clause = contexts(text, 21, 25)
        self.assertEqual(w, "🧭" * 20 + " " + "𠀀" * 20)
        self.assertNotIn("计划", clause)

    def test_train_only(self):
        self.assertEqual(majority(targets(UNKNOWN, PRIVATE)), PRIVATE)
        for fn in (majority, lambda rows: analyze(rows, {}, {})):
            with self.assertRaises(ValueError):
                fn([dict(split="dev")])


class ContextMetricsTest(unittest.TestCase):
    def test_matrix_macro(self):
        m, matrix, risk = evaluate(targets(PUBLIC, PRIVATE, PLAN, UNKNOWN), [PUBLIC, PUBLIC, PLAN, UNKNOWN])
        self.assertEqual(matrix, [[1,0,0,0], [1,0,0,0], [0,0,1,0], [0,0,0,1]])
        self.assertAlmostEqual(m["macro_f1"], (2/3 + 0 + 1 + 1)/4)
        self.assertEqual(risk[PRIVATE]["rate"], 1)
        self.assertEqual(risk["non_public_as_public"], dict(n=1, d=3, rate=1/3))

    def test_pairs_and_ceiling(self):
        rows = targets(PLAN, UNKNOWN) + [dict(m, source_sample_id="2", text="另文")
                                        for m in targets(PLAN, PLAN)]
        m, _, _ = evaluate(rows, [PLAN, PLAN, PLAN, PLAN])
        self.assertEqual(m["dual_exact"]["rate"], .5)
        self.assertEqual(m["different_exact"]["rate"], 0)
        self.assertEqual(m["different"]["rate"], .5)
        self.assertEqual(ceiling(rows)["rate"], .75)

    def test_zero_denominator(self):
        m, _, risk = evaluate(targets(PUBLIC), [PRIVATE])
        self.assertIsNone(m["dual"]["rate"])
        self.assertIsNone(m["classes"][PUBLIC]["precision"])
        self.assertIsNone(risk["non_public_as_public"]["rate"])
        self.assertEqual(risk["public_as_other"]["rate"], 1)
        self.assertIsNone(ceiling([])["rate"])
        self.assertIsNone(evaluate([], [])[0]["macro_f1"])
