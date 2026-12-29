"""正式训练使用的纯数据约束、指标及小模型离线回归。"""
import sys
import unittest
from pathlib import Path
from tempfile import TemporaryDirectory

ML = Path(__file__).resolve().parents[1]
sys.path[:0] = [str(ML / "scripts"), str(ML / "src")]
from runtime import configure, tokenizer
configure()

from ner_data import validate, encode_row, decode, collate, check_membership, check_review
from ner_metrics import score
from ner_model import LABEL_OPTIONS, save_best, load_best
from ner_train import groups, is_better


def sample(text, spans=()):
    entities = [dict(type=t, start=a, end=b, surface=text[a:b]) for t, a, b in spans]
    return dict(id="example", batch="batch-01", group="g", text=text, entities=entities,
                annotation_source="synthetic_template", review_status="ok")


class DataTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.fast = tokenizer()

    def test_invalid_row(self):
        row = sample("甲乙")
        for bad in (None, {}, dict(row, text=None), dict(row, entities={}),
                    dict(row, review_status="revise"), dict(row, id="")):
            with self.assertRaises(ValueError):
                validate(bad)

    def test_bad_spans(self):
        for a, b in ((-1, 2), (0, 4), (0, 0), (2, 1), (True, 2)):
            with self.assertRaises(ValueError):
                validate(sample("甲乙", [("PERSON", a, b)]))
        row = sample("甲乙", [("PERSON", 0, 2)])
        row["entities"][0]["surface"] = "甲"
        with self.assertRaises(ValueError):
            validate(row)
        with self.assertRaises(ValueError):
            validate(sample("甲乙", [("PERSON", 0, 2), ("PERSON", 1, 2)]))

    def test_adjacent_repeated(self):
        gold = [("PERSON", 0, 2), ("ORGANIZATION", 2, 6), ("PERSON", 6, 8)]
        item = encode_row(self.fast, sample("林禾山泉学院林禾", gold), 128)
        self.assertEqual(item.labels, [-100, 1, 2, 3, 4, 4, 4, 1, 2, -100])
        self.assertEqual(decode(item.labels, item.offsets), (gold, 0))

    def test_mixed_and_metadata(self):
        gold = [("PERSON", 3, 5), ("PROJECT", 6, 9)]
        row = sample("🧭𠀀 林禾，R-8 2026！", gold)
        row["entities"][1]["disclosure"] = "UNKNOWN"
        item = encode_row(self.fast, row, 128)
        self.assertEqual(decode(item.labels, item.offsets), (gold, 0))
        row["entities"][1]["disclosure"] = "PLANNED"
        other = encode_row(self.fast, dict(row, id="test", group="new"), 128)
        self.assertEqual(item.ids, other.ids)
        self.assertEqual(item.labels, other.labels)

    def test_empty_and_dynamic_padding(self):
        rows = [encode_row(self.fast, sample(t), 128) for t in ("甲", "会议延期。")]
        batch = collate(rows, self.fast.pad_token_id)
        self.assertEqual(set(batch), {"input_ids", "attention_mask", "labels"})
        self.assertEqual(batch["labels"][0].tolist(), [-100, 0, -100] + [-100] * 4)
        self.assertEqual(batch["attention_mask"][0].tolist(), [1, 1, 1, 0, 0, 0, 0])
        self.assertEqual(decode(rows[0].labels, rows[0].offsets), ([], 0))

    def test_structured_entity(self):
        row = sample("0012345678", [("STUDENT_ID", 0, 10)])
        self.assertEqual(encode_row(self.fast, row, 128).gold, [])

    def test_partial_unknown_and_overflow(self):
        for r in (sample("甲🧭🧭乙", [("PERSON", 1, 2)]),
                  sample("甲" * 128, [("PERSON", 126, 128)]), sample("乙" * 127)):
            with self.assertRaises(ValueError):
                encode_row(self.fast, r, 128)

    def test_illegal_i_starts_new_entity(self):
        offsets = [(0, 0), (0, 1), (1, 2), (2, 3), (3, 4), (0, 0)]
        self.assertEqual(decode([5, 2, 2, 6, 0, 1], offsets),
                         ([("PERSON", 0, 2), ("PROJECT", 2, 3)], 2))


class GuardsTest(unittest.TestCase):
    def test_accumulation_remainder(self):
        import torch
        batches = [{"labels": torch.tensor([[-100, 1, 2]])},
                   {"labels": torch.tensor([[0]])}, {"labels": torch.tensor([[1, 2]])}]
        self.assertEqual([(len(chunk), count) for chunk, count in groups(batches, 2)], [(2, 3), (1, 2)])

    def test_tie_preserves_earlier_epoch(self):
        self.assertTrue(is_better(0, None))
        self.assertFalse(is_better(.75, .75))
        self.assertTrue(is_better(.76, .75))

    def test_membership(self):
        old = {"a": {"split": "train"}, "b": {"split": "dev"}}
        check_membership(old, old)
        for new in ({"a": old["a"]}, {"a": old["b"], "b": old["a"]}):
            with self.assertRaises(ValueError):
                check_membership(old, new)

    def test_unreviewed_dev(self):
        for ready, status in ((False, "ok"), (True, "pending"), (True, "revise")):
            with self.assertRaises(ValueError):
                check_review(ready, [dict(review_status=status)])

    def test_strict_scores(self):
        p = ("PERSON", 0, 2)
        truth = {"a": [p], "b": [p], "c": [p], "d": []}
        pred = {"a": [p], "b": [("PERSON", 0, 1)], "c": [("PROJECT", 0, 2)], "d": [p]}
        metrics = score(truth, pred)
        self.assertEqual(metrics["micro"]["tp"], 1)
        self.assertEqual(metrics["micro"]["fp"], 3)
        self.assertEqual(metrics["micro"]["fn"], 2)
        self.assertAlmostEqual(metrics["micro"]["f1"], 2 / 7)
        self.assertAlmostEqual(metrics["macro_f1"], 1 / 9)
        self.assertEqual(metrics["negative"]["false_positive_texts"], 1)
        self.assertEqual(score({"a": [p], "b": []}, {"a": [], "b": [p]})["micro"]["tp"], 0)
        with self.assertRaises(ValueError):
            score(truth, {})

    def test_local_save_and_reload(self):
        import torch
        from transformers import BertConfig, AutoModelForTokenClassification
        fast = tokenizer()
        config = BertConfig(vocab_size=len(fast), hidden_size=16, num_hidden_layers=1,
                            intermediate_size=32, num_attention_heads=2, **LABEL_OPTIONS)
        model = AutoModelForTokenClassification.from_config(config).eval()
        with TemporaryDirectory() as tmp:
            path = Path(tmp) / "best"
            save_best(model, fast, path)
            restored, other = load_best(path, "cpu")
            self.assertTrue((path / "model.safetensors").exists())
            self.assertTrue(torch.equal(model(**fast("甲乙", return_tensors="pt")).logits,
                                        restored(**other("甲乙", return_tensors="pt")).logits))
