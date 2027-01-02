import tempfile
import unittest
from pathlib import Path

import holdout
import seal14


class SealTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.folder = Path(temp.name) / "snapshot"
        self.rows = [holdout.parse("😀〔D:甲〕与〔Q:甲〕"), holdout.parse("休课。")]
        self.files = seal14.payload(self.rows)
        self.meta = dict(schema="fixture", sources={"plan": "abc"})

    def test_missing(self):
        with self.assertRaises(ValueError):
            seal14.inspect(self.folder, self.meta, self.files)
        self.assertFalse(self.folder.exists())

    def test_identity_and_no_labels(self):
        with self.assertRaises(ValueError):
            seal14.payload(self.rows * 2)
        self.assertNotIn(b"entities", self.files["inputs.jsonl"])
        self.assertNotIn(b"disclosure", self.files["targets.jsonl"])
        self.assertIn(b"[[1,2],[3,4]]", self.files["targets.jsonl"])

    def test_repeat_and_version(self):
        first = seal14.publish(self.folder, self.meta, self.files)
        self.assertEqual(first, seal14.publish(self.folder, self.meta, self.files))
        for change in [dict(schema="stale"), dict(sources={"plan": "old"})]:
            with self.assertRaises(ValueError):
                seal14.publish(self.folder, self.meta | change, self.files)
        with self.assertRaises(ValueError):
            seal14.inspect(self.folder, self.meta, self.files, "bad")

    def test_corrupt_or_missing_record(self):
        seal14.publish(self.folder, self.meta, self.files)
        for name, blob in self.files.items():
            path = self.folder / name
            path.write_bytes(blob.splitlines(keepends=True)[0])
            with self.assertRaises(ValueError):
                seal14.publish(self.folder, self.meta, self.files)
            path.write_bytes(blob)
        (self.folder / "manifest.sha256").write_bytes(b"0")
        with self.assertRaises(ValueError):
            seal14.inspect(self.folder, self.meta, self.files)

    def test_pending_and_conflict(self):
        for key in ("pending", "conflict"):
            stats = dict(confirmed=1, pending=0, conflict=0)
            stats[key] = 1
            self.assertFalse(holdout.ready(stats, 2, True, dict(missing=[], conflicts=[]), []))
