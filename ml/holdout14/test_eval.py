"""仅构造小样本、固定 logits 和临时目录，不加载真实模型或真实标注。"""
from pathlib import Path
from tempfile import TemporaryDirectory
from types import SimpleNamespace
import unittest
from unittest.mock import Mock, patch

import run
import torch
import onnx_bundle
from holdout import parse
from holdout_lock import encode, immutable
from joint_model import Joint
from metrics import join, score, recount
from report import artifacts
from seal14 import payload, digest


class EvaluationTest(unittest.TestCase):
    def setUp(self):
        self.row = parse("📘〔D:甲乙〕与〔Q:甲乙〕")
        self.gold = self.row["entities"]
        self.a, self.b = self.gold

    def compute(self, pred, oracle=None):
        r = self.row
        output = dict(id=r["id"], raw=[], bio=pred, suffix=[], quote=[])
        controls = dict(id=r["id"], oracle=self.gold if oracle is None else oracle)
        rows = join([r], [r], [output], [controls])
        data = score(rows)
        recount(rows, data)
        return data

    def test_empty(self):
        d = self.compute([])
        self.assertIsNone(d["joint"]["bio"]["precision"])
        self.assertEqual(d["joint"]["bio"]["fn"], 2)
        self.assertIsNone(d["dual"]["bio"]["same"]["exact"]["rate"])

    def test_position_and_emoji(self):
        self.assertEqual([e["start"] for e in self.gold], [1, 4])
        dual = self.compute([self.b])["dual"]["bio"]["different"]
        self.assertEqual([dual[k]["n"] for k in ("first", "second", "mentions", "exact")], [0, 1, 1, 0])

    def test_extra_not_perfect(self):
        extra = self.a | dict(start=3, end=4, surface="与")
        d = self.compute([self.a, extra, self.b])["dual"]["bio"]["all"]
        self.assertEqual((d["mentions"]["n"], d["exact"]["n"]), (2, 0))

    def test_boundary(self):
        j = self.compute([self.a | dict(start=2, surface="乙"), self.b])["joint"]["bio"]
        self.assertEqual((j["located"], j["tp"], j["fp"], j["fn"]), (1, 1, 1, 1))

    def test_state_and_risk(self):
        pred = [self.a, self.b | dict(disclosure="DISCLOSED")]
        d = self.compute(pred, pred)
        j = d["joint"]["bio"]
        self.assertEqual((j["located"], j["tp"], j["fp"], j["fn"]), (2, 1, 1, 1))
        self.assertEqual(d["risk"]["non_public_as_public"]["n"], 1)
        self.assertEqual(d["matrix"][3][0], 1)
        self.assertAlmostEqual(d["context"]["macro_f1"], 1/3)

    def test_empty_text_group_with_fp(self):
        self.row = parse("📘甲乙")
        d = self.compute([self.a], [])
        self.assertEqual(d["ner"]["bio"]["no_project"]["n"], 1)
        self.assertEqual(d["ner"]["bio"]["empty"]["n"], 1)
        self.assertEqual(d["joint"]["bio"]["fp"], 1)
        self.assertIsNone(d["context"]["accuracy"]["rate"])

    def test_invalid(self):
        for rows in ([], [self.row]*2):
            with self.assertRaises(ValueError):
                join([self.row], rows, [self.row], [self.row])
        for pred, oracle in (([], [self.a]), ([self.b, self.b], self.gold),
                             ([self.a | dict(end=9)], self.gold)):
            with self.assertRaises(ValueError):
                self.compute(pred, oracle)

    def test_incomplete(self):
        with TemporaryDirectory() as folder:
            with self.assertRaises(ValueError):
                run.evaluate({}, Path(folder))

    def test_end_to_end_copy(self):
        # 一个临时批次，两种解码共享一次 NER 前向。G 只收到当前提及替换后的正文。
        engine = Joint.__new__(Joint)
        logits = torch.zeros(1, 8, 7)
        for i, label in enumerate([0, 0, 5, 6, 0, 5, 6, 0]):
            logits[0, i, label] = 1
        model = Mock(device="cpu", return_value=SimpleNamespace(logits=logits))
        fast = Mock(pad_token_id=0, return_value=dict(input_ids=list(range(8)),
                    offset_mapping=[(0, 0), *((i, i+1) for i in range(6)), (0, 0)]))
        engine.ner = model, fast
        ctx = Mock(device="cpu", config=SimpleNamespace(context_limit=128),
                   return_value=SimpleNamespace(logits=torch.eye(4)[[0, 3]]))
        tokenizer = Mock(pad_token_id=0, mask_token_id=8)
        tokenizer.convert_tokens_to_ids.return_value = [7, 9]
        tokenizer.encode.return_value = [101, 7, 8, 9, 102]
        engine.context = {"G": (ctx, tokenizer)}
        with TemporaryDirectory() as tmp:
            root = Path(tmp)
            files = payload([self.row])
            for name, blob in files.items():
                immutable(root / name, blob)
            meta = dict(contract={}, base_commit="test", isolation_scope="test", text_count=1,
                        outputs={k: digest(v) for k, v in files.items()},
                        distribution=dict(types={"PROJECT": 2}))
            with patch.object(run, "SEALED", root), patch.object(run, "OUT", root/"out"), \
                    patch.object(onnx_bundle, "verify", return_value={"contract": {}}), \
                    patch.object(onnx_bundle, "OnnxJoint", return_value=engine), \
                    patch.object(torch, "set_num_threads"), patch.object(torch, "set_num_interop_threads"):
                run.first_run(meta)
                self.assertEqual(model.call_count, 1)
                self.assertEqual(tokenizer.encode.call_args_list[0].args[0], "📘[E1][MASK][/E1]与甲乙")
                results, rows = run.evaluate(meta, run.OUT)
                self.assertEqual(results["joint"]["bio"]["tp"], 2)
                self.assertEqual(len(artifacts(results, rows, meta, None)), 4)
                with self.assertRaises(ValueError):
                    run.first_run(meta)
                (run.OUT / "oracle.jsonl").write_bytes(b"")
                with self.assertRaises(ValueError):
                    run.evaluate(meta, run.OUT)
