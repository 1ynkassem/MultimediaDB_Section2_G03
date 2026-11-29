"""V5 T05-T08 and section 7: ingestion edge cases with the REAL Java ingestion and the local YOLO model.

Corrupted and truncated files, duplicates, an image without detectable objects, grayscale, portrait and
landscape photos. Skipped (never passed) without JDK, SQLite JDBC driver, torch/ultralytics or the model.
"""
from contextlib import closing
import sys as _s
from pathlib import Path as _P
_PY = _P(__file__).resolve().parents[1]
_s.path[:0] = [str(_PY), str(_PY / 'tests')]
import importlib.util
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

MODEL = ROOT / "python_code/models/yolov8n.pt"
YOLO_OK = all(importlib.util.find_spec(m) for m in ("torch", "ultralytics")) and MODEL.is_file()


@unittest.skipUnless(JAVAC and JAVA and DRIVER and YOLO_OK, "needs JDK, SQLite JDBC driver, torch/ultralytics and the model")
class IngestionEdgeCases(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.tmp = tempfile.TemporaryDirectory()
        cls.classes = Path(cls.tmp.name) / "classes"
        subprocess.run([JAVAC, "-encoding", "UTF-8", "--release", "17", "-nowarn", "-d", str(cls.classes),
                        *map(str, sorted((ROOT / "java_code/src").glob("*.java")))], check=True, capture_output=True)
        cls.root = Path(cls.tmp.name) / "repo"
        (cls.root / "java_code/database").mkdir(parents=True)
        (cls.root / "java_code/pom.xml").write_text("<project/>")
        (cls.root / "python_code/models").mkdir(parents=True)
        shutil.copy2(MODEL, cls.root / "python_code/models/yolov8n.pt")
        shutil.copytree(ROOT / "python_code/bridge", cls.root / "python_code/bridge")
        cls.cp = os.pathsep.join([str(cls.classes), DRIVER])
        cls.java(cls, "MDIPDatabase", "init")
        cls.photos = Path(cls.tmp.name) / "photos"
        cls.photos.mkdir()

    @classmethod
    def tearDownClass(cls):
        cls.tmp.cleanup()

    def java(self, *args, check=True):
        r = subprocess.run(direct_command(JAVA, self.cp, *args), cwd=self.root,
                           capture_output=True, text=True, encoding="utf-8", env={**os.environ, "MDIP_PYTHON": sys.executable})
        if check and r.returncode != 0:
            raise AssertionError(f"{args} failed ({r.returncode}):\n{r.stdout}\n{r.stderr}")
        return r

    def count(self):
        with closing(sqlite3.connect(self.root / "java_code/database/mdip.sqlite")) as db, db:
            return db.execute("SELECT COUNT(*) FROM images").fetchone()[0]

    def test_corrupted_and_truncated_files_are_rejected_without_records(self):
        bad = self.photos / "broken.png"
        bad.write_bytes(b"\x89PNG\r\n\x1a\nthis is not an image")
        good = self.photos / "ok.png"
        Image.fromarray(np.random.default_rng(1).integers(0, 255, (64, 64, 3), dtype=np.uint8)).save(good)
        truncated = self.photos / "truncated.png"
        truncated.write_bytes(good.read_bytes()[:60])
        before = self.count()
        for f in (bad, truncated, self.photos / "missing.png"):
            r = self.java("MDIPAutoIngest", "ingest", f, "clean", "dog", check=False)
            self.assertNotEqual(r.returncode, 0)
            self.assertRegex(r.stdout + r.stderr, r"(?i)unsupported|corrupted|missing")
        self.assertEqual(self.count(), before, "no partial record for an unreadable file")

    def test_duplicate_upload_is_controlled(self):
        img = self.photos / "dup.png"
        Image.fromarray(np.full((48, 48, 3), 77, np.uint8)).save(img)
        self.java("MDIPAutoIngest", "ingest", img, "clean", "cat")
        before = self.count()
        r = self.java("MDIPAutoIngest", "ingest", img, "clean", "cat", check=False)
        self.assertNotEqual(r.returncode, 0)
        self.assertIn("Duplicate image", r.stdout + r.stderr)
        self.assertEqual(self.count(), before)

    def test_no_object_grayscale_portrait_landscape(self):
        rng = np.random.default_rng(3)
        cases = {"blank.png": Image.new("RGB", (320, 240), (128, 128, 128)),
                 "gray.png": Image.fromarray(rng.integers(0, 255, (200, 300), dtype=np.uint8), "L"),
                 "portrait.jpg": Image.fromarray(rng.integers(0, 255, (400, 220, 3), dtype=np.uint8)),
                 "landscape.png": Image.fromarray(rng.integers(0, 255, (180, 420, 3), dtype=np.uint8))}
        for name, im in cases.items():
            path = self.photos / name
            im.save(path)
            out = self.java("MDIPAutoIngest", "ingest", path, "clean", "unknown").stdout
            self.assertIn("INGEST", out.upper(), name)
        with closing(sqlite3.connect(self.root / "java_code/database/mdip.sqlite")) as db, db:
            sizes = db.execute("SELECT width, height FROM images WHERE original_path LIKE '%portrait.jpg' "
                               "OR original_path LIKE '%landscape.png' ORDER BY width").fetchall()
            blank = db.execute("SELECT id FROM images WHERE original_path LIKE '%blank.png'").fetchone()[0]
            n_det = db.execute("SELECT COUNT(*) FROM detections WHERE image_id=? AND confidence>=0.25", (blank,)).fetchone()[0]
            desc = db.execute("SELECT COUNT(*) FROM descriptors WHERE descriptor_version=2").fetchone()[0]
        self.assertEqual(sizes, [(220, 400), (420, 180)], "original proportions stored")
        self.assertEqual(n_det, 0, "an image without objects is stored without inventing detections")
        self.assertGreaterEqual(desc, 4, "every ingested image has a verified v2 descriptor")


if __name__ == "__main__":
    unittest.main()
