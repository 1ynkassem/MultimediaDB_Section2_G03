import sys as _s
from pathlib import Path as _P
_PY = _P(__file__).resolve().parents[1]
_s.path[:0] = [str(_PY), str(_PY / 'evaluation'), str(_PY / 'tools')]
import csv
from pathlib import Path
import unittest

class GUIMatrixTests(unittest.TestCase):
    def test_critical_stages_covered(self):
        f=Path(__file__).resolve().parents[2]/'java_code/docs/GUI_ACCEPTANCE.csv'
        self.assertTrue(f.is_file())
        with f.open(encoding='utf-8-sig',newline='') as fp:rows=list(csv.DictReader(fp))
        self.assertEqual(len(rows),42)
        self.assertEqual(len({r['id'] for r in rows}),42)
        self.assertTrue({'Startup','Choose','Detect','Attack','Diagnose','Restore','Library','Morphology','Safety','CLI input','Export'}.issubset({r['stage'] for r in rows}))
        self.assertTrue(all(r['status'].strip().upper() in {'PENDING','PASS','FAIL','BLOCKED','SKIP'} for r in rows))

if __name__=='__main__':unittest.main()
