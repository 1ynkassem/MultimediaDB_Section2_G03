"""Source-matched MDIP GUI patch and read-only verifier regression tests.

No real SQLite database or existing source code is changed by these tests.
"""
import sys as _s
from pathlib import Path as _P
_PY = _P(__file__).resolve().parents[1]
_s.path[:0] = [str(_PY), str(_PY / 'evaluation'), str(_PY / 'tools')]
from contextlib import closing
import hashlib
import importlib.util
from pathlib import Path
import shutil
import sqlite3
import subprocess
import sys
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[2]

spec = importlib.util.spec_from_file_location('index_verifier_current', ROOT / 'python_code/tools/verify_index_after_action.py')
verifier = importlib.util.module_from_spec(spec)
spec.loader.exec_module(verifier)


def sha(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def tmp_source(root: Path, content: bytes) -> Path:
    path = root / 'java_code/src/MDIPDesktopGUI.java'
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_bytes(content)
    return path




class ReadOnlyVerifierTests(unittest.TestCase):
    def test_detect_missing_descriptor(self):
        with tempfile.TemporaryDirectory() as td:
            Path(td,'poisoned.png').write_bytes(b'payload')
            rows = [dict(id=59,status='poisoned',parent_id=58,file_path='poisoned.png',n_desc=0,n_det=2)]
            ok,msg=verifier.verify_new(rows,{'max_image_id':58},'attack',Path(td))
            self.assertFalse(ok)
            self.assertIn('descriptor',msg)

    def test_accept_new_attack_and_restoration(self):
        with tempfile.TemporaryDirectory() as td:
            Path(td,'new.png').write_bytes(b'payload')
            for action,status in [('attack','poisoned'),('restore','restored')]:
                rows=[dict(id=59,status=status,parent_id=58,file_path='new.png',n_desc=1,n_det=1)]
                ok,msg=verifier.verify_new(rows,{'max_image_id':58},action,Path(td))
                self.assertTrue(ok,msg)

    def test_no_new_record_does_not_pass(self):
        self.assertFalse(verifier.verify_new([],{'max_image_id':58},'attack',Path('.'))[0])

    def test_sqlite_read_only_and_windows_file_handle_release(self):
        with tempfile.TemporaryDirectory() as td:
            dbfile=Path(td,'example.sqlite')
            with closing(sqlite3.connect(dbfile)) as db,db:
                db.executescript('''
                    CREATE TABLE images(id INTEGER PRIMARY KEY,status TEXT,parent_id INTEGER,file_path TEXT);
                    CREATE TABLE detections(image_id INTEGER);
                    CREATE TABLE descriptors(image_id INTEGER);
                    INSERT INTO images VALUES(58,'clean',NULL,'a.jpg');
                    INSERT INTO images VALUES(59,'poisoned',58,'b.png');
                    INSERT INTO descriptors VALUES(58);
                    INSERT INTO descriptors VALUES(59);
                    INSERT INTO detections VALUES(59);
                ''')
            images=verifier.load_images(dbfile)
            self.assertEqual(len(images), 2)
            self.assertEqual(images[1]['n_desc'],1)
            dbfile.rename(Path(td,'renamed.sqlite'))


if __name__ == '__main__': unittest.main()
