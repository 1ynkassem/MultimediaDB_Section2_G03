"""V5 section 44: validate_submission.py on temporary repositories (T51, T53-T56, T60, T61, T63, T64)."""
from contextlib import closing
import sys as _s
from pathlib import Path as _P
_PY = _P(__file__).resolve().parents[1]
_s.path[:0] = [str(_PY)]
import hashlib
import json
import sqlite3
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

from PIL import Image

import validate_submission as vs

SCRIPT = _PY / "validate_submission.py"


class SubmissionValidationTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.repo = Path(self.tmp.name) / "MDIP"
        for f in ("java_code/pom.xml", "java_code/src/MDIPDesktopGUI.java", "java_code/src/MDIPJava.java",
                  "java_code/src/MDIPDatabase.java", "java_code/src/MDIPDiagnosis.java", "java_code/src/MDIPClassCBIR.java",
                  "java_code/src/MDIPImageExporter.java", "java_code/src/MDIPAdaptiveRecovery.java",
                  "java_code/src/MDIPLogImporter.java", "python_code/requirements.txt", "python_code/bridge/guided_attack.py",
                  "python_code/bridge/yolo_batch.py", "python_code/attack/compare_attacks.py",
                  "python_code/evaluation/aggregate_recovery.py", "python_code/evaluation/evaluate_anomalies.py",
                  "python_code/models/yolov8n.pt", "python_code/run_final_validation.py", "python_code/validate_submission.py"):
            (self.repo / f).parent.mkdir(parents=True, exist_ok=True)
            (self.repo / f).write_text("x")
        (self.repo / "images").mkdir()
        (self.repo / "images/.gitkeep").write_text("")
        self.db = self.repo / "java_code/database/mdip.sqlite"
        self.db.parent.mkdir(parents=True)
        with closing(sqlite3.connect(self.db)) as c, c:
            c.execute("CREATE TABLE export_records(id INTEGER PRIMARY KEY, created_utc TEXT, kind TEXT, image_id INTEGER, "
                      "filename TEXT, export_path TEXT, sha256 TEXT, original_label TEXT, attacked_label TEXT, result_label TEXT, "
                      "confidence REAL, model TEXT, algorithm TEXT, status TEXT, selected INTEGER, message TEXT)")

    def tearDown(self):
        self.tmp.cleanup()

    def run_tool(self, mode="development"):
        r = subprocess.run([sys.executable, "-X", "utf8", str(SCRIPT), "--repo", str(self.repo), "--mode", mode,
                            "--summary", str(self.repo / "summary.json")], capture_output=True, text=True, encoding="utf-8")
        (self.repo / "summary.json").replace(Path(self.tmp.name) / "summary.json")
        return r.returncode, json.loads((Path(self.tmp.name) / "summary.json").read_text())

    def image(self, name, colour=(10, 120, 200), kind=None, conf=None, model=None, algorithm=None, fmt="PNG", record=True):
        path = self.repo / "images" / name
        Image.new("RGB", (8, 8), colour).save(path, fmt)
        if record:
            with closing(sqlite3.connect(self.db)) as c, c:
                c.execute("INSERT INTO export_records(kind,filename,sha256,confidence,model,algorithm,status,selected) "
                          "VALUES(?,?,?,?,?,?,'EXPORTED',1)", (kind, name, hashlib.sha256(path.read_bytes()).hexdigest(),
                                                               conf, model, algorithm))
        return path

    def status(self, summary, check_prefix):
        return [i["status"] for i in summary["items"] if i["check"].startswith(check_prefix)]

    def test_empty_development_release_is_pending_not_pass(self):
        code, s = self.run_tool()
        self.assertEqual(code, 0)
        self.assertEqual(s["overall"], "PENDING")
        self.assertEqual(self.status(s, "images/ contains"), ["PENDING"])
        self.assertEqual(self.status(s, "report.pdf"), ["PENDING"])

    def test_final_mode_requires_report_video_and_images(self):
        code, s = self.run_tool("final")
        self.assertEqual(code, 1)
        self.assertEqual(self.status(s, "45sec_video.mp4"), ["FAIL"])

    def test_complete_valid_submission_passes_final_mode(self):
        (self.repo / "report.pdf").write_bytes(b"%PDF-1.7\n")
        (self.repo / "45sec_video.mp4").write_bytes(b"\x00\x00\x00\x18ftypmp42")
        self.image("dog_0.95.png", (1, 2, 3), "ORIGINAL", 0.9512)
        self.image("dog_0.95_to_cat_0.87_yolov8n_ifgsm.png", (4, 5, 6), "ATTACKED", 0.8712, "yolov8n", "ifgsm")
        self.image("dog_cat_dog_0.93_median5x5.png", (7, 8, 9), "REPAIRED", 0.9301, None, "median5x5")
        code, s = self.run_tool("final")
        self.assertEqual((code, s["overall"]), (0, "PASS"), s)

    def test_bad_names_jpeg_payload_tampering_and_semantics_fail(self):
        self.image("Dog_0.95.png", record=False)
        self.image("dog_0.91.png", (9, 9, 9), "ORIGINAL", 0.91, fmt="JPEG")          # JPEG bytes with .png name
        p = self.image("cat_0.80.png", (3, 3, 3), "ORIGINAL", 0.80)
        Image.new("RGB", (8, 8), (200, 0, 0)).save(p)                                # modified after export
        self.image("dog_0.95_to_dog_0.80_yolov8n_ifgsm.png", (5, 5, 5), "ATTACKED", 0.80, "yolov8n", "ifgsm")
        self.image("horse_0.50.png", (6, 6, 6), "ORIGINAL", 0.62)                    # confidence mismatch
        code, s = self.run_tool()
        self.assertEqual(code, 1)
        details = {i["check"]: i["detail"] for i in s["items"] if i["status"] == "FAIL"}
        self.assertIn("required name formats", details["images/Dog_0.95.png"])
        self.assertIn("not a PNG", details["images/dog_0.91.png"])
        self.assertIn("differs from the exported image", details["images/cat_0.80.png"])
        self.assertIn("not a successful attack", details["images/dog_0.95_to_dog_0.80_yolov8n_ifgsm.png"])
        self.assertIn("differs from stored", details["images/horse_0.50.png"])

    def test_duplicates_and_missing_provenance_fail(self):
        self.image("dog_0.95.png", (1, 1, 1), "ORIGINAL", 0.95)
        self.image("cat_0.95.png", (1, 1, 1), "ORIGINAL", 0.95)
        self.image("car_0.90.png", (2, 2, 2), record=False)
        code, s = self.run_tool()
        self.assertEqual(code, 1)
        self.assertEqual(self.status(s, "no duplicate image content"), ["FAIL"])
        self.assertIn("FAIL", self.status(s, "images/car_0.90.png"))

    def test_extra_top_level_folder_fails_structure(self):
        (self.repo / "results").mkdir()
        code, s = self.run_tool()
        self.assertEqual(self.status(s, "top level contains only"), ["FAIL"])

    def test_software_package_accepts_archived_provenance_without_model_or_db(self):
        import csv
        rows = []
        entries = [("dog_0.95.png", (1, 2, 3), "ORIGINAL", 0.95, "dog", "", "dog", "", ""),
                   ("dog_0.95_to_cat_0.87_yolov8n_ifgsm.png", (4, 5, 6), "ATTACKED", 0.87, "dog", "cat", "cat", "yolov8n", "ifgsm"),
                   ("dog_cat_dog_0.93_median5x5.png", (7, 8, 9), "REPAIRED", 0.93, "dog", "cat", "dog", "", "median5x5")]
        for index, (name, colour, kind, conf, orig, attacked, result, model, algo) in enumerate(entries, 1):
            p = self.image(name, colour, record=False)
            rows.append(dict(filename=name, kind=kind, image_id=index, original_label=orig,
                             attacked_label=attacked, result_label=result, confidence=conf,
                             model=model, algorithm=algo, sha256=hashlib.sha256(p.read_bytes()).hexdigest()))
        manifest = self.repo / vs.ARCHIVED_MANIFEST
        manifest.parent.mkdir(parents=True)
        with manifest.open("w", newline="", encoding="utf-8") as f:
            writer = csv.DictWriter(f, fieldnames=list(rows[0]))
            writer.writeheader()
            writer.writerows(rows)
        self.db.unlink()
        (self.repo / "python_code/models/yolov8n.pt").unlink()
        for name in ("java_code/README.md", "python_code/README.md", "python_code/evaluation/audit_submission_images.py",
                     "java_code/scripts/SETUP_WINDOWS.ps1", "java_code/scripts/setup_unix.sh"):
            p = self.repo / name
            p.parent.mkdir(parents=True, exist_ok=True)
            p.write_text("YOLO('yolov8n.pt')")
        code, summary = self.run_tool("software-package")
        self.assertEqual((code, summary["overall"]), (0, "PASS"), summary)
        self.assertFalse(self.status(summary, "report.pdf"))
        (self.repo / "images/dog_0.95.png").unlink()
        code, summary = self.run_tool("software-package")
        self.assertEqual(code, 1)
        self.assertEqual(self.status(summary, "all archived submission files"), ["FAIL"])

    def test_patterns_match_java_exporter(self):
        java = (_PY.parent / "java_code/src/MDIPImageExporter.java").read_text(encoding="utf-8")
        self.assertIn('LABEL = "[a-z0-9]+(?:-[a-z0-9]+)*"', java)
        self.assertIn('CONF = "(?:0\\\\.\\\\d\\\\d|1\\\\.00)"', java)
        self.assertEqual(vs.classify("dog_0.95_to_cat_0.87_yolov8n_ifgsm.png")[0], "ATTACKED")
        self.assertEqual(vs.classify("dog_cat_dog_0.93_gaussian5x5sigma1p2.png")[0], "REPAIRED")


if __name__ == "__main__":
    unittest.main()
