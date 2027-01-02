"""合成回执与演示控制回归，不启动业务或执行模型。"""
import json
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch
from uuid import uuid4

import stage


class StageTest(unittest.TestCase):
    def test_strict_for_member(self):
        self.check_project("STRICT", True, "STRICT", "HIDE", stage.HIDDEN)

    def test_member_cycle(self):
        for member in (False, True, False):
            self.check_project("ENTITY_ONLY", member, "MEMBER" if member else "NOT_PUBLIC",
                               "KEEP" if member else "REPLACE",
                               "项目云帆工程尚未公开。" if member else "项目[科研项目]尚未公开。")

    def check_project(self, mode, member, basis, action, value):
        entity = dict(type="PROJECT", source="NER", state="UNDISCLOSED", basis=basis)
        trace = dict(details=[dict(path="/data/*/description", allowed=True, member=member,
                                   published=False, action=action, entities=[entity],
                                   cause="STRICT" if mode == "STRICT" else "POLICY")])
        data = [dict(projectId="P002", description=value)]
        self.assertEqual(stage.project(data, trace, mode, member)[1:3], (value, action))
        with self.assertRaises(RuntimeError):
            stage.project(data, trace, mode, not member)
        data[0]["description"] = "未核实"
        with self.assertRaises(RuntimeError):
            stage.project(data, trace, mode, member)

    def test_bad_delivery(self):
        item = dict(id="x", route=stage.ms.PROJECTS, status=200)
        row = dict(**item, site=stage.A, delivered=True, auth="ALLOWED", authMode="REMOTE",
                   upstream=200, scene="VIEW", fallback=False)
        for changes in [dict(fallback=True), dict(id="y"), dict(site="research"), dict(delivered=False),
                        dict(auth="CUSTOMER_DENIED")]:
            with self.assertRaises(RuntimeError):
                stage.validate_trace(item, row | changes)

    def test_refusal_requires_customer_evidence(self):
        item = dict(id="x", route=stage.ms.PROJECTS, status=403)
        with self.assertRaises(RuntimeError):
            stage.validate_trace(item, dict(**item, site=stage.A, delivered=True, fallback=False, auth=None))

    def test_evidence_escapes_fields(self):
        markup = stage.render("STRICT", [("教师", "<b>字段</b>", str(uuid4()), "HIDE")])
        self.assertIn("&lt;b&gt;", markup)
        self.assertNotIn("https://", markup)

    def test_cancel_and_deadline(self):
        with patch.object(stage.msvcrt, "kbhit", return_value=True), patch.object(stage.msvcrt, "getwch", return_value="q"):
            with self.assertRaisesRegex(InterruptedError, "主动"):
                stage.pause("退出", False)
            with self.assertRaisesRegex(InterruptedError, "超时"):
                stage.pause("截止", False, 0)

    def test_missing_or_duplicate_segment(self):
        with tempfile.TemporaryDirectory() as tmp, patch.object(stage.Window, "health", return_value={
                k:0 for k in ("failures","dropped","gaps","invalid","recovered","truncated")
        }), patch.object(stage.admin, "Console"), patch.object(stage.ms, "LOCAL", Path(tmp)):
            window = stage.Window("STRICT", Path(tmp))
            rec = dict(id="example", instance="example", auditMs=200)
            window.records.append(rec)
            audit = Path(tmp)/"status/education/audit"
            audit.mkdir(parents=True)
            for count in (0,2):
                (audit/"sample.jsonl").write_text((json.dumps(rec)+"\n")*count)
                with self.assertRaisesRegex(RuntimeError, "对账未通过"):
                    window.finish()


if __name__ == "__main__":
    unittest.main()
