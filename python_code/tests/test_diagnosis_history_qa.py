"""Tests that the audit preserves history while inspecting latest diagnoses."""
import sys as _s
from pathlib import Path as _P
_PY = _P(__file__).resolve().parents[1]
_s.path[:0] = [str(_PY), str(_PY / 'evaluation'), str(_PY / 'tools')]
import contextlib, sqlite3, unittest
from test_mdip_qa import QATest

class DiagnosisHistoryTests(unittest.TestCase):
    tearDown=QATest.tearDown
    audit=QATest.audit
    def setUp(self):
        QATest.setUp(self)
        with contextlib.closing(sqlite3.connect(self.db)) as conn:
            conn.executescript("""
                ALTER TABLE diagnoses RENAME TO diagnoses_old;
                CREATE TABLE diagnoses(id INTEGER PRIMARY KEY AUTOINCREMENT,
                    image_id INTEGER, reference_image_id INTEGER, verdict TEXT);
                INSERT INTO diagnoses(image_id, reference_image_id, verdict)
                    SELECT image_id, reference_image_id, verdict FROM diagnoses_old;
                DROP TABLE diagnoses_old;
            """)
            conn.commit()
    def test_latest_reference_mismatch_warns(self):
        with contextlib.closing(sqlite3.connect(self.db)) as conn:
            # Current synthetic 'poisoned' image 2 is directly descended from clean 1.
            conn.execute("INSERT INTO diagnoses(image_id,reference_image_id,verdict) VALUES(2,3,'INCONCLUSIVE')")
            conn.commit()
        report=self.audit()
        self.assertTrue(any(r['status']=='WARN' and r['test'].startswith('Latest diagnoses')
                            for r in report.results))

    def test_historical_bad_reference_no_longer_warns_after_new_diagnosis(self):
        with contextlib.closing(sqlite3.connect(self.db)) as conn:
            conn.execute("INSERT INTO diagnoses(image_id,reference_image_id,verdict) VALUES(2,3,'INCONCLUSIVE')")
            conn.execute("INSERT INTO diagnoses(image_id,reference_image_id,verdict) VALUES(2,1,'FLAGGED')")
            conn.commit()
        report=self.audit()
        self.assertFalse(any(r['status']=='WARN' and r['test'].startswith('Latest diagnoses')
                             for r in report.results))
        self.assertTrue(any(r['status']=='INFO' and r['test'].startswith('Historical diagnosis')
                            for r in report.results))
