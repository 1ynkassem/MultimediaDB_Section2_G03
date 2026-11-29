"""Regression tests for evaluate_anomalies.py: empty, invalid and populated datasets."""
import sys as _s
from pathlib import Path as _P
_PY = _P(__file__).resolve().parents[1]
_s.path[:0] = [str(_PY), str(_PY / 'evaluation'), str(_PY / 'tools')]
import csv
import importlib.util
import json
import tempfile
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
spec = importlib.util.spec_from_file_location("evaluate_anomalies", ROOT / "python_code/evaluation/evaluate_anomalies.py")
ev = importlib.util.module_from_spec(spec)
spec.loader.exec_module(ev)


class ComputeMetrics(unittest.TestCase):
    def test_empty_dataset_reports_no_metrics(self):
        result, rows = ev.compute_metrics({}, {})
        self.assertEqual(result["status"], "NO_CASES")
        self.assertEqual(rows, [])
        for metric in ("precision", "recall_all_positives", "f1", "accuracy_all_cases"):
            self.assertNotIn(metric, result, "no artificial metric for an empty dataset")

    def test_incomplete_predictions_are_rejected(self):
        with self.assertRaises(ValueError):
            ev.compute_metrics({"a": {"status": "CLEAN"}, "b": {"status": "POISONED"}},
                               {"a": {"verdict": "NOT_FLAGGED"}})

    def test_invalid_records_are_reported_not_scored(self):
        result, rows = ev.compute_metrics(
            {"a": {"status": "MAYBE"}, "b": {"status": "POISONED"}},
            {"a": {"verdict": "FLAGGED"}, "b": {"verdict": "banana"}})
        self.assertEqual(result["status"], "OK")
        self.assertEqual(result["cases"], 1)
        self.assertEqual(len(result["invalid_records"]), 1)
        self.assertEqual(result["counts"]["ERROR_POSITIVE"], 1, "unknown verdict counts as an error")
        self.assertEqual(result["counts"]["TP"], 0)

    def test_all_invalid_reports_no_metrics(self):
        result, _ = ev.compute_metrics({"a": {"status": "?"}}, {"a": {"verdict": "FLAGGED"}})
        self.assertEqual(result["status"], "NO_VALID_CASES")
        self.assertNotIn("f1", result)

    def test_populated_dataset(self):
        truth = {"p1": {"status": "POISONED"}, "p2": {"status": "POISONED"},
                 "c1": {"status": "CLEAN"}, "c2": {"status": "CLEAN"}, "c3": {"status": "CLEAN"}}
        pred = {"p1": {"verdict": "FLAGGED"}, "p2": {"verdict": "INCONCLUSIVE"},
                "c1": {"verdict": "NOT_FLAGGED"}, "c2": {"verdict": "FLAGGED"}, "c3": {"verdict": "NOT_FLAGGED"}}
        result, rows = ev.compute_metrics(truth, pred)
        self.assertEqual(result["counts"]["TP"], 1)
        self.assertEqual(result["counts"]["FP"], 1)
        self.assertEqual(result["counts"]["TN"], 2)
        self.assertEqual(result["counts"]["ABSTAIN_POSITIVE"], 1)
        self.assertAlmostEqual(result["precision"], 0.5)
        self.assertAlmostEqual(result["recall_all_positives"], 0.5)
        self.assertAlmostEqual(result["f1"], 0.5)
        self.assertAlmostEqual(result["accuracy_all_cases"], 3 / 5)
        self.assertEqual(len(rows), 5)

    def test_no_division_by_zero_without_positives(self):
        result, _ = ev.compute_metrics({"c1": {"status": "CLEAN"}}, {"c1": {"verdict": "NOT_FLAGGED"}})
        self.assertIsNone(result["precision"])
        self.assertIsNone(result["recall_all_positives"])
        self.assertIsNone(result["f1"])
        self.assertEqual(result["specificity_all_negatives"], 1.0)


class ScoreFiles(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.saved_out = ev.OUT
        ev.OUT = Path(self.tmp.name)

    def tearDown(self):
        ev.OUT = self.saved_out
        self.tmp.cleanup()

    def test_empty_ground_truth_file(self):
        with (ev.OUT / "ground_truth.csv").open("w", newline="", encoding="utf-8") as f:
            csv.writer(f).writerow(["case_id", "path", "excluded_source", "status", "source_label"])
        result = ev.score()
        self.assertEqual(result["status"], "NO_CASES")
        saved = json.loads((ev.OUT / "metrics.json").read_text(encoding="utf-8"))
        self.assertEqual(saved["status"], "NO_CASES")

    def test_missing_files_give_clear_exit(self):
        with self.assertRaises(SystemExit):
            ev.score()


if __name__ == "__main__":
    unittest.main()
