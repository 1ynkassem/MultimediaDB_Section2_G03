"""Image-free regression checks; temporary images never touch the working database."""
from contextlib import closing
import sys as _s
from pathlib import Path as _P
_PY = _P(__file__).resolve().parents[1]
_s.path[:0] = [str(_PY), str(_PY / 'evaluation'), str(_PY / 'tools')]
import csv, importlib.util, json, shutil, sqlite3, subprocess, tempfile, unittest
from pathlib import Path
from unittest.mock import patch
from java_runner import direct_command
ROOT=Path(__file__).resolve().parents[2]
class BugfixRelease(unittest.TestCase):
    @unittest.skipUnless(shutil.which('javac') and shutil.which('java'),'JDK unavailable')
    def test_filter_path_bilateral_and_contours_from_java_directory(self):
        from PIL import Image
        with tempfile.TemporaryDirectory() as td:
            r=Path(td); (r/'java_code').mkdir();(r/'java_code/pom.xml').touch();(r/'classes').mkdir()
            subprocess.run(['javac','-encoding','UTF-8','--release','17','-d',str(r/'classes'),str(ROOT/'java_code/src/MDIPPaths.java'),str(ROOT/'java_code/src/MDIPRuns.java'),str(ROOT/'java_code/src/MDIPJava.java'),str(ROOT/'java_code/src/MDIPUnicodeLauncher.java')],check=True)
            im=Image.new('RGB',(16,16));im.putdata([(x*15,y*15,100) for y in range(16) for x in range(16)])
            im.save(r/'clean.png');im.save(r/'input.png')
            p=subprocess.run(direct_command('java',str(r/'classes'),'MDIPJava',r/'input.png',r/'clean.png'),cwd=r/'java_code',check=True,capture_output=True,text=True,encoding="utf-8")
            # v5: each execution has its own run directory under java_code/results/defense/<image-key>/<run-id>/
            out=Path([l for l in p.stdout.splitlines() if l.startswith('RUN_DIR: ')][0][9:])
            self.assertEqual(out.parent.parent,r/'java_code/results/defense')
            self.assertIn('"status": "COMPLETE"',(out/'run_manifest.json').read_text())
            self.assertTrue((out/'bilateral_k5.png').is_file());self.assertFalse((r/'java_code/java_code').exists())
            with (out/'contour_metrics.csv').open() as f: self.assertEqual(len(list(csv.DictReader(f))),6)
    def test_no_special_image_id_2_dependency(self):
        spec=importlib.util.spec_from_file_location('aggregate',ROOT/'python_code/evaluation/aggregate_recovery.py');m=importlib.util.module_from_spec(spec);spec.loader.exec_module(m)
        with tempfile.TemporaryDirectory() as td:
            r=Path(td);(r/'java_code/database').mkdir(parents=True);out=r/'out';out.mkdir()
            with closing(sqlite3.connect(r/'java_code/database/mdip.sqlite')) as db, db:
                db.executescript('''CREATE TABLE images(id INTEGER,parent_id INTEGER,file_path TEXT,known_label TEXT);CREATE TABLE attacks(image_id INTEGER,target_label TEXT,seed INTEGER,steps INTEGER,epsilon_pixels INTEGER);CREATE TABLE guided_attack_runs(id INTEGER,poisoned_image_id INTEGER,verified_target_flip INTEGER);CREATE TABLE detections(image_id INTEGER,label TEXT,confidence REAL);INSERT INTO images VALUES(1,NULL,'clean.png','dog'),(2,1,'poison.png','dog');INSERT INTO attacks VALUES(2,'cat',42,10,8);''')
            with patch.object(m,'ROOT',r),patch.object(m,'OUT',out):m.main()
            with (out/'attack_outcomes.csv').open() as f:self.assertEqual(list(csv.DictReader(f))[0]['target_verified'],'False')
            self.assertIsNone(json.loads((out/'operating_point.json').read_text())['selected'])
    def test_empty_release_schema(self):
        with closing(sqlite3.connect(ROOT/'java_code/database/mdip.sqlite')) as db, db:
            self.assertEqual(db.execute('PRAGMA integrity_check').fetchone()[0],'ok')
            self.assertTrue({'psnr_db','ssim','source_confidence_before','saved_linf_pixels'} <= {r[1] for r in db.execute('PRAGMA table_info(guided_attack_runs)')})
            self.assertIn('high_frequency_energy',{r[1] for r in db.execute('PRAGMA table_info(diagnoses)')})
if __name__=='__main__':unittest.main()
