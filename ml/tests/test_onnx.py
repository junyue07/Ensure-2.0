"""不下载权重。微型随机 BERT 只用于测试动态导出接口，不训练。"""
import sys
import unittest
from pathlib import Path
from tempfile import TemporaryDirectory
from unittest.mock import MagicMock

ML = Path(__file__).resolve().parents[1]
sys.path[:0] = [str(ML / "scripts"), str(ML / "src")]
from export_onnx import export
import torch
from transformers import BertConfig, BertForTokenClassification, BertForSequenceClassification
from onnx_bundle import (OPSET, CONTRACT, INPUTS, LABELS, RuntimeModel, check_files, check_graph,
                         resources, sha, signature, tokenizer_info, write)
from onnx_parity import Comparison, decisions, stats
from java_fixtures import CASES, utf16_map
from onnx_bundle import read
from ner_data import decode
from ner_decode import viterbi
from context_model import render


class ExportTests(unittest.TestCase):
    def test_contract(self):
        self.assertEqual((OPSET, CONTRACT["seed"], CONTRACT["max_length"]), (17, 42, 128))
        self.assertEqual(LABELS["ner"], ["O", "B-PERSON", "I-PERSON", "B-ORGANIZATION",
                                         "I-ORGANIZATION", "B-PROJECT", "I-PROJECT"])
        self.assertEqual(LABELS["context"], ["DISCLOSED", "UNDISCLOSED", "PLANNED", "UNKNOWN"])

    def test_special_ids(self):
        ids = {"[PAD]": 0, "[UNK]": 100, "[CLS]": 101, "[SEP]": 102, "[MASK]": 103,
               "[E1]": 21128, "[/E1]": 21129}
        fast = MagicMock(is_fast=True, all_special_ids=list(ids.values()))
        fast.encode.side_effect = lambda t, **opts: [ids[t]]
        fast.__len__.return_value = 21130
        self.assertEqual(tokenizer_info(fast, "context")["special_tokens"], ids)
        ids["[E1]"] = 100
        with self.assertRaises(ValueError):
            tokenizer_info(fast, "context")

    @staticmethod
    def batch(n, length):
        x = torch.arange(n*length).reshape(n, length) % 30
        mask = torch.ones_like(x)
        mask[-1, -1] = 0
        return dict(input_ids=x, attention_mask=mask, token_type_ids=torch.zeros_like(x))

    def dynamic(self, kind, cls):
        classes = len(LABELS[kind])
        config = BertConfig(vocab_size=32, hidden_size=16, num_hidden_layers=1, num_attention_heads=2,
                            intermediate_size=24, max_position_embeddings=128, num_labels=classes)
        with TemporaryDirectory() as tmp, torch.random.fork_rng(devices=[]), torch.no_grad():
            torch.manual_seed(42)
            model = cls(config).eval()
            file = Path(tmp) / "model.onnx"
            export(model, self.batch(2, 12), kind, file)
            runner = RuntimeModel(Path(tmp), kind, 1)
            self.assertEqual(tuple(signature(runner.runtime, kind)["inputs"]), INPUTS)
            for n, length in ((1, 8), (4, 32), (16, 128)):
                batch = self.batch(n, length)
                actual = runner(**batch).logits
                self.assertEqual(tuple(actual.shape), (n, length, 7) if kind == "ner" else (n, 4))
                self.assertEqual(stats(model(**batch).logits, actual)["outside"], 0)
            with self.assertRaises(ValueError):
                runner(**self.batch(1, 129))
            with self.assertRaises(ValueError):
                check_graph(file, [31, 16])

    def test_dynamic_ner(self):
        self.dynamic("ner", BertForTokenClassification)

    def test_dynamic_context(self):
        self.dynamic("context", BertForSequenceClassification)


class FileTests(unittest.TestCase):
    def setUp(self):
        tmp = TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)
        for k in (*resources("context"), "model.onnx"):
            (self.root / k).write_bytes(b"example")
        write(self.root / "labels.json", LABELS["context"])
        self.item = dict(files={f.name: sha(f) for f in self.root.iterdir()}, labels=LABELS["context"])
        check_files(self.root, "context", self.item)

    def test_changed_weight(self):
        (self.root / "model.onnx").write_bytes(b"changed")
        with self.assertRaises(ValueError):
            check_files(self.root, "context", self.item)

    def test_missing_tokenizer(self):
        (self.root / "added_tokens.json").unlink()
        with self.assertRaises(ValueError):
            check_files(self.root, "context", self.item)

    def test_invalid_manifest(self):
        self.item["files"]["../unlisted"] = "ignored"
        with self.assertRaises(ValueError):
            check_files(self.root, "context", self.item)

    def test_wrong_label_order(self):
        self.item["labels"] = LABELS["context"][::-1]
        with self.assertRaises(ValueError):
            check_files(self.root, "context", self.item)


class ParityTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.fixture = read(ML / "tests/fixtures/java-parity.json")

    def test_fixture_inputs(self):
        self.assertEqual(self.fixture["labels"], LABELS)
        cases = self.fixture["cases"]
        self.assertEqual([case["id"] for case in cases], list(CASES))
        for case in cases:
            self.assertEqual(case["ner"]["text"], CASES[case["id"]])
            for entry in (case["ner"], *case["context"]):
                table = utf16_map(entry["text"])
                width = len(entry["tokens"])
                self.assertLessEqual(width, 128)
                for name in (*INPUTS, "offset_mapping", "utf16_offsets"):
                    self.assertEqual(len(entry[name]), width)
                self.assertEqual(entry["utf16_offsets"], [[table[a], table[b]] for a,b in entry["offset_mapping"]])
                self.assertFalse(any(entry["token_type_ids"]))
        self.assertEqual(max(len(c["ner"]["tokens"]) for c in cases), 128)

    def test_fixture_cascade(self):
        # 用保存的真实 logits 在本地重放，无须加载任何完整模型。
        for case in self.fixture["cases"]:
            ner = case["ner"]
            scores = torch.tensor(ner["logits"])
            torch.testing.assert_close(scores.softmax(-1), torch.tensor(ner["scores"]))
            self.assertEqual(ner["argmax_bio"], [LABELS["ner"][i] for i in scores.argmax(-1).tolist()])
            path = viterbi(ner["logits"], ner["offset_mapping"])
            self.assertEqual(ner["constrained_bio"], [LABELS["ner"][i] for i in path])
            entities = case["entities"]
            spans, bad = decode(path, ner["offset_mapping"])
            self.assertEqual(bad, 0)
            self.assertEqual(spans, [(e["type"], e["start"], e["end"]) for e in entities])
            self.assertEqual([t["entity_index"] for t in case["context"]],
                             [i for i, e in enumerate(entities) if e["type"] == "PROJECT"])
            for e in entities:
                text = ner["text"].encode("utf-16-le")
                self.assertEqual(text[e["utf16_start"]*2:e["utf16_end"]*2].decode("utf-16-le"), e["surface"])
            for target in case["context"]:
                entity = entities[target["entity_index"]]
                self.assertEqual(target["text"], render("G", ner["text"], entity["start"], entity["end"]))
                i = target["input_ids"].index(21128)
                self.assertEqual(target["input_ids"][i:i+3], [21128, 103, 21129])
                logits = torch.tensor(target["logits"])
                self.assertEqual(entity["disclosure"], LABELS["context"][logits.argmax().item()])
                self.assertEqual(target["disclosure"], entity["disclosure"])
                torch.testing.assert_close(logits.softmax(-1), torch.tensor(target["scores"]))
                self.assertEqual(target["scores"], [entity["scores"][s] for s in LABELS["context"]])

    def test_offsets(self):
        self.assertEqual(utf16_map("甲🧭𠀀 乙"), [0, 1, 3, 5, 6, 7])

    def test_score_and_decision(self):
        a = torch.tensor([[.1, .2, .3, .4]])
        comp = Comparison()
        comp.compare("context", a, a+1e-6, ["sample"])
        self.assertFalse(comp.issues)
        comp.compare("context", a, a.flip(-1), ["sample"])
        self.assertEqual(comp.issues[0]["id"], "sample")

    def test_nonfinite(self):
        x = torch.tensor([[float("inf"), float("nan")]])
        self.assertEqual(stats(x, x)["outside"], 2)

    def test_joint(self):
        e = dict(type="PROJECT", start=2, end=4, surface="浮舟", disclosure="UNKNOWN")
        base = decisions(dict(entities=[e]))
        self.assertEqual(base, decisions(dict(entities=[dict(e, scores={})])))
        for update in (dict(disclosure="DISCLOSED"), dict(start=1), dict(surface="云帆"), dict(type="PERSON")):
            self.assertNotEqual(base, decisions(dict(entities=[dict(e, **update)])))


if __name__ == "__main__":
    unittest.main()
