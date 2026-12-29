"""08B 只验证离线数据，不依赖运行时或复核决定文件。"""
import tempfile
import unittest
from collections import Counter, defaultdict
from pathlib import Path

import build
import checks


class DatasetTest(unittest.TestCase):
    def setUp(self):
        self.rows, self.meta = build.generate()
        self.by_id = {m["id"]: m for m in self.meta}

    def reject(self):
        with self.assertRaises(ValueError):
            checks.validate(self.rows, self.meta)

    def test_pilot_regression(self):
        pilot = checks.pilot()
        self.assertEqual(len(pilot), 49)
        self.assertEqual(sum(len(r["entities"]) for r in pilot), 91)
        self.assertEqual([e["disclosure"] for r in pilot if r["id"] in {"p007", "p027", "p049"}
                          for e in r["entities"] if e["type"] == "PROJECT"], ["PLANNED", "UNKNOWN", "PLANNED"])

    def test_quotas_and_provenance(self):
        stats = checks.validate(self.rows, self.meta)
        self.assertEqual(stats["categories"], dict(single=96, dual=48, other=48, negative=48))
        self.assertEqual(stats["disclosure"], dict(DISCLOSED=48, UNDISCLOSED=48, PLANNED=48, UNKNOWN=48))
        self.assertEqual(stats["types"]["PROJECT"], 192)
        self.assertEqual(len({m["family"] for m in self.meta}), 60)
        self.assertEqual(len({r["group"] for r in self.rows}), 36)
        self.assertTrue(all(m["status"] == "pending" and m["source"] == "synthetic"
                            and m["seed"] == 20261229 for m in self.meta))

    def test_swapped_ownership(self):
        pairs = defaultdict(list)
        for r in self.rows:
            m = self.by_id[r["id"]]
            if m["category"] == "dual":
                pairs[m["contrast"]].append({e["surface"]: e["disclosure"] for e in r["entities"]
                                             if e["type"] == "PROJECT"})
        self.assertEqual(len(pairs), 24)
        for first, second in pairs.values():
            self.assertEqual(first.keys(), second.keys())
            a, b = first
            self.assertNotEqual(first[a], first[b])
            self.assertEqual((first[a], first[b]), (second[b], second[a]))

    def test_emoji_adjacent_and_repeated(self):
        emoji = next(r for r in self.rows if r["text"].startswith("🎓"))
        self.assertEqual(emoji["entities"][0]["start"], 1)
        self.assertTrue(any(a["end"] == b["start"] for r in self.rows
                            for a, b in zip(r["entities"], r["entities"][1:])))
        self.assertTrue(any(len({e["surface"] for e in r["entities"]}) < len(r["entities"])
                            for r in self.rows))
        emoji["entities"][0]["start"] += 1
        self.reject()

    def test_ticket_not_student(self):
        ids = {e["surface"] for r in self.rows for e in r["entities"] if e["type"] == "STUDENT_ID"}
        self.assertEqual({len(i) for i in ids}, {10, 12})
        self.assertEqual({(len(i), i.startswith("0")) for i in ids},
                         {(10, True), (10, False), (12, True), (12, False)})
        self.assertTrue(any("工单号" + s in r["text"] and not r["entities"]
                            for s in ids if s.startswith("0") for r in self.rows))

    def test_negative(self):
        negatives = [r for r in self.rows if not r["entities"]]
        self.assertEqual(len(negatives), 48)
        negatives[0]["entities"] = [{"start": 0, "end": 1, "surface": negatives[0]["text"][0], "type": "PERSON"}]
        self.reject()

    def test_duplicate_id(self):
        self.rows[0]["id"] = self.rows[1]["id"]
        self.reject()

    def test_orphan(self):
        self.meta[0]["id"] = "orphan"
        self.reject()

    def test_pending_only(self):
        self.meta[0]["status"] = "ok"
        self.reject()

    def test_invalid_type_and_label(self):
        for key, value in (("type", "OTHER"), ("disclosure", "PUBLIC")):
            with self.subTest(key=key):
                entity = next(e for r in self.rows for e in r["entities"] if e["type"] == "PROJECT")
                old = entity[key]
                entity[key] = value
                self.reject()
                entity[key] = old

    def test_non_project_disclosure(self):
        next(e for r in self.rows for e in r["entities"] if e["type"] == "PERSON")["disclosure"] = "UNKNOWN"
        self.reject()

    def test_mistarget_preserves_counts(self):
        row = next(r for r in self.rows if self.by_id[r["id"]]["category"] == "dual")
        a, b = [e for e in row["entities"] if e["type"] == "PROJECT"]
        a["disclosure"], b["disclosure"] = b["disclosure"], a["disclosure"]
        self.reject()

    def test_reversed_pair_still_swaps_but_disagrees_with_template(self):
        for r in self.rows:
            if self.by_id[r["id"]]["family"] == "dual-06":
                a, b = [e for e in r["entities"] if e["type"] == "PROJECT"]
                a["disclosure"], b["disclosure"] = b["disclosure"], a["disclosure"]
        self.reject()

    def test_out_of_bounds_and_bool(self):
        row = next(r for r in self.rows if r["entities"])
        row["entities"][0]["end"] = len(row["text"]) + 1
        self.reject()
        with self.assertRaises(ValueError):
            checks.check_row(dict(id="case", group="g", text="甲乙", entities=[
                dict(start=False, end=2, surface="甲乙", type="PERSON")]))

    def test_project_links_do_not_join_unrelated_topics(self):
        owners = defaultdict(set)
        ids = defaultdict(set)
        for m in self.meta:
            for name, project_id in m["project_ids"].items():
                owners[name].add(m["source_id"])
                ids[name].add(project_id)
        self.assertEqual(len(owners), 48)
        self.assertTrue(all(len(v) == 1 for v in (*owners.values(), *ids.values())))
        self.assertEqual(len(set.union(*ids.values())), 48)

    def test_nested_and_crossing(self):
        row = next(r for r in self.rows if len(r["entities"]) > 1)
        first = row["entities"][0]
        for end in (first["end"], first["end"] + 1):
            start = first["start"] + 1
            row["entities"].insert(1, dict(type="PERSON", start=start, end=end, surface=row["text"][start:end]))
            self.reject()
            row["entities"].pop(1)

    def test_invalid_email(self):
        with self.assertRaises(ValueError):
            checks.check_row(dict(id="case", group="g", text="@example.org", entities=[
                dict(start=0, end=12, surface="@example.org", type="EMAIL")]))

    def test_duplicates_and_near(self):
        def row(key, text):
            return dict(id=key, text=text)
        data = [row("a", "Ａ B项目本周完成验收"), row("b", "ab项目本周完成验收"), row("c", "ab项目下周完成验收")]
        report = checks.compare(data, [row("p", data[0]["text"])], {"a": "x", "b": "x", "c": "x"})
        self.assertEqual(report["raw"]["cross"], [["a", "p"]])
        self.assertEqual(len(report["normalized"]["within"]), 1)
        self.assertEqual(len(report["normalized"]["cross"]), 2)
        self.assertTrue(any(x["intentional"] for x in report["near"]))
        self.assertTrue(any(not x["intentional"] for x in report["near"]))

    def test_review_strata(self):
        rows = build.select(self.rows, self.meta)
        self.assertEqual(len(set(r["id"] for r in rows)), 24)
        self.assertEqual(Counter(self.by_id[r["id"]]["category"] for r in rows),
                         dict(single=8, dual=8, other=4, negative=4))
        groups = Counter(self.by_id[r["id"]]["contrast"] for r in rows)
        self.assertEqual(sorted(n for k, n in groups.items() if k.startswith("single")), [4, 4])
        self.assertEqual(sorted(n for k, n in groups.items() if k.startswith("dual")), [2] * 4)
        self.assertTrue(any("首次向公众介绍" in r["text"] for r in rows))
        self.assertEqual({e["disclosure"] for r in rows if "首次向公众介绍" in r["text"]
                          for e in r["entities"] if e["type"] == "PROJECT"}, {"PLANNED", "UNKNOWN"})
        self.assertTrue(any(e["type"] == "STUDENT_ID" and e["surface"].startswith("0")
                            for r in rows for e in r["entities"]))

    def test_reproducible_and_tamper_detection(self):
        with tempfile.TemporaryDirectory() as root:
            a, b = Path(root) / "a", Path(root) / "b"
            build.write(a)
            build.write(b)
            build.verify(a)
            for name in ("candidates.jsonl", "metadata.jsonl", "report.json", "review.md"):
                data = (a / name).read_bytes()
                self.assertNotIn(b"\r", data)
                self.assertEqual(data, (b / name).read_bytes())
            (a / "metadata.jsonl").write_bytes(b"")
            with self.assertRaises(ValueError):
                build.verify(a)

    def test_seed(self):
        self.assertEqual(build.generate(8), build.generate(8))
        self.assertNotEqual(self.rows, build.generate(8)[0])
        checks.validate(*build.generate(8))

    def test_never_overwrite(self):
        with tempfile.TemporaryDirectory() as root:
            review = Path(root) / "review.json"
            review.write_bytes(b"untouched")
            with self.assertRaises(FileExistsError):
                build.write(Path(root))
            self.assertEqual(review.read_bytes(), b"untouched")


if __name__ == "__main__":
    unittest.main()
