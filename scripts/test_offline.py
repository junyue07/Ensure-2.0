"""独立脚本回归。只用临时文件，不需要启动 JVM 或加载模型。"""
import json
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

import offline
import offline_pack as pack
import offline_probe as probe
from offline import base, ms


class DeliveryTest(unittest.TestCase):
    def test_console_probe_without_static_page(self):
        with patch.object(probe.admin, "Console"), patch("http.client.HTTPConnection") as client:
            client.return_value.getresponse.return_value.status = 404
            with self.assertRaisesRegex(RuntimeError, "静态页"):
                probe.exercise()

    def setUp(self):
        self.obs = dict(ok=True, kind=probe.PROJECT)
        self.trace = dict(status=200, delivered=True, fallback=False, causes=["STRICT"],
                          route=ms.PROJECTS, auth="ALLOWED",
                          details=[dict(action="HIDE", cause="STRICT") for _ in range(4)])

    def test_delivery_needs_protection_and_evidence(self):
        self.assertEqual(probe.classify(self.obs, self.trace), "success")
        for bad in (None, self.trace | {"details":[]}, self.trace | {"auth":"CUSTOMER_DENIED"},
                    self.trace | {"delivered":False}):
            self.assertEqual(probe.classify(self.obs, bad), "error")
        self.assertEqual(probe.classify(dict(self.obs, ok=False), self.trace), "error")

    def test_http_200_fallback_is_not_success(self):
        self.trace.update(fallback=True)
        self.assertEqual(probe.classify(self.obs, self.trace), "fallback")
        self.trace.update(causes=["MODEL_TIMEOUT"])
        self.assertEqual(probe.classify(self.obs, self.trace), "timeout")

    def test_cannot_skip_a_row(self):
        rows = [dict(projectId=f"P00{i}", description=base.HIDDEN) for i in range(1,5)]
        self.assertTrue(probe.protected(rows, probe.PROJECT))
        self.assertFalse(probe.protected(rows[:-1], probe.PROJECT))
        rows[1]["description"] = "会议"
        self.assertFalse(probe.protected(rows, probe.PROJECT))

    def test_student_partial_and_hidden(self):
        row = dict(id=1, studentId="00******01", phone=base.HIDDEN, remark=base.HIDDEN)
        self.assertTrue(probe.protected([row], probe.STUDENT))
        self.assertFalse(probe.protected([row | {"phone":"123"}], probe.STUDENT))

    def test_nearest_rank(self):
        self.assertEqual(probe.percentiles(range(20,0,-1)), [10,19])


class StationTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name).resolve()
        for module in (ms, base):
            change = patch.object(module, "LOCAL", self.root)
            change.start()
            self.addCleanup(change.stop)

    def test_missing_and_modified_model(self):
        name = "model.onnx"
        (self.root / "package.json").write_text(json.dumps({"files":{name:dict(bytes=3,sha256="wrong")}}))
        with self.assertRaisesRegex(RuntimeError, "缺少.*onnx"):
            pack.verify(self.root)
        (self.root / name).write_bytes(b"abc")
        with self.assertRaisesRegex(RuntimeError, "摘要不符"):
            pack.verify(self.root)

    def test_conflict_prevents_start(self):
        with patch.object(base, "busy", return_value=True), patch.object(ms, "launch") as launch:
            with self.assertRaisesRegex(RuntimeError, "已占用"):
                offline.start("STRICT")
            launch.assert_not_called()

    def test_wrong_directory_never_stopped(self):
        with patch.object(base, "state", return_value={"directory":"other"}), patch.object(base, "stop") as stop:
            with self.assertRaisesRegex(RuntimeError, "身份不符"):
                offline.stop()
            stop.assert_not_called()

    def test_failed_start_requests_cleanup(self):
        with patch.object(offline,"ports"), patch.object(offline,"initialize"), patch.object(offline,"stop") as stop, \
             patch.object(ms,"launch",side_effect=[None,RuntimeError("second")]):
            with self.assertRaisesRegex(RuntimeError,"second"):
                offline.start("STRICT")
            stop.assert_called_once()
            self.assertIsNone(base.START_DEADLINE)

    def test_experiment_cannot_be_default(self):
        for site in ms.DOMAINS:
            (self.root / site).mkdir()
            base.write(site + "/mask.json", {"freeTextMode":"ENTITY_ONLY"})
        base.write("sites.json", {})
        base.write("initialized.json", offline.static_files())
        with self.assertRaisesRegex(RuntimeError, "策略不符"):
            offline.validate("STRICT")


if __name__ == "__main__":
    unittest.main()
