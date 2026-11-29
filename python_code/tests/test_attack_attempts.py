"""V5: attack comparison registration and attempt classification (no YOLO model needed)."""
from contextlib import closing
import sys as _s
from pathlib import Path as _P
_PY = _P(__file__).resolve().parents[1]
_s.path[:0] = [str(_PY), str(_PY / 'attack')]
import argparse
import re
import sys
import sqlite3
import tempfile
import unittest
from pathlib import Path

import compare_attacks
import run_comparison_batch

ROOT = Path(__file__).resolve().parents[2]


def java_ddl():
    src = (ROOT / "java_code/src/MDIPGuidedAttack.java").read_text(encoding="utf-8")
    return re.search(r'ATTEMPT_DDL = """(.*?)""";', src, re.S).group(1)


def columns(ddl):
    with closing(sqlite3.connect(":memory:")) as db, db:
        db.execute("CREATE TABLE images(id INTEGER PRIMARY KEY)")
        db.execute(ddl)
        return [(r[1], r[2], r[3]) for r in db.execute("PRAGMA table_info(attack_attempts)")]


class AttackAttemptTests(unittest.TestCase):
    def test_python_and_java_attempt_schema_are_identical(self):
        self.assertEqual(columns(java_ddl()), columns(compare_attacks.ATTEMPT_DDL))

    def test_status_check_rejects_unknown_outcomes(self):
        with closing(sqlite3.connect(":memory:")) as db, db:
            db.execute("CREATE TABLE images(id INTEGER PRIMARY KEY)")
            db.execute(compare_attacks.ATTEMPT_DDL)
            with self.assertRaises(sqlite3.IntegrityError):
                db.execute("INSERT INTO attack_attempts(created_utc, attack_method, status) VALUES('x','ifgsm','SUCCESS')")

    def _args(self, tmp):
        src, ref, model = (tmp / n for n in ("s.png", "r.png", "m.pt"))
        for p in (src, ref, model):
            p.write_bytes(b"x")
        return argparse.Namespace(source=src, reference=ref, model=model, source_label="dog", target_label="cat",
                                  epsilon=8, steps=10, seed=42, register=True, db=tmp / "mdip.sqlite")

    def test_register_stores_every_attempt_including_failures(self):
        with tempfile.TemporaryDirectory() as td:
            tmp = Path(td)
            a = self._args(tmp)
            with closing(sqlite3.connect(a.db)) as db, db:
                db.execute("CREATE TABLE images(id INTEGER PRIMARY KEY)")
            ok = dict.fromkeys(compare_attacks.FIELDS, "")
            ok.update(comparison_id="cmp1", method="ifgsm", status="TARGETED_SUCCESS", source_label="dog",
                      target_label="cat", actual_label="cat", actual_confidence=0.71, target_confidence_after=0.71,
                      source_confidence_after=0.02, source_confidence_before=0.93, saved_linf_pixels=8,
                      psnr_db=41.2, ssim=0.98, runtime_ms=1234.5, output_dir="x")
            bad = dict.fromkeys(compare_attacks.FIELDS, "")
            bad.update(comparison_id="cmp1", method="targeted-noise", status="PROCESSING_ERROR", source_label="dog",
                       target_label="cat", wall_time_ms=55.0, error="boom", psnr_db="inf")
            compare_attacks.register(a.db, [ok, bad], a, a.source)
            with closing(sqlite3.connect(a.db)) as db, db:
                rows = db.execute("SELECT attack_method, status, actual_label, saved_linf_pixels, psnr_db, runtime_ms, "
                                  "error, origin FROM attack_attempts ORDER BY id").fetchall()
            self.assertEqual(rows[0], ("ifgsm", "TARGETED_SUCCESS", "cat", 8, 41.2, 1234, None, "compare_attacks"))
            self.assertEqual(rows[1][:2], ("targeted-noise", "PROCESSING_ERROR"))
            self.assertIsNone(rows[1][4], "an infinite PSNR is not stored as a number")
            self.assertEqual(rows[1][6], "boom")

    def test_failed_bridge_run_is_classified_not_hidden(self):
        with tempfile.TemporaryDirectory() as td:
            tmp = Path(td)
            a = self._args(tmp)
            for code, expected in ((2, "INVALID_ATTACK"), (1, "PROCESSING_ERROR")):
                fake = tmp / f"fake{code}.py"
                fake.write_text(f"import sys; print('rejected', file=sys.stderr); sys.exit({code})\n")
                row, meta = self._run_with(fake, a, tmp / f"o{code}")
                self.assertIsNone(meta)
                self.assertEqual(row["status"], expected)
                self.assertFalse(row["success"])

    def _run_with(self, fake, a, out):
        out.mkdir()
        original = compare_attacks.ROOT
        try:   # point the bridge path at a fake script with the same layout
            fake_root = out / "repo"
            (fake_root / "python_code/bridge").mkdir(parents=True)
            (fake_root / "python_code/bridge/guided_attack.py").write_text(fake.read_text())
            compare_attacks.ROOT = fake_root
            return compare_attacks.run_method("ifgsm", a.source, a, out, "cmp", sys.executable)
        finally:
            compare_attacks.ROOT = original

    def test_batch_summary_uses_completed_attempts_as_denominator(self):
        rows = [dict(method="ifgsm", status=s, target_confidence_after=t, saved_linf_pixels=8, psnr_db=40, ssim=0.98,
                     runtime_ms=100) for s, t in (("TARGETED_SUCCESS", 0.7), ("UNSUCCESSFUL_PERTURBATION", 0.1),
                                                  ("PROCESSING_ERROR", ""))]
        s = run_comparison_batch.summarise(rows)[0]
        self.assertEqual((s["attempts"], s["completed"], s["targeted_success"], s["processing_error"]), (3, 2, 1, 1))
        self.assertEqual(s["verified_success_rate_completed"], 0.5)

    def test_explanation_never_declares_a_winner_without_success(self):
        rows = [dict(dict.fromkeys(compare_attacks.FIELDS, ""), method=m, status="UNSUCCESSFUL_PERTURBATION")
                for m in compare_attacks.METHODS]
        self.assertIn("Neither method", compare_attacks.explain(rows))


if __name__ == "__main__":
    unittest.main()
