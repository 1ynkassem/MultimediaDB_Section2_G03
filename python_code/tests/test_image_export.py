"""V5 sections 33-40: MDIPImageExporter against the REAL Java classes and a temporary repository.

No YOLO model is needed: detections are inserted the way MDIPAutoIngest stores them.
Skipped (never passed) without a JDK or the SQLite JDBC driver (MDIP_SQLITE_JAR).
"""
from contextlib import closing
import sys as _s
from pathlib import Path as _P
_PY = _P(__file__).resolve().parents[1]
_s.path[:0] = [str(_PY), str(_PY / 'tests')]
import os
import shutil
import sqlite3
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

import numpy as np
from PIL import Image

from test_v4_integration import JAVAC, JAVA, DRIVER, ROOT
from java_runner import direct_command


@unittest.skipUnless(JAVAC and JAVA and DRIVER, "JDK or SQLite JDBC driver unavailable (set MDIP_SQLITE_JAR)")
class ImageExportTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.tmp = tempfile.TemporaryDirectory()
        cls.classes = Path(cls.tmp.name) / "classes"
        subprocess.run([JAVAC, "-encoding", "UTF-8", "--release", "17", "-nowarn", "-d", str(cls.classes),
                        *map(str, sorted((ROOT / "java_code/src").glob("*.java")))], check=True, capture_output=True)
        cls.cp = os.pathsep.join([str(cls.classes), DRIVER])

    @classmethod
    def tearDownClass(cls):
        cls.tmp.cleanup()

    def setUp(self):
        self.work = tempfile.TemporaryDirectory()
        self.root = Path(self.work.name) / "MDIP repo é"
        (self.root / "java_code/database").mkdir(parents=True)
        (self.root / "java_code/pom.xml").write_text("<project/>")
        self.java("MDIPDatabase", "init")
        rng = np.random.default_rng(7)
        self.clean_px = rng.integers(20, 235, (64, 64, 3), dtype=np.uint8)
        self.clean = self.ingest(self.save("clean.png", self.clean_px), "clean", "dog")
        self.det(self.clean, "dog", 0.9512)

    def tearDown(self):
        self.work.cleanup()

    # ------------------------------------------------------------ helpers
    def java(self, *args, check=True):
        r = subprocess.run(direct_command(JAVA, self.cp, *args), cwd=self.root,
                           capture_output=True, text=True, encoding="utf-8")
        if check and r.returncode != 0:
            self.fail(f"{args} failed ({r.returncode}):\n{r.stdout}\n{r.stderr}")
        return r

    def save(self, name, px, fmt=None):
        p = Path(self.work.name) / name
        Image.fromarray(px).save(p, fmt) if fmt else Image.fromarray(px).save(p)
        return p

    def ingest(self, path, status, label, parent=None):
        args = ["MDIPDatabase", "ingest", path, status, label] + ([parent] if parent else [])
        return int(self.java(*args).stdout.strip().splitlines()[-1].split(":")[-1])

    def sql(self, q, *p):
        with closing(sqlite3.connect(self.root / "java_code/database/mdip.sqlite")) as db, db:
            return db.execute(q, p).fetchall()

    def det(self, image_id, label, conf, box=(2, 2, 60, 60)):
        self.sql("INSERT INTO detections(image_id,label,confidence,x1,y1,x2,y2) VALUES(?,?,?,?,?,?,?)",
                 image_id, label, conf, *box)

    def images(self):
        d = self.root / "images"
        return sorted(p.name for p in d.iterdir()) if d.is_dir() else []

    def attack(self, outcome="TARGETED_SUCCESS", delta=8, cat=0.8712, dog=0.05):
        px = np.clip(self.clean_px.astype(int) + np.where(self.clean_px % 2 == 0, delta, -delta), 0, 255).astype(np.uint8)
        px[1, 1] = np.clip(self.clean_px[1, 1].astype(int) + (len(outcome) % 5) - 2, 0, 255)   # distinct bytes per case
        pid = self.ingest(self.save(f"poisoned{delta}{outcome}.png", px), "poisoned", "dog", self.clean)
        self.det(pid, "cat", cat)
        self.det(pid, "dog", dog)
        # the real V5 schema (created by MDIPDatabase init); values as MDIPGuidedAttack records them
        self.sql("INSERT INTO guided_attack_runs(poisoned_image_id,source_image_id,target_reference_id,target_label,"
                 "epsilon_pixels,steps,seed,alpha,model_path,report_path,verified_target_flip,target_confidence,"
                 "source_confidence,created_utc,attack_outcome,attack_method,source_label) "
                 "VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                 pid, self.clean, self.clean, "cat", 8, 10, 42, 8 / 255 / 10, "python_code/models/yolov8n.pt",
                 "java_code/results/guided_attack/x/attack_metadata.json", int(outcome == "TARGETED_SUCCESS"), cat, dog,
                 "2026-11-28T00:00:00Z", outcome, "ifgsm", "dog")
        return pid, px

    def restore(self, pid, dog=0.9301, provenance=None):
        px = self.clean_px.copy()
        px[0, 0] = (int(dog * 100) % 256, 0, 0)       # distinct bytes per candidate (identical files are one record)
        rid = self.ingest(self.save(f"restored{pid}{dog}.png", px), "restored", "dog", pid)
        self.det(rid, "dog", dog)
        self.java("MDIPDatabase", "record-filter", rid, "1", "median", "kernel=5")
        if provenance:
            self.sql("INSERT INTO restoration_provenance(result_image_id,source_image_id,filter_name,kind,created_at) "
                     "VALUES(?,?,?,?,datetime('now'))", rid, pid, "median_k5.png", provenance)
        return rid

    # ------------------------------------------------------------ tests
    def test_original_export_name_pixels_and_provenance(self):
        self.java("MDIPImageExporter", "original", self.clean)
        self.assertEqual(self.images(), ["dog_0.95.png"])
        out = self.root / "images/dog_0.95.png"
        self.assertEqual(out.read_bytes()[:8], b"\x89PNG\r\n\x1a\n")
        self.assertTrue(np.array_equal(np.asarray(Image.open(out).convert("RGB")), self.clean_px), "unannotated stored pixels")
        rows = self.sql("SELECT kind,status,selected,confidence,result_label FROM export_records")
        self.assertEqual(rows, [("ORIGINAL", "EXPORTED", 1, 0.9512, "dog")])
        manifest = (self.root / "java_code/results/export/submission_manifest.csv").read_text(encoding="utf-8")
        self.assertIn("dog_0.95.png,ORIGINAL", manifest)
        self.assertEqual(self.images(), ["dog_0.95.png"], "the manifest is internal, never inside images/")

    def test_unconfirmed_label_and_missing_detection_are_refused(self):
        unknown = self.ingest(self.save("u.png", self.clean_px[::-1].copy()), "clean", "unknown")
        r = self.java("MDIPImageExporter", "original", unknown, check=False)
        self.assertEqual(r.returncode, 2)
        self.assertIn("not confirmed", r.stdout)
        nodet = self.ingest(self.save("n.png", self.clean_px[:, ::-1].copy()), "clean", "cat")
        r = self.java("MDIPImageExporter", "original", nodet, check=False)
        self.assertIn("no stored 'cat' detection", r.stdout)
        self.assertEqual(self.images(), [])

    def test_duplicate_skipped_and_collision_never_overwrites(self):
        self.java("MDIPImageExporter", "original", self.clean)
        self.assertIn("DUPLICATE_SKIPPED", self.java("MDIPImageExporter", "original", self.clean).stdout)
        other_px = self.clean_px[::-1].copy()
        other = self.ingest(self.save("other.png", other_px), "clean", "dog")
        self.det(other, "dog", 0.948)                                        # also rounds to 0.95
        r = self.java("MDIPImageExporter", "original", other, check=False)
        self.assertEqual(r.returncode, 3)
        self.assertIn("COLLISION", r.stdout)
        out = self.root / "images/dog_0.95.png"
        self.assertTrue(np.array_equal(np.asarray(Image.open(out).convert("RGB")), self.clean_px), "existing file kept")
        self.assertIn("REPLACED", self.java("MDIPImageExporter", "original", other, "--replace").stdout)
        self.assertTrue(np.array_equal(np.asarray(Image.open(out).convert("RGB")), other_px), "the user's selection is exported")
        selected = self.sql("SELECT image_id FROM export_records WHERE filename='dog_0.95.png' AND selected=1")
        self.assertEqual(selected, [(other,)], "exactly one selected image per file name")

    def test_jpeg_original_becomes_lossless_png_of_the_decoded_pixels(self):
        jpg = self.ingest(self.save("photo.jpg", self.clean_px, "JPEG"), "clean", "car")
        self.det(jpg, "car", 0.9249)
        self.java("MDIPImageExporter", "original", jpg)
        decoded = np.asarray(Image.open(self.root / self.sql("SELECT file_path FROM images WHERE id=?", jpg)[0][0]).convert("RGB"))
        out = self.root / "images/car_0.92.png"
        self.assertEqual(out.read_bytes()[:4], b"\x89PNG")
        self.assertTrue(np.array_equal(np.asarray(Image.open(out).convert("RGB")), decoded))

    def test_attacked_and_repaired_names_use_actual_results(self):
        pid, px = self.attack()
        self.java("MDIPImageExporter", "attacked", pid)
        self.assertIn("dog_0.95_to_cat_0.87_yolov8n_ifgsm.png", self.images())
        rid = self.restore(pid)
        self.java("MDIPImageExporter", "repaired", rid)
        self.assertIn("dog_cat_dog_0.93_median5x5.png", self.images())
        out = np.asarray(Image.open(self.root / "images/dog_0.95_to_cat_0.87_yolov8n_ifgsm.png").convert("RGB"))
        self.assertTrue(np.array_equal(out, px), "the evaluated poisoned pixels, not a preview")

    def test_unsuccessful_or_over_budget_attacks_stay_internal(self):
        pid, _ = self.attack(outcome="UNSUCCESSFUL_PERTURBATION", cat=0.10, dog=0.90)
        r = self.java("MDIPImageExporter", "attacked", pid, check=False)
        self.assertIn("unsuccessful experiments stay in internal storage", r.stdout)
        pid2, _ = self.attack(delta=12)
        r = self.java("MDIPImageExporter", "attacked", pid2, check=False)
        self.assertIn("exceeds the recorded budget", r.stdout)
        self.assertEqual(self.images(), [])
        self.assertEqual(self.sql("SELECT COUNT(*) FROM export_records WHERE status='REFUSED'")[0][0], 2)

    def test_suspected_or_unrecovered_restoration_is_not_exported(self):
        pid, _ = self.attack()
        rid = self.restore(pid, provenance="SUSPECTED_RESTORATION")
        self.assertIn("suspected restoration", self.java("MDIPImageExporter", "repaired", rid, check=False).stdout)
        rid2 = self.restore(pid, dog=0.10)
        self.assertIn("recovery is", self.java("MDIPImageExporter", "repaired", rid2, check=False).stdout)
        self.assertEqual(self.images(), [])

    def test_experiment_and_all_export_the_three_kinds(self):
        pid, _ = self.attack()
        self.restore(pid)
        bad, _ = self.attack(outcome="UNSUCCESSFUL_PERTURBATION", cat=0.1, dog=0.9)
        self.java("MDIPImageExporter", "all")
        self.assertEqual(self.images(), ["dog_0.95.png", "dog_0.95_to_cat_0.87_yolov8n_ifgsm.png",
                                         "dog_cat_dog_0.93_median5x5.png"])
        self.assertEqual(self.sql("SELECT status FROM export_records WHERE image_id=?", bad), [("REFUSED",)])


if __name__ == "__main__":
    unittest.main()
