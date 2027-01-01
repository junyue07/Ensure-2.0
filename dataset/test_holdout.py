"""只用独立微型副本，不触碰真实复核记录。"""
from copy import deepcopy
from pathlib import Path
import tempfile
import unittest

from holdout import BATCH, SCHEMA, check_progress, parse, ready, distribution
from holdout_history import audit
from holdout_lock import immutable, read


class BlindTest(unittest.TestCase):
    def setUp(self):
        self.rows = [parse("📘〔P:甲乙〕借书，〔P:甲乙〕还书。"), parse("明晚停课。")]
        self.data = dict(schema=SCHEMA, batch=BATCH, candidates_sha256="test",
                         records=[dict(id=r["id"], status="pending", initial=None, draft=None, note="")
                                  for r in self.rows])
        self.clean = dict(missing=[], conflicts=[])

    def check(self):
        return check_progress(self.data, self.rows, "test")

    def test_repeated_and_adjacent(self):
        self.assertEqual([(e["start"],e["end"]) for e in self.rows[0]["entities"]],[(1,3),(6,8)])
        item = parse("〔N:甲校〕〔P:乙丙〕：〔L:丁〕与〔Q:丁〕")
        self.assertEqual(distribution([item])["pairs"],{"PLANNED/UNKNOWN":1})

    def test_no_decision_or_conflict(self):
        for status in ("pending","conflict"):
            self.data["records"][0]["status"]=status
            counts, final = self.check()
            self.assertEqual(counts[status],1 if status=="conflict" else 2)
            self.assertFalse(final)
            self.assertFalse(ready(counts,2,True,self.clean,[]))

    def test_before_blind_answer(self):
        self.data["records"][1].update(status="confirmed",draft=[])
        with self.assertRaises(ValueError):
            self.check()

    def test_whole_copy_and_version_gate(self):
        original = deepcopy(self.rows)
        for d, row in zip(self.data["records"],self.rows):
            d.update(initial=[],draft=row["entities"],status="confirmed")
        counts, final = self.check()
        self.assertTrue(ready(counts,2,True,self.clean,[]))
        self.assertEqual(counts["changed_after_first"],1)
        self.assertEqual(final,original)
        self.assertFalse(ready(counts,2,False,self.clean,[]))
        self.assertFalse(ready(counts,2,True,self.clean,["offset"]))
        for field in self.clean:
            self.assertFalse(ready(counts,2,True,self.clean|{field:["problem"]},[]))
        self.data["records"][0]["draft"]=[]
        self.assertEqual(self.check()[0]["modified"],1)
        self.assertEqual(original,self.rows)

    def test_missing_duplicate_and_mismatch(self):
        original = deepcopy(self.data)
        for field in ("batch","schema","candidates_sha256"):
            self.data=original|{field:"wrong"}
            with self.assertRaises(ValueError):
                self.check()
        for rows in ([], original["records"][:1], original["records"][:1]*2):
            self.data=original|{"records":rows}
            with self.assertRaises(ValueError):
                self.check()

    def test_overlap_type_state_surface_and_offset(self):
        r = self.data["records"][0]
        e=self.rows[0]["entities"][0]
        for broken in ([e,e],[e|{"end":100}],[e|{"start":True}],[e|{"surface":"aa"}],
                       [e|{"type":"EMAIL"}],[e|{"type":"PROJECT","disclosure":"BAD"}]):
            r["draft"]=broken
            with self.assertRaises(ValueError):
                self.check()

    def test_overlap_in_history(self):
        old=parse("〔D:样例一〕开题。")|{"category":"test"}
        for text in ("〔D:样例一〕开题。","〔U:样例二〕开题。","〔L:样例一〕正准备新一轮实验。"):
            self.assertTrue(audit([parse(text)],([old],{},[],{}))["conflicts"])

    def test_repeat_export_and_duplicate_keys(self):
        with tempfile.TemporaryDirectory() as tmp:
            file=Path(tmp)/"test.json"
            raw=b'{"a":0,"a":1}'
            immutable(file,raw)
            immutable(file,raw)
            with self.assertRaises(ValueError):
                read(file)
            with self.assertRaises(ValueError):
                immutable(file,b"changed")
