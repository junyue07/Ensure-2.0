"""08C 回归仅使用合成候选和构造的决定文件，不读取个人复核记录。"""
import hashlib
import json
import tempfile
import unittest
from collections import Counter
from copy import deepcopy
from pathlib import Path

import build
import checks
import diagnose
import review
from generator import generate

ROOT = Path(__file__).resolve().parent


class ReviewTest(unittest.TestCase):
    def setUp(self):
        self.ids = {"demo1", "demo2", "demo3"}
        self.info = ({"candidates_sha256": "c" * 64, "sample_ids": ["demo1", "demo3"]}, self.ids)
        self.fixture = dict(schema="ensure-review-1", **self.info[0], decisions={
            "demo1": dict(status="ok", note=""), "demo2": dict(status="pending", note=""),
            "demo3": dict(status="revise", note="检查区间")})

    def test_status_counts_do_not_modify_input(self):
        before = deepcopy(self.fixture)
        counts = review.validate(self.fixture, self.info)
        self.assertEqual(counts["sample"], dict(pending=0, ok=1, revise=1))
        self.assertEqual(counts["outside"], dict(pending=1, ok=0, revise=0))
        self.assertEqual(before, self.fixture)

    def test_wrong_schema_digest_sample(self):
        for field, value in (("schema", "other"), ("candidates_sha256", "x" * 64),
                             ("sample_ids", ["demo3", "demo1"]), ("sample_ids", ["demo1", "demo1"]),
                             ("sample_ids", ["demo1"]), ("other", 0)):
            with self.subTest(field=field), self.assertRaises(ValueError):
                review.validate({**self.fixture, field: value}, self.info)

    def test_missing_extra_or_unknown_decision(self):
        for key in ("demo1", "demo2", "extra"):
            data = deepcopy(self.fixture)
            if key == "extra":
                data["decisions"][key] = dict(status="pending", note="")
            else:
                del data["decisions"][key]
            with self.assertRaises(ValueError):
                review.validate(data, self.info)

    def test_record_validation(self):
        for record in (dict(status="done", note=""), dict(status="ok", note=0), dict(status="pending"), None):
            self.fixture["decisions"]["demo1"] = record
            with self.assertRaises(ValueError):
                review.validate(self.fixture, self.info)

    def test_duplicate_key(self):
        with self.assertRaises(ValueError):
            json.loads('{"status":"pending","status":"ok"}', object_pairs_hook=review.unique_object)

    def test_missing_review(self):
        with tempfile.TemporaryDirectory() as tmp:
            with self.assertRaisesRegex(ValueError, "未找到"):
                review.read_review(Path(tmp) / "absent.json", ROOT / "batch-02")

    def test_manifest_matches_both_checklists(self):
        self.assertEqual(review.browser_manifest(), (ROOT / "batches.js").read_text(encoding="utf-8"))
        for batch, n in ((1, 24), (2, 32)):
            path = ROOT / f"batch-{batch:02}"
            info, ids = review.manifest(path)
            self.assertEqual(info["sample_ids"], [r["id"] for r in build.select(*generate(batch=batch))])
            self.assertEqual(len(info["sample_ids"]), n)
            self.assertEqual(len(ids), 240)
            self.assertEqual(hashlib.sha256((path / "candidates.jsonl").read_bytes()).hexdigest(),
                             info["candidates_sha256"])


class DiagnosticsTest(unittest.TestCase):
    def test_scan_every_offset_and_codepoint(self):
        self.assertEqual(diagnose.scan("计划"), set())
        self.assertEqual(diagnose.scan("😀水计划工程课题"),
                         {("PROJECT", 0, 4), ("PROJECT", 2, 6), ("PROJECT", 4, 8)})

    def test_exact_type_start_and_end(self):
        rows = [dict(text="清风工程", entities=[dict(type=kind, start=a, end=b)])
                for kind, a, b in (("PROJECT", 0, 4), ("ORGANIZATION", 0, 4),
                                    ("PROJECT", 1, 4), ("PROJECT", 0, 3))]
        scores = diagnose.baseline(rows)
        self.assertEqual((scores["tp"], scores["fp"], scores["fn"]), (1, 3, 2))
        self.assertEqual(scores["precision"], 0.25)
        self.assertAlmostEqual(scores["f1"], 2 / 7)

    def test_reproduce_first_baseline(self):
        result = diagnose.analyze(ROOT / "batch-01")["baseline"]
        self.assertEqual([result[key] for key in ("tp", "fp", "fn")], [184, 17, 8])
        self.assertAlmostEqual(result["f1"], 0.9364, places=4)

    def test_comparison_matches_files(self):
        stats = {name: diagnose.analyze(ROOT / name) for name in ("batch-01", "batch-02")}
        self.assertEqual(json.loads(json.dumps(stats)), json.loads((ROOT / "bias.json").read_text(encoding="utf-8")))
        for report in stats.values():
            self.assertEqual(sum(report["text_lengths"].values()), 240)
            for scope in ("single", "dual"):
                for counts in report["keyword_presence"][scope].values():
                    self.assertEqual(counts["samples"], 24)
                    self.assertTrue(all(0 <= n <= 24 for n in counts.values()))


class BatchTwoTest(unittest.TestCase):
    def setUp(self):
        self.rows, self.meta = generate(batch=2)

    def test_quotas(self):
        stats = checks.validate(self.rows, self.meta, 2)
        self.assertEqual(stats["categories"], checks.QUOTAS)
        self.assertEqual(stats["types"]["PROJECT"], 192)
        self.assertEqual(set(stats["disclosure"].values()), {48})
        self.assertEqual({m["status"] for m in self.meta}, {"pending"})

    def test_version_and_separation(self):
        first, meta = generate()
        pilot = checks.pilot()
        checks.check_links(self.rows, self.meta, first + pilot, meta)
        self.assertTrue({r["id"] for r in self.rows}.isdisjoint(r["id"] for r in first + pilot))
        self.assertNotEqual(self.meta[0]["seed"], meta[0]["seed"])
        self.assertNotEqual(self.meta[0]["version"], meta[0]["version"])

    def test_diagnose_diversity(self):
        report = diagnose.describe(self.rows, self.meta)
        self.assertTrue(all(n >= 20 for n in report["project_bands"].values()))
        self.assertGreaterEqual(report["other_suffix_rate"], 0.5)
        self.assertGreaterEqual(report["person_3plus_rate"], 0.5)
        self.assertGreaterEqual(report["keyword_presence"]["single"]["PLANNED"]["neither_first"], 12)
        self.assertGreater(report["keyword_presence"]["single"]["DISCLOSED"]["首次"], 0)
        self.assertIn(4, report["entities"]["PERSON"]["lengths"])
        orgs = {e["surface"] for r in self.rows for e in r["entities"] if e["type"] == "ORGANIZATION"}
        for word in ("大学", "学院", "实验室", "研究院", "研究中心", "联合"):
            self.assertTrue(any(word in org for org in orgs))

    def test_reject_concentration(self):
        with self.assertRaises(ValueError):
            checks.diversity(generate()[0])
        next(e for r in self.rows for e in r["entities"] if e["type"] == "PROJECT")["surface"] = "甲" * 65
        with self.assertRaises(ValueError):
            checks.diversity(self.rows)

    def test_strata_and_controls(self):
        sample = build.select(self.rows, self.meta)
        lookup = {m["id"]: m for m in self.meta}
        self.assertEqual(Counter(lookup[r["id"]]["category"] for r in sample),
                         dict(single=12, dual=10, other=4, negative=6))
        self.assertTrue(any(e["type"] == "PROJECT" and len(e["surface"]) >= 17
                            for r in sample for e in r["entities"]))
        self.assertTrue(any("。" in r["text"][:-1] for r in sample))
        self.assertTrue(any("课程设计" in r["text"] and not r["entities"] for r in sample))
        self.assertTrue(any(a["end"] == b["start"] for r in sample
                            for a, b in zip(r["entities"], r["entities"][1:])))

    def test_broken_link(self):
        first, meta = generate()
        self.meta[0]["rewrite_of"] = meta[0]["id"]
        with self.assertRaises(ValueError):
            checks.check_links(self.rows, self.meta, first, meta)

    def test_hard_negatives(self):
        negatives = [r["text"] for r in self.rows if not r["entities"]]
        for word in ("研究计划", "学习计划", "软件工程专业", "科研项目管理办法", "课程设计题目", "公开课", "论文标题"):
            self.assertTrue(any(word in t for t in negatives))
        ids = {e["surface"] for r in self.rows for e in r["entities"] if e["type"] == "STUDENT_ID"}
        self.assertTrue(any(i.startswith("0") and "工单号" + i in t for i in ids for t in negatives))

    def test_batch_two_replay(self):
        with tempfile.TemporaryDirectory() as root:
            outputs = build.write(Path(root), batch=2)
            for name, data in outputs.items():
                self.assertEqual(data, (ROOT / "batch-02" / name).read_bytes())
                self.assertNotIn(b"\r", data)
            self.assertEqual(outputs, build.verify(Path(root)))
