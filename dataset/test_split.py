"""08D 测试只用构造的复核决定，不读取个人记录。"""
import json
import tempfile
import unittest
from dataclasses import replace
from pathlib import Path
from unittest.mock import patch

import build
import review
import split
from generator import generate
from grouping import Sample, audit, components, plan


def item(uid, text, batch="batch-01", project=None, project_id=None, **links):
    entities, projects = [], {}
    if project:
        assert text.startswith(project)
        projects[project] = project_id or uid
        entities.append(dict(type="PROJECT", surface=project, start=0, end=len(project), disclosure="UNKNOWN"))
    meta = dict(id=uid, source_id=uid, family=uid, contrast=uid, rewrite_of=None,
                project_ids=projects, category="single" if project else "negative")
    meta.update(links)
    return Sample(batch, dict(id=uid, group=meta["source_id"], text=text, entities=entities), meta, "pending")


class GroupTest(unittest.TestCase):
    def test_transitive_closure_including_revised_bridge(self):
        rows = [item("x", "甲", family="same"), item("y", "乙", family="same", contrast="pair"),
                item("z", "丙", contrast="pair"), item("w", "丁", rewrite_of="z")]
        rows[1] = replace(rows[1], status="revise")
        groups, why = components(rows)
        self.assertEqual(list(groups.values()), [["w", "x", "y", "z"]])
        self.assertTrue({"family", "contrast", "rewrite"} <= why["w"].keys())

    def test_batch_scoped_identifiers(self):
        keys = dict(family="single-01", source_id="topic-01", contrast="pair", project_id="1")
        rows = [item("one", "月光公示", project="月光", **keys),
                item("two", "岩岭撤回", "batch-02", project="岩岭", **keys)]
        self.assertEqual(len(components(rows)[0]), 2)
        self.assertEqual(len(components([rows[0], replace(rows[1], batch="batch-01")])[0]), 1)

    def test_actual_cross_batch_relations(self):
        cases = [
            (item("a", "Ａ 星已发布", project="Ａ 星"), item("b", "a星待查", project="a星")),
            (item("a", "Ａ B"), item("b", "a b")),
            (item("a", "公开课"), item("b", "公开课")),
            (item("a", "甲方案待查", project="甲方案"), item("b", "乙计划待查", project="乙计划")),
            (item("a", "旧版"), item("b", "新版", rewrite_of="a")),
        ]
        for a, b in cases:
            with self.subTest(text=a.row["text"]):
                self.assertEqual(len(components([a, replace(b, batch="batch-02")])[0]), 1)

    def test_overlarge_component_reports_causes(self):
        samples = [item(str(i), f"样本{i}", family="large") for i in range(19)]
        samples.append(item("separate", "独立"))
        with self.assertRaisesRegex(ValueError, "可达条数.*19.*family"):
            plan(samples, 42)

    def test_audit_rejects_leak(self):
        samples = [item("x", "公开课"), item("y", "公开 课")]
        with self.assertRaisesRegex(ValueError, "normalized_text"):
            audit(samples, {s.uid: dict(batch=s.batch, group=s.uid, split=side)
                            for s, side in zip(samples, ("dev", "train"))})

    def test_unicode_mismatch_or_overlap(self):
        entry = item("u", "📚甲已公开", project="📚甲")
        components([entry])
        entity = entry.row["entities"][0]
        entry.row["entities"].append(entity.copy())
        with self.assertRaises(ValueError):
            components([entry])
        entry.row["entities"].pop()
        entity["end"] = 3
        with self.assertRaises(ValueError):
            components([entry])
        entity["end"] = 50
        with self.assertRaises(ValueError):
            components([entry])


class SplitTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.samples = [Sample(batch, row, m, "pending")
                       for i, batch in enumerate(split.BATCHES, 1)
                       for row, m in zip(*generate(batch=i), strict=True)]

    def test_reproduction_and_seed(self):
        first = split.artifacts(self.samples, {}, 42)
        second = split.artifacts(self.samples[::-1], {}, 42)
        self.assertEqual(first, second)
        manifest = json.loads(first["split-manifest.json"])
        for name, sha in manifest["outputs"].items():
            self.assertEqual(sha, split.digest(first[name]))
        self.assertNotEqual(manifest["assignments"], plan(self.samples, 99)[0])
        self.assertFalse(any(audit(self.samples, manifest["assignments"]).values()))
        self.assertEqual(len(manifest["assignments"]), 480)
        self.assertEqual(len(manifest["shared_keys_by_group"]), 72)
        self.assertTrue(0.15 <= json.loads(first["split-report.json"])["dev"]["ratio"] <= 0.25)

    def test_isolate_and_update_without_moving_rows(self):
        assignments, _ = plan(self.samples, 42)
        dev = [uid for uid, a in assignments.items() if a["split"] == "dev"]
        train = [uid for uid, a in assignments.items() if a["split"] == "train"]
        overrides = {dev[0]: "ok", dev[1]: "revise", train[0]: "revise"}
        samples = [replace(s, status=overrides.get(s.uid, "pending")) for s in self.samples]
        files = split.artifacts(samples, {})
        manifest = json.loads(files["split-manifest.json"])
        self.assertEqual(assignments, manifest["assignments"])
        self.assertEqual(set(manifest["quarantine"]), {dev[1], train[0]})
        report = json.loads(files["split-report.json"])
        self.assertFalse(report["dev_ready"])
        self.assertEqual(report["dev"]["review"]["ok"], 1)
        self.assertEqual(report["review"]["pending"], 477)
        checklist = files["dev-review.md"].decode()
        self.assertNotIn(dev[0], checklist)
        self.assertIn(dev[2], checklist)
        self.assertNotIn(train[0], checklist)
        self.assertEqual(checklist.count("- [ ]"), len(dev) - 2)
        for side in ("train", "dev"):
            for row in map(json.loads, files[side + ".jsonl"].splitlines()):
                uid = row["id"]
                self.assertNotIn(uid, manifest["quarantine"])
                self.assertEqual(row["review_status"], overrides.get(uid, "pending"))
                self.assertEqual(assignments[uid]["split"], side)
                for entity in row["entities"]:
                    if entity["type"] == "PROJECT":
                        self.assertIn("disclosure", entity)

    def test_dev_ready_requires_all_original_members(self):
        assignments, _ = plan(self.samples, 42)
        ready = [replace(s, status="ok") if assignments[s.uid]["split"] == "dev" else s
                 for s in self.samples]
        self.assertTrue(json.loads(split.artifacts(ready, {})["split-report.json"])["dev_ready"])
        index = next(i for i, s in enumerate(ready) if s.status == "ok")
        ready[index] = replace(ready[index], status="revise")
        self.assertFalse(json.loads(split.artifacts(ready, {})["split-report.json"])["dev_ready"])

    def test_inputs_and_outputs_immutable(self):
        with tempfile.TemporaryDirectory() as tmp:
            base = Path(tmp)
            paths, batches = {}, {}
            for name in split.BATCHES:
                members = [s for s in self.samples if s.batch == name]
                raw = b"".join(build.encode(s.row) for s in members)
                batches[name] = {"candidates.jsonl": raw, "review.md": f"## 01 · 测试 · {members[0].uid}\n".encode(),
                                 "metadata.jsonl": b"".join(build.encode(s.meta) for s in members)}
                decisions = {s.uid: dict(status="pending", note="private-fixture") for s in members}
                decisions[members[0].uid]["status"] = "ok"
                paths[name] = base / (name + ".json")
                paths[name].write_bytes(build.encode(dict(schema=review.SCHEMA, candidates_sha256=split.digest(raw),
                                                          sample_ids=[members[0].uid], decisions=decisions)))
            originals = [p.read_bytes() for p in paths.values()]
            with patch.object(build, "verify", side_effect=lambda p: batches[p.name]):
                records, inputs = split.load_inputs(paths)
                with self.assertRaisesRegex(ValueError, "SHA-256"):
                    split.load_inputs(dict(zip(split.BATCHES, reversed(list(paths.values())))))
            files = split.artifacts(records, inputs)
            self.assertEqual(json.loads(files["split-report.json"])["review"]["ok"], 2)
            self.assertNotIn(b"private-fixture", b"".join(files.values()))
            split.save(files, base / "out")
            split.save(files, base / "out", verify=True)
            with self.assertRaises(FileExistsError):
                split.save(files, base / "out")
            self.assertEqual(originals, [p.read_bytes() for p in paths.values()])
            (base / "out" / "dev.jsonl").write_bytes(b"")
            with self.assertRaises(ValueError):
                split.save(files, base / "out", verify=True)
