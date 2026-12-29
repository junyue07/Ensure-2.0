"""离线使用真实分词器，训练能力另由 smoke_ner.py 在 CUDA 上验证。"""
import sys
import unittest
from pathlib import Path
from tempfile import TemporaryDirectory

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "scripts"))

from check_offsets import CASES, inspect
from download_model import verify
from fixtures import IGNORE, LABELS, SAMPLES, align, encode, examples
from runtime import configure, tokenizer


class OffsetTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        configure()
        cls.fast = tokenizer()

    def test_bio_for_four_samples(self):
        rows = examples(self.fast)
        expected = [
            [1, 2, 0, 0, 0, 5, 6, 6, 6] + [0] * 6,
            [1, 2, 2, 0, 0, 0, 3] + [4] * 6 + [0],
            [5] + [6] * 5 + [0] * 7,
            [0] * 11,
        ]
        self.assertEqual(len(LABELS), 7)
        for row, labels in zip(rows, expected, strict=True):
            self.assertEqual(row["labels"], [IGNORE] + labels + [IGNORE] * (127 - len(labels)))

    def test_full_length(self):
        for row in examples(self.fast, full=True):
            self.assertEqual(row["attention_mask"], [1] * 128)
            self.assertEqual(row["labels"].count(IGNORE), 2)

    def test_original_code_points(self):
        for text in CASES:
            with self.subTest(text=text):
                rows = inspect(self.fast, text)
                self.assertEqual("".join(text[a:b] for _, a, b, _ in rows), "".join(text.split()))
        self.assertEqual([(a, b, s) for _, a, b, s in inspect(self.fast, "甲🧭乙𠀀丙")],
                         [(i, i + 1, c) for i, c in enumerate("甲🧭乙𠀀丙")])

    def test_unknown_and_partial_span(self):
        text = "甲🧭🧭乙"
        item = encode(self.fast, text)
        self.assertIn(("[UNK]", 1, 3, "🧭🧭"), inspect(self.fast, text))
        self.assertEqual(align(text, [(1, 3, "PROJECT", "🧭🧭")], item)[2], 5)
        with self.assertRaises(ValueError):
            align(text, [(1, 2, "PROJECT", "🧭")], item)

    def test_whitespace_and_gaps(self):
        text = " 甲\t乙\n丙 "
        self.assertEqual([a for _, a, _, _ in inspect(self.fast, text)], [1, 3, 5])
        with self.assertRaises(ValueError):
            align(text, [(1, 4, "PROJECT", "甲\t乙")], encode(self.fast, text))

    def test_invalid_annotations(self):
        text, spans = SAMPLES[0]
        item = encode(self.fast, text)
        for bad in (spans + spans, [(0, 2, "PERSON", "甲乙")], [(-1, 1, "PERSON", "")]):
            with self.assertRaises(ValueError):
                align(text, bad, item)

    def test_truncated_annotation(self):
        text, spans = SAMPLES[0]
        item = self.fast(text, max_length=5, truncation=True, return_offsets_mapping=True,
                         return_special_tokens_mask=True)
        with self.assertRaises(ValueError):
            align(text, spans, item)


class IntegrityTest(unittest.TestCase):
    def test_reject_wrong_weight_checksum(self):
        with TemporaryDirectory() as directory:
            path = Path(directory) / "test.tmp"
            path.write_bytes(b"invalid")
            with self.assertRaises(ValueError):
                verify(path, "0" * 64)
