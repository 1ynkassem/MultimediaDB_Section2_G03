"""Two isolated regression tests; never opens the user's real mdip.sqlite."""
import sys as _s
from pathlib import Path as _P
_PY = _P(__file__).resolve().parents[1]
_s.path[:0] = [str(_PY), str(_PY / 'evaluation'), str(_PY / 'tools')]
import contextlib
import io
import hashlib
import sqlite3
import sys
import tempfile
import unittest
from pathlib import Path

from PIL import Image

ROOT = Path(__file__).resolve().parents[2]
from mdip_migrate_descriptors import migrate
from mdip_qa import Audit


class DescriptorMigrationTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.root = Path(self.tmp.name)
        (self.root / 'java_code').mkdir()
        (self.root / 'java_code/pom.xml').write_text('<project/>')
        (self.root / 'java_code/database').mkdir(parents=True)
        imgpath = self.root / 'java_code/database/example.png'
        Image.new('RGB', (16, 16), (30, 70, 130)).save(imgpath)
        self.imgpath = imgpath
        self.dbpath = self.root / 'java_code/database/mdip.sqlite'
        with contextlib.closing(sqlite3.connect(self.dbpath)) as conn:
            conn.execute('CREATE TABLE descriptors(image_id INTEGER PRIMARY KEY, bins BLOB, width INTEGER, height INTEGER, updated_at TEXT)')
            conn.execute('CREATE TABLE images(id INTEGER PRIMARY KEY, file_path TEXT, status TEXT, known_label TEXT, parent_id INTEGER)')
            conn.execute('INSERT INTO images VALUES (1, ?, ?, ?, NULL)', ('java_code/database/example.png', 'clean', 'zebra'))
            conn.execute('CREATE TABLE detections(image_id INTEGER, label TEXT, confidence REAL, x1 REAL, y1 REAL, x2 REAL, y2 REAL)')
            conn.execute('CREATE TABLE diagnoses(image_id INTEGER, verdict TEXT)')
            conn.execute('CREATE TABLE attacks(id INTEGER PRIMARY KEY)')
            conn.execute('CREATE TABLE filter_log(id INTEGER PRIMARY KEY)')
            import struct
            hist=[0.0]*512
            hist[((30//32)*8+(70//32))*8+(130//32)]=1.0
            conn.execute('INSERT INTO descriptors VALUES (1, ?,16,16,?)', (struct.pack('>512d', *hist), '2026'))
            conn.commit()

    def tearDown(self):
        self.tmp.cleanup()

    def test_migration_creates_backup_and_is_idempotent(self):
        result = migrate(self.root)
        self.assertIn('Migration complete', result)
        self.assertTrue((self.root / 'java_code/database/mdip.backup.sqlite').is_file())
        with contextlib.closing(sqlite3.connect(self.dbpath)) as conn:
            cols={r[1] for r in conn.execute('PRAGMA table_info(descriptors)')}
            self.assertIn('source_sha256', cols)
            self.assertIn('source_mtime_ms', cols)
            self.assertEqual(conn.execute('SELECT COUNT(*) FROM images').fetchone()[0], 1)
        self.assertIn('Already migrated', migrate(self.root))

    def test_qa_catches_modified_image(self):
        migrate(self.root)
        with contextlib.closing(sqlite3.connect(self.dbpath)) as conn:
            conn.execute('UPDATE descriptors SET source_sha256=? WHERE image_id=1',
                         (hashlib.sha256(self.imgpath.read_bytes()).hexdigest(),))
            conn.commit()
        with contextlib.redirect_stdout(io.StringIO()):
            report=Audit(self.root).run()
        self.assertIn('PASS', [r['status'] for r in report.results if r['test']=='Descriptor staleness check'])
        Image.new('RGB', (16,16), (60,70,130)).save(self.imgpath)
        with contextlib.redirect_stdout(io.StringIO()):
            report=Audit(self.root).run()
        self.assertIn('FAIL', [r['status'] for r in report.results if r['test']=='Descriptor staleness check'])


if __name__ == '__main__': unittest.main()
