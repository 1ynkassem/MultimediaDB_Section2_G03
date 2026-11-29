"""Runs the model-free Java regression suites and checks database schema and integrity (emptiness only for packaging).
Java suites are SKIPPED (not passed) when no JDK is installed."""
from contextlib import closing
import sys as _s
from pathlib import Path as _P
_PY = _P(__file__).resolve().parents[1]
_s.path[:0] = [str(_PY), str(_PY / 'evaluation'), str(_PY / 'tools')]
import shutil
import sqlite3
import subprocess
import tempfile
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
JAVAC, JAVA = shutil.which("javac"), shutil.which("java")
SUITES = ("MDIPClassCBIRTest", "MDIPRegionEvidenceTest", "MDIPMultiObjectDiagnosisTest")


@unittest.skipUnless(JAVAC and JAVA, "JDK not installed")
class JavaRegressionSuites(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.tmp = tempfile.TemporaryDirectory()
        main, test = Path(cls.tmp.name) / "main", Path(cls.tmp.name) / "test"
        subprocess.run([JAVAC, "-encoding", "UTF-8", "--release", "17", "-nowarn", "-d", str(main),
                        *map(str, sorted((ROOT / "java_code/src").glob("*.java")))], check=True, capture_output=True)
        subprocess.run([JAVAC, "-encoding", "UTF-8", "--release", "17", "-nowarn", "-cp", str(main), "-d", str(test),
                        *map(str, sorted((ROOT / "java_code/tests").glob("*.java")))], check=True, capture_output=True)
        cls.cp = f"{test}{__import__('os').pathsep}{main}"

    @classmethod
    def tearDownClass(cls):
        cls.tmp.cleanup()

    def run_suite(self, name):
        r = subprocess.run([JAVA, "-Djava.awt.headless=true", "-cp", self.cp, name],
                           cwd=ROOT, capture_output=True, text=True, encoding="utf-8")
        self.assertEqual(r.returncode, 0, r.stdout + r.stderr)
        self.assertNotIn("FAIL", r.stdout)
        self.assertIn("PASS", r.stdout)

    def test_class_cbir(self):
        self.run_suite("MDIPClassCBIRTest")

    def test_region_evidence_multi_object(self):
        self.run_suite("MDIPRegionEvidenceTest")

    def test_multi_object_diagnosis(self):
        self.run_suite("MDIPMultiObjectDiagnosisTest")


class ShippedDatabase(unittest.TestCase):
    def test_empty_initialized_v4_schema(self):
        with closing(sqlite3.connect((ROOT / "java_code/database/mdip.sqlite").resolve().as_uri() + "?mode=ro", uri=True)) as db, db:
            self.assertEqual(db.execute("PRAGMA integrity_check").fetchone()[0], "ok")
            self.assertEqual(db.execute("PRAGMA foreign_key_check").fetchall(), [])
            cols = lambda t: {r[1] for r in db.execute(f"PRAGMA table_info({t})")}
            self.assertTrue({"attack_outcome", "actual_label", "actual_confidence", "psnr_db", "ssim"}
                            <= cols("guided_attack_runs"))
            self.assertTrue({"input_x1", "input_y1", "input_x2", "input_y2", "high_frequency_energy"}
                            <= cols("diagnoses"))
            self.assertIn("source_status", cols("processing_events"))
            self.assertTrue({"attack_outcome", "dominant_label"} <= cols("adaptive_restoration_runs"))
            # Only pristine-distribution validation requires an empty database.
            # The schema and integrity assertions above always run, including
            # against populated experimental and submission databases.
            if __import__("os").environ.get("MDIP_VALIDATION_MODE", "software") in ("clean-release", "package"):
                for table in ("images", "detections", "attacks", "guided_attack_runs", "diagnoses",
                              "descriptors", "filter_log", "processing_events"):
                    self.assertEqual(db.execute(f"SELECT COUNT(*) FROM {table}").fetchone()[0], 0,
                                     f"{table} must ship empty (no historical records)")


if __name__ == "__main__":
    unittest.main()
