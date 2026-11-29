"""Offline tests for safe GUI patching and read-only post-action verification."""
import sys as _s
from pathlib import Path as _P
_PY = _P(__file__).resolve().parents[1]
_s.path[:0] = [str(_PY), str(_PY / 'evaluation'), str(_PY / 'tools')]
import importlib.util
import pathlib
import sqlite3
import subprocess
import sys
import tempfile
import unittest
from contextlib import closing

ROOT = pathlib.Path(__file__).resolve().parents[2]
spec = importlib.util.spec_from_file_location('verifier', ROOT / 'python_code/tools/verify_index_after_action.py')
verifier = importlib.util.module_from_spec(spec)
spec.loader.exec_module(verifier)

class CloseoutTests(unittest.TestCase):
    def test_verifier_detects_unindexed_attack(self):
        old = {'max_image_id': 10}
        new = [dict(id=11, status='poisoned', parent_id=10, file_path='a.png', n_desc=0, n_det=1)]
        with tempfile.TemporaryDirectory() as td:
            pathlib.Path(td,'a.png').write_bytes(b'x')
            ok,reason=verifier.verify_new(new,old,'attack',pathlib.Path(td))
            self.assertFalse(ok)
            self.assertIn('descriptor',reason)

    def test_verifier_detects_indexed_attack(self):
        old = {'max_image_id': 10}
        new = [dict(id=11,status='poisoned',parent_id=10,file_path='a.png',n_desc=1,n_det=1)]
        with tempfile.TemporaryDirectory() as td:
            pathlib.Path(td,'a.png').write_bytes(b'x')
            ok,reason=verifier.verify_new(new,old,'attack',pathlib.Path(td))
            self.assertTrue(ok,reason)

    def test_verifier_detects_indexed_restoration(self):
        old = {'max_image_id': 11}
        new = [dict(id=12,status='restored',parent_id=11,file_path='a.png',n_desc=1,n_det=1)]
        with tempfile.TemporaryDirectory() as td:
            pathlib.Path(td,'a.png').write_bytes(b'x')
            ok,reason=verifier.verify_new(new,old,'restore',pathlib.Path(td))
            self.assertTrue(ok,reason)

    def test_no_new_record_cannot_pass(self):
        for action in ('attack','restore'):
            self.assertFalse(verifier.verify_new([],{'max_image_id':9},action,pathlib.Path('.'))[0])

    def test_load_images_read_only_and_releases_windows_handles(self):
        with tempfile.TemporaryDirectory() as td:
            dbpath = pathlib.Path(td,'db.sqlite')
            with closing(sqlite3.connect(dbpath)) as conn, conn:
                conn.executescript('''
                    CREATE TABLE images(id INTEGER PRIMARY KEY,status TEXT,parent_id INTEGER,file_path TEXT);
                    CREATE TABLE descriptors(image_id INTEGER);
                    CREATE TABLE detections(image_id INTEGER);
                    INSERT INTO images VALUES(1,'clean',NULL,'photo.png');
                    INSERT INTO descriptors VALUES(1);
                    INSERT INTO detections VALUES(1);
                ''')
            rows=verifier.load_images(dbpath)
            self.assertEqual(rows[0]['n_desc'],1)
            self.assertEqual(rows[0]['n_det'],1)
            moved = pathlib.Path(td,'moved.sqlite')
            dbpath.rename(moved)  # Windows file lock regression
            self.assertTrue(moved.is_file())

