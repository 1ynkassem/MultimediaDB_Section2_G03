"""V5 T41/T52: a v4 project (data/, results/) is migrated into the java_code/ layout without data loss."""
from contextlib import closing
import sys as _s
from pathlib import Path as _P
_PY = _P(__file__).resolve().parents[1]
_s.path[:0] = [str(_PY), str(_PY / 'tools')]
import sqlite3
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

import migrate_v4_layout as mig


class MigrateLayoutTests(unittest.TestCase):
    def test_rewrite_rules(self):
        self.assertEqual(mig.rewrite("data/image_store/a.png"), "java_code/database/image_store/a.png")
        self.assertEqual(mig.rewrite("results/java/defense/x/filter_log.csv"), "java_code/results/defense/x/filter_log.csv")
        self.assertEqual(mig.rewrite("results/qa/report.md"), "python_code/results/qa/report.md")
        self.assertEqual(mig.rewrite("attack\\attack\\yolov8n.pt"), "python_code/models/yolov8n.pt")
        self.assertEqual(mig.rewrite("java_code/database/a.png"), "java_code/database/a.png", "idempotent")
        self.assertEqual(mig.rewrite("dog"), "dog")
        self.assertEqual(mig.rewrite(3), 3)

    def test_full_migration_preserves_records_and_files(self):
        with tempfile.TemporaryDirectory() as td:
            old, repo = Path(td) / "v4", Path(td) / "MDIP"
            (old / "data/image_store").mkdir(parents=True)
            (old / "java").mkdir()
            (old / "data/image_store/1.png").write_bytes(b"png")
            with closing(sqlite3.connect(old / "data/mdip.sqlite")) as db, db:
                db.execute("CREATE TABLE images(id INTEGER PRIMARY KEY, file_path TEXT, known_label TEXT)")
                db.execute("CREATE TABLE guided_attack_runs(id INTEGER PRIMARY KEY, model_path TEXT, report_path TEXT)")
                db.execute("INSERT INTO images VALUES(1,'data/image_store/1.png','dog')")
                db.execute("INSERT INTO guided_attack_runs VALUES(1,'yolov8n.pt','results/java/guided_attack/a/attack_metadata.json')")
            (repo / "java_code/database").mkdir(parents=True)
            (repo / "java_code/pom.xml").write_text("<project/>")
            r = subprocess.run([sys.executable, "-X", "utf8", str(_PY / "tools/migrate_v4_layout.py"), "--old", str(old), "--repo", str(repo)],
                               capture_output=True, text=True, encoding="utf-8")
            self.assertEqual(r.returncode, 0, r.stdout + r.stderr)
            with closing(sqlite3.connect(repo / "java_code/database/mdip.sqlite")) as db, db:
                self.assertEqual(db.execute("SELECT file_path, known_label FROM images").fetchone(),
                                 ("java_code/database/image_store/1.png", "dog"))
                self.assertEqual(db.execute("SELECT model_path, report_path FROM guided_attack_runs").fetchone(),
                                 ("python_code/models/yolov8n.pt", "java_code/results/guided_attack/a/attack_metadata.json"))
            self.assertTrue((repo / "java_code/database/image_store/1.png").is_file())
            self.assertTrue((old / "data/mdip.sqlite").is_file(), "the v4 original is untouched")
            r2 = subprocess.run([sys.executable, "-X", "utf8", str(_PY / "tools/migrate_v4_layout.py"), "--repo", str(repo)],
                                capture_output=True, text=True, encoding="utf-8")
            self.assertIn("Rewrote 0", r2.stdout, "second run is idempotent")
            self.assertTrue(list((repo / "java_code/database").glob("mdip.before_v5_layout_*.sqlite")), "backup made")


if __name__ == "__main__":
    unittest.main()
