"""v4 integration tests against the REAL Java classes and a temporary SQLite project.

Covers: filter-log import for poisoned and flagged images (and refusal for clean),
duplicate-free re-import, log viewing for every status (clean/poisoned/restored/
flagged) with independent sections, descriptor indexing failure + retry, and launch
import sys as _s
from pathlib import Path as _P
_PY = _P(__file__).resolve().parents[1]
_s.path[:0] = [str(_PY), str(_PY / 'evaluation'), str(_PY / 'tools')]
from the project root and from the java/ sub-directory.

Needs a JDK (javac/java) and the SQLite JDBC driver. The driver is taken from
MDIP_SQLITE_JAR (one or more jars separated by the OS path separator) or from the
local Maven cache (~/.m2). Without them the tests are SKIPPED, never passed.
No YOLO model is needed. Nothing touches the project's own database.
"""
from contextlib import closing
import glob
import os
import shutil
import sqlite3
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "python_code"))
from java_runner import direct_command


def driver_classpath():
    env = os.environ.get("MDIP_SQLITE_JAR")
    if env:
        jars = [j for j in env.split(os.pathsep) if j and Path(j).is_file()]
        return os.pathsep.join(jars) if jars else None
    m2 = Path.home() / ".m2/repository"
    sqlite = sorted(glob.glob(str(m2 / "org/xerial/sqlite-jdbc/*/sqlite-jdbc-*.jar")))
    slf4j = sorted(glob.glob(str(m2 / "org/slf4j/slf4j-api/*/slf4j-api-*.jar")))
    if not sqlite:
        return None
    return os.pathsep.join([sqlite[-1]] + slf4j[-1:])


JAVAC, JAVA, DRIVER = shutil.which("javac"), shutil.which("java"), driver_classpath()


@unittest.skipUnless(JAVAC and JAVA and DRIVER, "JDK or SQLite JDBC driver unavailable (set MDIP_SQLITE_JAR)")
class V4Integration(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.tmp = tempfile.TemporaryDirectory()
        cls.classes = Path(cls.tmp.name) / "classes"
        sources = [str(p) for p in sorted((ROOT / "java_code/src").glob("*.java"))]
        subprocess.run([JAVAC, "-encoding", "UTF-8", "--release", "17", "-nowarn", "-d", str(cls.classes), *sources],
                       check=True, capture_output=True)
        cls.cp = os.pathsep.join([str(cls.classes), DRIVER])

    @classmethod
    def tearDownClass(cls):
        cls.tmp.cleanup()

    # ---------------------------------------------------------------- helpers
    def setUp(self):
        self.work = tempfile.TemporaryDirectory()
        self.root = Path(self.work.name) / "project"
        (self.root / "java_code").mkdir(parents=True)
        (self.root / "java_code/pom.xml").write_text("<project/>", encoding="utf-8")
        (self.root / "java_code/database").mkdir(parents=True)
        from PIL import Image
        self.images = {}
        for name, colour in (("clean", (180, 120, 60)), ("poisoned", (182, 118, 63)),
                             ("flagged", (40, 90, 200)), ("restored", (181, 119, 61))):
            im = Image.new("RGB", (64, 64), colour)
            im.putpixel((5, 5), (255, 255, 255))
            path = Path(self.work.name) / f"{name}.png"
            im.save(path)
            self.images[name] = path
        self.java("MDIPDatabase", "init")
        self.ids = {}
        self.ids["clean"] = self.ingest("clean", "clean", "dog")
        self.ids["poisoned"] = self.ingest("poisoned", "poisoned", "dog", self.ids["clean"])
        self.ids["flagged"] = self.ingest("flagged", "clean", "cat")
        self.ids["restored"] = self.ingest("restored", "restored", "dog", self.ids["poisoned"])
        with closing(sqlite3.connect(self.root / "java_code/database/mdip.sqlite")) as db, db:   # as MDIPDiagnosis does for a FLAGGED upload
            db.execute("UPDATE images SET status='flagged' WHERE id=?", (self.ids["flagged"],))

    def tearDown(self):
        self.work.cleanup()

    def java(self, *args, cwd=None, check=True, env=None):
        r = subprocess.run(direct_command(JAVA, self.cp, *args),
                           cwd=cwd or self.root, capture_output=True, text=True, encoding="utf-8",
                           env={**os.environ, "MDIP_PYTHON": sys.executable, "PYTHONIOENCODING": "utf-8", **(env or {})})
        if check and r.returncode != 0:
            self.fail(f"{args} failed ({r.returncode}):\n{r.stdout}\n{r.stderr}")
        return r

    def ingest(self, image, status, label, parent=None):
        args = ["MDIPDatabase", "ingest", str(self.images[image]), status, label]
        if parent is not None:
            args.append(str(parent))
        out = self.java(*args).stdout
        return int(out.strip().splitlines()[-1].split(":")[-1])

    def run_dir(self, *args, cwd=None):
        out = self.java("MDIPJava", *map(str, args), cwd=cwd).stdout
        lines = [l for l in out.splitlines() if l.startswith("RUN_DIR: ")]
        self.assertEqual(len(lines), 1, "MDIPJava must report exactly one run directory")
        return Path(lines[0][len("RUN_DIR: "):].strip())

    def filter_log(self, image, *extra):
        csv = self.run_dir(self.images[image], *extra) / "filter_log.csv"
        self.assertTrue(csv.is_file(), "MDIPJava produced no filter_log.csv")
        return csv

    def events(self, image_id):
        with closing(sqlite3.connect(self.root / "java_code/database/mdip.sqlite")) as db, db:
            return db.execute("SELECT COUNT(*), GROUP_CONCAT(DISTINCT source_status) FROM processing_events "
                              "WHERE source_image_id=?", (image_id,)).fetchone()

    # ---------------------------------------------------------------- 1. log import
    def test_import_for_poisoned_and_flagged_without_duplicates(self):
        csv_p = self.filter_log("poisoned")
        self.java("MDIPLogImporter", "import", str(csv_p), str(self.ids["poisoned"]))
        n, status = self.events(self.ids["poisoned"])
        self.assertGreater(n, 0)
        self.assertEqual(status, "poisoned")
        self.java("MDIPLogImporter", "import", str(csv_p), str(self.ids["poisoned"]))
        self.assertEqual(self.events(self.ids["poisoned"])[0], n, "re-import must not duplicate entries")

        csv_f = self.filter_log("flagged")
        out = self.java("MDIPLogImporter", "import", str(csv_f), str(self.ids["flagged"])).stdout
        self.assertIn("suspected adversarial anomaly", out)
        n_f, status_f = self.events(self.ids["flagged"])
        self.assertGreater(n_f, 0)
        self.assertEqual(status_f, "flagged", "flagged history stays distinguishable from confirmed poisoning")
        with closing(sqlite3.connect(self.root / "java_code/database/mdip.sqlite")) as db, db:
            steps = db.execute("SELECT pipeline, step, operation, parameters FROM processing_events "
                               "WHERE source_image_id=? ORDER BY pipeline, step", (self.ids["flagged"],)).fetchall()
        self.assertTrue(all(op and params is not None and step >= 1 for _, step, op, params in steps),
                        "every operation stored with parameters and execution order")

    def test_import_refused_for_clean_image(self):
        csv_p = self.filter_log("poisoned")
        r = self.java("MDIPLogImporter", "import", str(csv_p), str(self.ids["clean"]), check=False)
        self.assertNotEqual(r.returncode, 0)
        self.assertIn("only for poisoned or flagged", r.stdout + r.stderr)
        self.assertEqual(self.events(self.ids["clean"])[0], 0)

    # ---------------------------------------------------------------- 2. log viewing
    def test_audit_view_for_every_status(self):
        self.java("MDIPLogImporter", "import", str(self.filter_log("poisoned")), str(self.ids["poisoned"]))
        for status, image_id in self.ids.items():
            out = self.java("MDIPAuditView", str(image_id)).stdout
            for section in ("1. RECORD", "2. LINEAGE", "3. TARGETED ATTACK AUDIT",
                            "4. FILTER-PROCESSING HISTORY", "5. RESTORATION AUDIT", "6. DIAGNOSES"):
                self.assertIn(section, out, f"{status}: section {section} missing")
            self.assertNotIn("is not marked poisoned", out)
        clean_out = self.java("MDIPAuditView", str(self.ids["clean"])).stdout
        self.assertIn("No filter-processing history recorded", clean_out, "friendly message when no log exists")
        self.assertIn("Total operations", self.java("MDIPAuditView", str(self.ids["poisoned"])).stdout)

    def test_audit_view_unknown_image(self):
        r = self.java("MDIPAuditView", "999", check=False)
        self.assertIn("does not exist", r.stdout + r.stderr)

    # ---------------------------------------------------------------- 6. descriptors
    def test_descriptor_failure_retry_and_idempotence(self):
        missing = self.java("MDIPDescriptorStore", "missing").stdout
        self.assertIn("without a CBIR descriptor", missing)
        ok = self.java("MDIPDescriptorStore", "ensure", str(self.ids["clean"])).stdout
        self.assertIn("verified", ok)
        self.java("MDIPDescriptorStore", "ensure", str(self.ids["clean"]))        # repeatable
        with closing(sqlite3.connect(self.root / "java_code/database/mdip.sqlite")) as db, db:
            self.assertEqual(db.execute("SELECT COUNT(*) FROM descriptors WHERE image_id=?",
                                        (self.ids["clean"],)).fetchone()[0], 1)
            stored = db.execute("SELECT file_path FROM images WHERE id=?", (self.ids["poisoned"],)).fetchone()[0]
        stored_path = Path(stored) if Path(stored).is_absolute() else self.root / stored
        hidden = stored_path.with_suffix(".hidden")
        stored_path.rename(hidden)                                              # simulate a failure
        r = self.java("MDIPDescriptorStore", "ensure", str(self.ids["poisoned"]), check=False)
        self.assertNotEqual(r.returncode, 0)
        self.assertIn("MISSING", r.stdout + r.stderr)
        with closing(sqlite3.connect(self.root / "java_code/database/mdip.sqlite")) as db, db:
            self.assertEqual(db.execute("SELECT COUNT(*) FROM images WHERE id=?",
                                        (self.ids["poisoned"],)).fetchone()[0], 1, "saved image preserved")
        hidden.rename(stored_path)                                              # retry succeeds
        self.assertIn("verified", self.java("MDIPDescriptorStore", "ensure", str(self.ids["poisoned"])).stdout)

    def test_descriptor_v1_row_is_migrated_and_reindexed_to_v2(self):
        cid = self.ids["clean"]
        self.java("MDIPDescriptorStore", "ensure", str(cid))
        db_path = self.root / "java_code/database/mdip.sqlite"
        with closing(sqlite3.connect(db_path)) as db, db:
            v, edges = db.execute("SELECT descriptor_version, length(edge_bins) FROM descriptors WHERE image_id=?", (cid,)).fetchone()
            self.assertEqual((v, edges), (2, 17 * 8))
            db.execute("UPDATE descriptors SET descriptor_version=1, edge_bins=NULL, descriptor_type='RGB_JOINT_8x8x8_L1'")
        self.assertIn(str(cid), self.java("MDIPDescriptorStore", "missing").stdout, "outdated v1 rows are listed for re-indexing")
        self.assertIn("verified", self.java("MDIPDescriptorStore", "ensure", str(cid)).stdout)
        with closing(sqlite3.connect(db_path)) as db, db:
            v, edges, kind = db.execute("SELECT descriptor_version, length(edge_bins), descriptor_type FROM descriptors "
                                        "WHERE image_id=?", (cid,)).fetchone()
        self.assertEqual((v, edges), (2, 17 * 8))
        self.assertIn("EDGE_ORIENT", kind)

    def test_descriptor_migration_on_legacy_table_without_version_columns(self):
        db_path = self.root / "java_code/database/mdip.sqlite"
        with closing(sqlite3.connect(db_path)) as db, db:
            db.execute("DROP TABLE IF EXISTS descriptors")
            db.execute("CREATE TABLE descriptors(image_id INTEGER PRIMARY KEY REFERENCES images(id) ON DELETE CASCADE, "
                       "descriptor_type TEXT NOT NULL, bins BLOB NOT NULL, width INTEGER NOT NULL, height INTEGER NOT NULL, "
                       "updated_at TEXT NOT NULL, source_sha256 TEXT, source_mtime_ms INTEGER)")
            db.execute("INSERT INTO descriptors VALUES(?, 'RGB_JOINT_8x8x8_L1', zeroblob(4096), 64, 64, 'x', 'old', 0)",
                       (self.ids["clean"],))
        self.java("MDIPDescriptorStore", "ensure", str(self.ids["clean"]))
        with closing(sqlite3.connect(db_path)) as db, db:
            cols = {r[1] for r in db.execute("PRAGMA table_info(descriptors)")}
            self.assertTrue({"descriptor_version", "edge_bins"} <= cols, "columns added by ALTER TABLE (no data loss)")
            self.assertEqual(db.execute("SELECT descriptor_version FROM descriptors WHERE image_id=?",
                                        (self.ids["clean"],)).fetchone()[0], 2)

    # ---------------------------------------------------------------- attack attempts (V5 sections 10/12)
    def attack_env(self, dog_detected=True):
        (self.root / "python_code/models").mkdir(parents=True, exist_ok=True)
        (self.root / "python_code/models/yolov8n.pt").write_bytes(b"not a real model")
        (self.root / "python_code/bridge").mkdir(parents=True, exist_ok=True)
        (self.root / "python_code/bridge/guided_attack.py").write_text("import sys; sys.exit(1)\n")
        ref = self.ingest("flagged", "clean", "cat")          # clean cat reference
        with closing(sqlite3.connect(self.root / "java_code/database/mdip.sqlite")) as db, db:
            if dog_detected:
                db.execute("INSERT INTO detections(image_id,label,confidence,x1,y1,x2,y2) VALUES(?,?,?,?,?,?,?)",
                           (self.ids["clean"], "dog", 0.9, 1, 1, 60, 60))
        return ref

    def attempts(self):
        with closing(sqlite3.connect(self.root / "java_code/database/mdip.sqlite")) as db, db:
            return db.execute("SELECT status, error FROM attack_attempts ORDER BY id").fetchall()

    def test_attack_attempts_invalid_error_and_interrupted_are_recorded(self):
        ref = self.attack_env()
        r = self.java("MDIPGuidedAttack", "run", str(self.ids["clean"]), "cat", str(ref), "9", check=False)
        self.assertNotEqual(r.returncode, 0)
        self.assertEqual(self.attempts()[-1][0], "INVALID_ATTACK", "epsilon 9 > 8 must be rejected and recorded")
        r = self.java("MDIPGuidedAttack", "run", str(self.ids["clean"]), "cat", str(ref), "8", "10", "42",
                      check=False, env={"MDIP_PYTHON": sys.executable})
        self.assertNotEqual(r.returncode, 0)
        status, error = self.attempts()[-1]
        self.assertEqual(status, "PROCESSING_ERROR", "a failing Python bridge is a processing error")
        self.assertIn("exit 1", error)
        with closing(sqlite3.connect(self.root / "java_code/database/mdip.sqlite")) as db, db:
            self.assertEqual(db.execute("SELECT MAX(id) FROM images").fetchone()[0], max(self.ids.values()) + 1,
                             "no image ingested after a failure (only the cat reference was added)")
            db.execute("INSERT INTO attack_attempts(created_utc, attack_method, status) "
                       "VALUES('2020-01-01T00:00:00Z','ifgsm','RUNNING')")
        self.java("MDIPGuidedAttack", "run", str(self.ids["clean"]), "cat", str(ref), "0", check=False)
        statuses = [s for s, _ in self.attempts()]
        self.assertNotIn("RUNNING", statuses, "an interrupted (stale RUNNING) attempt is closed as PROCESSING_ERROR")
        with closing(sqlite3.connect(self.root / "java_code/database/mdip.sqlite")) as db, db:
            err = db.execute("SELECT error FROM attack_attempts WHERE created_utc='2020-01-01T00:00:00Z'").fetchone()[0]
        self.assertIn("interrupted", err)

    def test_attack_on_undetected_source_is_invalid(self):
        ref = self.attack_env(dog_detected=False)
        r = self.java("MDIPGuidedAttack", "run", str(self.ids["clean"]), "cat", str(ref), check=False)
        self.assertNotEqual(r.returncode, 0)
        status, error = self.attempts()[-1]
        self.assertEqual(status, "INVALID_ATTACK")
        self.assertIn("no stored 'dog' detection", error)

    def test_attack_same_source_and_target_label_is_invalid(self):
        ref = self.attack_env()
        r = self.java("MDIPGuidedAttack", "run", str(self.ids["clean"]), "dog", str(self.ids["restored"]), check=False)
        self.assertNotEqual(r.returncode, 0)

    # ---------------------------------------------------------------- 9. portability
    def test_launch_from_java_subdirectory(self):
        out = self.java("MDIPAuditView", str(self.ids["restored"]), cwd=self.root / "java_code").stdout
        self.assertIn("2. LINEAGE", out)
        run = self.run_dir(self.images["clean"], cwd=self.root / "java_code")
        self.assertTrue((run / "filter_log.csv").is_file())
        self.assertEqual(run.parents[2], self.root / "java_code/results")
        self.assertFalse((self.root / "java_code/java_code").exists(), "outputs must go to <repo>/java_code/results")

    # ---------------------------------------------------------------- 10. processing runs (V5 section 10)
    def run_events(self, image_id):
        with closing(sqlite3.connect(self.root / "java_code/database/mdip.sqlite")) as db, db:
            return db.execute("SELECT run_id, COUNT(*) FROM processing_events WHERE source_image_id=? "
                              "GROUP BY run_id ORDER BY run_id", (image_id,)).fetchall()

    def test_same_image_twice_creates_two_runs_and_both_histories(self):
        pid = self.ids["poisoned"]
        first = self.filter_log("poisoned", "--image-id", pid)
        second = self.filter_log("poisoned", "--image-id", pid)
        self.assertNotEqual(first.parent, second.parent, "each execution needs its own run directory")
        self.assertEqual(first.parent.parent, second.parent.parent)
        self.assertEqual(first.parent.parent.name, f"image_{pid}")
        self.assertTrue(first.is_file(), "the second run must not overwrite the first")
        self.java("MDIPLogImporter", "import", str(first), str(pid))
        self.java("MDIPLogImporter", "import", str(second), str(pid))
        per_run = self.run_events(pid)
        self.assertEqual(len(per_run), 2, "both processing histories are kept")
        self.assertEqual(per_run[0][1], per_run[1][1])
        with closing(sqlite3.connect(self.root / "java_code/database/mdip.sqlite")) as db, db:
            runs = db.execute("SELECT run_id, status, input_sha256 FROM processing_runs WHERE source_image_id=?",
                              (pid,)).fetchall()
        self.assertEqual(len(runs), 2)
        self.assertTrue(all(r[1] == "COMPLETE" and len(r[2]) == 64 for r in runs))
        self.java("MDIPLogImporter", "import", str(second), str(pid))      # duplicate import adds nothing
        self.assertEqual(self.run_events(pid), per_run)

    def test_incomplete_run_is_refused_and_other_runs_stay_intact(self):
        pid = self.ids["poisoned"]
        good = self.filter_log("poisoned", "--image-id", pid)
        self.java("MDIPLogImporter", "import", str(good), str(pid))
        before = self.run_events(pid)
        broken = self.filter_log("poisoned", "--image-id", pid)
        manifest = broken.parent / "run_manifest.json"
        manifest.write_text(manifest.read_text(encoding="utf-8").replace('"COMPLETE"', '"RUNNING"'), encoding="utf-8")
        r = self.java("MDIPLogImporter", "import", str(broken), str(pid), check=False)
        self.assertNotEqual(r.returncode, 0)
        self.assertIn("not COMPLETE", r.stdout + r.stderr)
        self.assertEqual(self.run_events(pid), before, "a refused run must not change other runs")
        self.assertTrue(good.is_file())

    def test_same_filename_in_different_folders_never_overwrites(self):
        from PIL import Image
        a_dir, b_dir = Path(self.work.name) / "a", Path(self.work.name) / "b"
        a_dir.mkdir(); b_dir.mkdir()
        Image.new("RGB", (32, 32), (10, 20, 30)).save(a_dir / "photo.png")
        Image.new("RGB", (32, 32), (200, 20, 30)).save(b_dir / "photo.png")
        ra, rb = self.run_dir(a_dir / "photo.png"), self.run_dir(b_dir / "photo.png")
        self.assertNotEqual(ra.parent, rb.parent, "different content with the same name gets a different key")
        self.assertTrue(ra.parent.name.startswith("file_photo_") and rb.parent.name.startswith("file_photo_"))
        self.assertTrue((ra / "filter_log.csv").is_file() and (rb / "filter_log.csv").is_file())

    def test_paths_with_spaces_and_non_ascii(self):
        from PIL import Image
        folder = Path(self.work.name) / "dossier with spaces" / "صور é"
        folder.mkdir(parents=True)
        Image.new("RGB", (32, 32), (90, 140, 30)).save(folder / "chien été.png")
        run = self.run_dir(folder / "chien été.png")
        self.assertTrue((run / "gaussian_k3_s0.70.png").is_file())
        self.assertIn("COMPLETE", (run / "run_manifest.json").read_text(encoding="utf-8"))


if __name__ == "__main__":
    unittest.main()
