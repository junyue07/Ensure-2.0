"""10B 离线测试，只构造微型 BERT，不运行正式微调。"""
import sys
import unittest
from pathlib import Path
from tempfile import TemporaryDirectory

ML = Path(__file__).resolve().parents[1]
sys.path[:0] = [str(ML / "scripts"), str(ML / "src")]
from train_context import orders, train_batches
import torch
from transformers import BertConfig, AutoModelForSequenceClassification
from runtime import tokenizer
from context_model import (OPTIONS, configure_model, render, classify_targets, load_saved, encode)
from context_rules import PUBLIC, PRIVATE, UNKNOWN, PLAN
from context_data import extended
from context_experiment import threshold, isolate, association, check_full
from context_summary import stats, paired
from context_metrics import evaluate
from ner_train import groups
from ner_model import save_best


def item(i, label):
    return dict(mention_id=i, source_sample_id="x", text="甲与乙", target_start=i, target_end=i+1,
                disclosure=label, label=0 if label == PUBLIC else 1)


def output(label, public_score):
    return dict(prediction=label, scores={PUBLIC: public_score}, logits=[public_score])


class InputsTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.base = tokenizer()
        cls.fast = extended(cls.base)[0]

    def test_target_variants(self):
        text = "𠀀🧭山青和山青"
        self.assertEqual(render("E", text, 2, 4), render("E", text, 5, 7))
        self.assertEqual(render("F", text, 5, 7), "𠀀🧭山青和[E1]山青[/E1]")
        self.assertEqual(render("G", text, 2, 4), "𠀀🧭[E1][MASK][/E1]和山青")

    def test_one_mask_any_length(self):
        for name in ("云", "云帆技术与应用研发专项"):
            row = dict(text=name+"已发布", target_start=0, target_end=len(name))
            ids = encode(self.fast, "G", row, 128)
            self.assertEqual(ids.count(self.fast.mask_token_id), 1)
            self.assertEqual(ids, encode(self.fast, "G", dict(row, disclosure=UNKNOWN), 128))

    def test_conflicting_hard_labels(self):
        items = [item(0, PUBLIC), item(2, PRIVATE)]
        ids = [encode(self.base, "E", m, 128) for m in items]
        batch = next(train_batches([0, 1], ids, items, 8, 0))
        self.assertEqual(ids[0], ids[1])
        self.assertEqual(batch["labels"].tolist(), [0, 1])
        self.assertEqual(set(batch), {"input_ids", "attention_mask", "labels"})

    def test_order_and_tail(self):
        order = orders(312, 42, 5)
        self.assertEqual(order, orders(312, 42, 5))
        self.assertNotEqual(order, orders(312, 123, 5))
        loader = train_batches(order[0], [(1, 2)]*312, [item(0, PUBLIC)]*312, 8, 0)
        self.assertEqual([n for chunk, n in groups(loader, 2)], [16]*19 + [8])

    def test_marker_trainability_and_reload(self):
        cfg = BertConfig(vocab_size=len(self.base), hidden_size=12, intermediate_size=24,
                         num_hidden_layers=1, num_attention_heads=2, **OPTIONS)
        model = AutoModelForSequenceClassification.from_config(cfg)
        configure_model(model, self.fast, "F", 128)
        weight = model.get_input_embeddings().weight
        self.assertEqual(len(weight), len(self.base)+2)
        ids = self.fast.convert_tokens_to_ids(["[E1]", "[/E1]"])
        model(**self.fast("[E1]甲[/E1]已公开", return_tensors="pt"), labels=torch.tensor([0])).loss.backward()
        self.assertTrue((weight.grad[ids].norm(dim=1) > 0).all())
        args = ("甲与乙", [(0, 1), (2, 3)])
        pred = classify_targets(model, self.fast, *args)
        self.assertEqual([r["target_surface"] for r in pred], ["甲", "乙"])
        with TemporaryDirectory() as directory:
            save_best(model, self.fast, directory)
            reloaded, fast = load_saved(directory, "cpu")
            self.assertEqual(classify_targets(reloaded, fast, *args), pred)

    def test_e_infers_once(self):
        cfg = BertConfig(vocab_size=len(self.base), hidden_size=12, intermediate_size=24,
                         num_hidden_layers=1, num_attention_heads=2, **OPTIONS)
        model = configure_model(AutoModelForSequenceClassification.from_config(cfg), self.base, "E", 128)
        sizes = []
        hook = model.register_forward_hook(lambda m, a, out: sizes.append(len(out.logits)))
        pred = classify_targets(model, self.base, "甲与乙", [(0, 1), (2, 3)])
        hook.remove()
        self.assertEqual(sizes, [1])
        self.assertEqual(pred[0]["scores"], pred[1]["scores"])


class EvaluationTest(unittest.TestCase):
    def test_isolation(self):
        r = dict(source_sample_id="a", mention_id="x", text="甲", target_surface="甲")
        s = dict(source_sample_id="b", mention_id="y", text="乙", target_surface="乙")
        isolate([r], [s])
        for k in r:
            with self.assertRaises(ValueError):
                isolate([r], [dict(s, **{k: r[k]})])

    def test_sentence_guard(self):
        with self.assertRaises(ValueError):
            check_full([item(0, PUBLIC), item(2, PRIVATE)], [output(PUBLIC, .6), output(PRIVATE, .1)])

    def test_association(self):
        rows = [item(0, PUBLIC), item(2, PRIVATE)]
        for pred, category in (((PUBLIC, PRIVATE), "both"), ((PRIVATE, PUBLIC), "swap"),
                               ((PRIVATE, PRIVATE), "second_only"), ((PUBLIC, PUBLIC), "first_only")):
            result = association(rows, pred)
            self.assertEqual(result[category]["n"], 1)
            self.assertEqual(result["same"]["n"], int(pred[0] == pred[1]))

    def test_confusion_and_risk(self):
        m, mat, risk = evaluate([item(0, PUBLIC), item(2, PLAN)], [PUBLIC, PUBLIC])
        self.assertEqual(mat[2], [1, 0, 0, 0])
        self.assertEqual(m["dual_exact"]["rate"], 0)
        self.assertEqual(risk["non_public_as_public"]["rate"], 1)
        self.assertIsNone(risk[UNKNOWN]["rate"])

    def test_threshold(self):
        rows = [item(0, PUBLIC), item(2, UNKNOWN), item(3, PLAN)]
        preds = [output(PUBLIC, .70), output(PUBLIC, .69), output(PLAN, .15)]
        self.assertEqual(threshold(rows, preds, None)["false_public"]["n"], 1)
        result = threshold(rows, preds, .7)
        self.assertEqual(result["recall"]["rate"], 1)
        self.assertEqual(result["false_public"]["n"], 0)
        self.assertEqual(result["fallback"]["n"], 1)

    def test_seed_statistics(self):
        self.assertEqual(stats([1, 2, 3]), dict(mean=2, std=1, n=3))
        self.assertIsNone(stats([None])["mean"])
        self.assertIsNone(stats([1])["std"])
        with self.assertRaises(ValueError):
            paired([], [])
