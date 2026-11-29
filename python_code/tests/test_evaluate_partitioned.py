"""V5 section 27: scoring rules of the partitioned anomaly evaluation (T39, T40)."""
import sys as _s
from pathlib import Path as _P
_PY = _P(__file__).resolve().parents[1]
_s.path[:0] = [str(_PY), str(_PY / 'evaluation')]
import json
import tempfile
import unittest
from pathlib import Path
from unittest import mock

import evaluate_partitioned as ep


def t(case, category, label="dog", target=""):
    return dict(case_id=case, category=category, source_label=label, intended_target=target)


def p(verdict, yolo="dog"):
    return dict(verdict=verdict, input_label=yolo)


class PartitionedScoringTests(unittest.TestCase):
    def test_empty_dataset_reports_no_metrics(self):
        m, rows, _ = ep.score([], {})
        self.assertEqual(m["status"], "NO_CASES")
        self.assertNotIn("decisive", m)

    def test_counts_abstentions_errors_and_denominators(self):
        truth = [t("a1", "TARGETED_ATTACK", target="cat"), t("a2", "TARGETED_ATTACK"), t("a3", "TARGETED_ATTACK"),
                 t("a4", "TARGETED_ATTACK"), t("c1", "CLEAN"), t("c2", "CLEAN"), t("c3", "CLEAN"), t("c4", "CLEAN")]
        pred = {"a1": p("FLAGGED", "cat"), "a2": p("NOT_FLAGGED", "cat"), "a3": p("INCONCLUSIVE", "cat"),
                "a4": p("ERROR", ""), "c1": p("NOT_FLAGGED"), "c2": p("FLAGGED"), "c3": p("REVIEW"), "c4": p("NOT_FLAGGED")}
        m, rows, confusion = ep.score(truth, pred)
        self.assertEqual(m["counts"], dict(TP=1, TN=2, FP=1, FN=1, positive_abstentions=1, negative_abstentions=1,
                                           processing_errors=1))
        self.assertEqual(m["decisive"]["n"], 5)
        self.assertAlmostEqual(m["decisive"]["precision"], 0.5)
        self.assertAlmostEqual(m["decisive"]["recall"], 0.5)
        self.assertAlmostEqual(m["decisive"]["specificity"], 2 / 3, places=5)
        self.assertAlmostEqual(m["overall"]["recall"], 0.25, msg="abstentions/errors count as not detected")
        self.assertAlmostEqual(m["overall"]["coverage"], 5 / 8)
        self.assertAlmostEqual(m["overall"]["inconclusive_rate"], 2 / 8)
        self.assertEqual(confusion[0], dict(truth="POSITIVE", POSITIVE=1, NEGATIVE=1, ABSTAIN=1, ERROR=1))

    def test_natural_misclassification_and_other_categories(self):
        truth = [t("c1", "CLEAN"), t("u1", "UNSUCCESSFUL_PERTURBATION"), t("m1", "UNINTENDED_MISCLASSIFICATION")]
        pred = {"c1": p("FLAGGED", "cat"), "u1": p("FLAGGED"), "m1": p("NOT_FLAGGED", "bird")}
        m, rows, _ = ep.score(truth, pred)
        cats = {r["case_id"]: (r["category"], r["outcome"]) for r in rows}
        self.assertEqual(cats["c1"], ("NATURAL_MISCLASSIFICATION", "FP"))
        self.assertEqual(cats["u1"][1], "NOT_SCORED", "unsuccessful perturbations are reported separately")
        self.assertEqual(m["positives"], 0)
        self.assertEqual(m["per_category"]["UNINTENDED_MISCLASSIFICATION"], {"NOT_FLAGGED": 1})

    def test_missing_prediction_is_a_processing_error(self):
        m, rows, _ = ep.score([t("a1", "TARGETED_ATTACK")], {})
        self.assertEqual(rows[0]["outcome"], "ERROR")
        self.assertIsNone(m["decisive"]["precision"])

    def test_duplicate_and_invalid_ground_truth_rejected(self):
        with self.assertRaises(ValueError):
            ep.score([t("x", "CLEAN"), t("x", "CLEAN")], {})
        with self.assertRaises(ValueError):
            ep.score([t("x", "POISONED_MAYBE")], {})

    def test_stale_outputs_removed_when_new_evaluation_has_no_cases(self):
        with tempfile.TemporaryDirectory() as td:
            with mock.patch.object(ep, "RESULTS", Path(td)):
                out = Path(td) / "test"
                out.mkdir()
                (out / "metrics.json").write_text('{"status": "OK", "decisive": {"accuracy": 1.0}}')
                (out / "per_case_results.csv").write_text("old")
                m = ep.run_split("test", db_check=False)
                self.assertEqual(m["status"], "NO_CASES")
                self.assertEqual(json.loads((out / "metrics.json").read_text())["status"], "NO_CASES")
                self.assertNotIn("old", (out / "per_case_results.csv").read_text())


    def test_known_scenario_writes_separate_outputs(self):
        with tempfile.TemporaryDirectory() as td:
            with mock.patch.object(ep, "RESULTS", Path(td)):
                m = ep.run_split("test", db_check=False, scenario="known")
                self.assertEqual(m["scenario"], "known")
                self.assertTrue((Path(td) / "test_known/metrics.json").is_file())
                self.assertFalse((Path(td) / "test/metrics.json").exists(), "unseen results are never overwritten")

if __name__ == "__main__":
    unittest.main()
