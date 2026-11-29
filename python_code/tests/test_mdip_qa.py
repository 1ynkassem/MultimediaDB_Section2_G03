"""Self-contained regression tests for mdip_qa.py; never touches your real database."""
from __future__ import annotations
import contextlib, io, sqlite3, struct, sys, tempfile, unittest
from pathlib import Path
from PIL import Image
from mdip_qa import Audit

class QATest(unittest.TestCase):
    def setUp(self):
        self.tmp=tempfile.TemporaryDirectory();self.root=Path(self.tmp.name)
        (self.root/'java_code').mkdir();(self.root/'java_code'/'pom.xml').write_text('<project/>')
        (self.root/'java_code/database/images').mkdir(parents=True)
        Image.new('RGB',(16,16),(40,70,90)).save(self.root/'java_code/database/images/1.png')
        Image.new('RGB',(16,16),(44,70,90)).save(self.root/'java_code/database/images/2.png')
        Image.new('RGB',(16,16),(40,70,90)).save(self.root/'java_code/database/images/3.png')
        self.db=self.root/'java_code/database/mdip.sqlite'
        with contextlib.closing(sqlite3.connect(self.db)) as c:
            c.executescript('''
                CREATE TABLE images(id INTEGER PRIMARY KEY, file_path TEXT NOT NULL, status TEXT NOT NULL,
                                    known_label TEXT, parent_id INTEGER REFERENCES images(id));
                CREATE TABLE detections(image_id INTEGER REFERENCES images(id), label TEXT, confidence REAL,
                                        x1 REAL,y1 REAL,x2 REAL,y2 REAL);
                CREATE TABLE descriptors(image_id INTEGER REFERENCES images(id),bins BLOB,width INT,height INT);
                CREATE TABLE diagnoses(image_id INTEGER, reference_image_id INTEGER, verdict TEXT);
                CREATE TABLE attacks(image_id INTEGER,target_label TEXT,epsilon REAL,reference_image_id INTEGER,
                                     attack_type TEXT,created_at TEXT,seed INTEGER);
                CREATE TABLE filter_log(id INTEGER PRIMARY KEY, image_id INTEGER);
                CREATE TABLE gui_auto_label_audit(image_id INTEGER, human_confirmed INTEGER);
            ''')
            c.executemany('INSERT INTO images VALUES(?,?,?,?,?)',[(1,'java_code/database/images/1.png','clean','zebra',None),
                                     (2,'java_code/database/images/2.png','poisoned','zebra',1),
                                     (3,'java_code/database/images/3.png','restored','zebra',2)])
            c.executemany('INSERT INTO detections VALUES(?,?,?,?,?,?,?)',[(1,'zebra',.9,0,0,15,15),
                                      (2,'cat',.85,0,0,15,15),(3,'zebra',.88,0,0,15,15)])
            norm=[0.0]*512; norm[((40>>5)*8+(70>>5))*8+(90>>5)]=1.0
            blob=struct.pack('>512d',*norm)
            c.executemany('INSERT INTO descriptors VALUES(?,?,?,?)',[(1,blob,16,16),(2,blob,16,16),(3,blob,16,16)])
            c.execute('INSERT INTO diagnoses VALUES(2,1,\'FLAGGED\')')
            c.execute('INSERT INTO attacks VALUES(2,\'cat\',8,1,\'IFGSM\',\'2026-11-08\',42)')
            c.execute('INSERT INTO filter_log VALUES(1,3)')
            c.execute('INSERT INTO gui_auto_label_audit VALUES(1,1)')
            c.commit()

    def tearDown(self): self.tmp.cleanup()

    def audit(self):
        with contextlib.redirect_stdout(io.StringIO()):
            return Audit(self.root,deep=True).run()

    def test_valid_fixture(self):
        a=self.audit()
        self.assertFalse([r for r in a.results if r['status']=='FAIL'])
        p=a.stats['paired_image_metrics'][0]
        self.assertEqual(p['linf_255'],4)
        self.assertEqual(p['image_id'],2)

    def test_detects_broken_parent(self):
        with contextlib.closing(sqlite3.connect(self.db)) as c:c.execute('UPDATE images SET parent_id=999 WHERE id=2');c.commit()
        a=self.audit()
        self.assertTrue(any(r['status']=='FAIL' and 'Lineage' in r['test'] for r in a.results))

    def test_detects_oversized_perturbation(self):
        Image.new('RGB',(16,16),(60,70,90)).save(self.root/'java_code/database/images/2.png')
        a=self.audit()
        self.assertTrue(any(r['status']=='FAIL' and 'perturbation' in r['test'] for r in a.results))

    def test_detects_bad_histogram(self):
        with contextlib.closing(sqlite3.connect(self.db)) as c:c.execute('UPDATE descriptors SET bins=? WHERE image_id=2',(b'x',));c.commit()
        a=self.audit()
        self.assertTrue(any(r['status']=='FAIL' and 'CBIR descriptor' in r['test'] for r in a.results))

if __name__=='__main__':unittest.main()
