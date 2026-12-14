"""Offline checks for the report boundary and the checked-in snapshot."""
import json
import re
import unittest
from collections import Counter
from datetime import datetime
from unittest.mock import patch

import run_sites as suite


class ReportTests(unittest.TestCase):
    def test_rejects_untyped_values(self):
        for field, value in [
            ("title", "demo"), ("url", "https://example.invalid"), ("feed", "OK/demo"),
            ("search", "OK\nextra"), ("detail", "OK/WEBVIEW+WEBVIEW"),
            ("media", "OK/WEBVIEW+demo"), ("runner", "ERROR | extra"),
            ("elapsed", "5s"), ("elapsed", -1), ("elapsed", True),
        ]:
            with self.subTest(field=field, value=value), self.assertRaises(RuntimeError):
                suite.validate({"manifest": "OK", field: value})

    def test_accepts_typed_extensions(self):
        row = suite.validate({
            "manifest": "OK",
            "feed": "OK/WEBVIEW+CONFIRM+READY+RETRY+NET_RETRY",
            "ranking": "OK",
            "filters": "OK",
            "comments": "OK",
            "media": "DENIED/WEBVIEW",
            "elapsed": 12,
        })
        self.assertEqual(row["elapsed"], 12)

    def test_partial_run_cannot_replace_report(self):
        with patch.object(suite.os, "replace") as replace:
            with self.assertRaises(RuntimeError):
                suite.publish([{"key": "demo", "version": "0.0.1"}], {}, "unused")
            replace.assert_not_called()

    def test_classification_rules(self):
        self.assertEqual(suite.classification({"manifest": "OK", "feed": "MANUAL/WEBVIEW+CHALLENGE"}), "受限")
        # Declarative auto-confirmation failing to reach READY must alert as 待复查.
        self.assertEqual(suite.classification({"manifest": "OK", "feed": "MANUAL/WEBVIEW+CONFIRM"}), "待复查")
        self.assertEqual(suite.classification({"manifest": "OK", "feed": "EMPTY/WEBVIEW+CONFIRM+READY+RETRY"}), "待复查")
        self.assertEqual(suite.classification({"manifest": "OK", "feed": "FIREWALL/WEBVIEW"}), "受限")
        self.assertEqual(suite.classification({"manifest": "OK", "feed": "DENIED/WEBVIEW+RETRY"}), "受限")
        # AccessDenied after feed succeeded (e.g. HLS 403) must alert as 待复查.
        self.assertEqual(suite.classification({"manifest": "OK", "feed": "OK", "media": "DENIED"}), "待复查")
        self.assertEqual(suite.classification({"manifest": "OK", "feed": "CANCELLED"}), "待复查")
        self.assertEqual(suite.classification({"manifest": "OK", "media": "WEB_ONLY/WEBVIEW"}), "部分验证")
        self.assertEqual(suite.classification({"manifest": "OK", "feed": "OK/NET_RETRY", "elapsed": 4}), "通过")

    def test_snapshot(self):
        index = json.loads((suite.ROOT / "assets/sources/index.json").read_bytes())["sources"]
        lines = suite.REPORT.read_text(encoding="utf-8").splitlines()
        self.assertEqual(len(lines), len(index) + 10)
        times = re.fullmatch(r"测试时间为 (\S+) 至 (\S+)（UTC）。", lines[2])
        self.assertIsNotNone(times)
        start, end = map(datetime.fromisoformat, times.groups())
        self.assertLessEqual(start, end)
        self.assertRegex(lines[3], rf"^Android 15 · x86_64 · 全新模拟器 · 共 {len(index)} 个插件 · 提交 \S+ · APK [0-9a-f]{{8,64}}。$")
        counts = Counter()
        for source, line in zip(index, lines[10:], strict=True):
            key, version, verdict, elapsed, steps = line.removeprefix("| ").removesuffix(" |").split(" | ")
            self.assertEqual((key, version), (source["key"], source["version"]))
            self.assertRegex(elapsed, r"^\d+s$")
            pairs = [item.split(" ", 1) for item in steps.split(" · ")]
            row = dict(pairs)
            row["elapsed"] = int(elapsed[:-1])
            suite.validate(row)
            self.assertEqual(len(pairs) + 1, len(row))
            self.assertEqual(verdict, suite.classification(row))
            counts[verdict] += 1
        expected = "，".join(f"{k} {counts[k]}" for k in ("通过", "部分验证", "受限", "待复查")) + "。"
        self.assertEqual(lines[4], expected)


if __name__ == "__main__":
    unittest.main()
