"""Regression checks for Windows resource handling, Unicode and scan scope."""
import argparse
import io
from contextlib import closing, redirect_stdout
import os
from pathlib import Path
import shutil
import sqlite3
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch
PY = Path(__file__).resolve().parents[1]
ROOT = PY.parent
sys.path[:0] = [str(PY), str(PY / 'attack')]
import compare_attacks
import java_runner
import mdip_paths
import run_final_validation as validation
import validate_submission

class WindowsCompatibility(unittest.TestCase):
    def test_registration_closes_connection_after_commit_and_error(self):
        with tempfile.TemporaryDirectory() as tmp:
            folder = Path(tmp); db = folder / 'db.sqlite'
            source, reference, model = (folder / name for name in ('s.png', 'r.png', 'm.pt'))
            for p in (source, reference, model): p.write_bytes(b'fixture')
            with closing(sqlite3.connect(db)) as con, con:
                con.execute('CREATE TABLE images(id INTEGER PRIMARY KEY)')
            args = argparse.Namespace(reference=reference, model=model, epsilon=8, steps=10, seed=42)
            row = dict.fromkeys(compare_attacks.FIELDS, '')
            row.update(method='ifgsm', status='PROCESSING_ERROR', source_label='dog', target_label='cat', comparison_id='fixture', error='test', wall_time_ms=10)
            actual_connect = sqlite3.connect; connections = []
            def tracked(*a, **kw):
                conn = actual_connect(*a, **kw); connections.append(conn); return conn
            with patch.object(compare_attacks.sqlite3, 'connect', side_effect=tracked):
                compare_attacks.register(db, [row], args, source)
                with self.assertRaises(KeyError): compare_attacks.register(db, [row, {}], args, source)
            for conn in connections:
                with self.assertRaises(sqlite3.ProgrammingError): conn.execute('SELECT 1')
            with closing(actual_connect(db)) as conn:
                self.assertEqual(conn.execute('SELECT COUNT(*) FROM attack_attempts').fetchone()[0], 1)
            db.unlink()

    def test_read_only_provenance_closes_connection(self):
        with tempfile.TemporaryDirectory() as tmp:
            db = Path(tmp) / 'référence #.sqlite'
            with closing(sqlite3.connect(db)) as conn, conn:
                conn.execute('CREATE TABLE images(id INTEGER PRIMARY KEY)')
            actual_connect = sqlite3.connect; opened = []
            def tracked(*a, **kw):
                conn = actual_connect(*a, **kw); opened.append(conn); return conn
            with patch.object(validate_submission.sqlite3, 'connect', side_effect=tracked):
                self.assertEqual(validate_submission.provenance(db), {})
            self.assertEqual(len(opened), 1)
            with self.assertRaises(sqlite3.ProgrammingError): opened[0].execute('SELECT 1')
            db.unlink()

    def test_scan_ignores_installed_dependencies_but_detects_project_path(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp); java, py = root / 'java_code', root / 'python_code'
            java.mkdir(); py.mkdir()
            vendor = py / '.venv/Lib/site-packages/vendor.py'; vendor.parent.mkdir(parents=True)
            absolute = 'C:' + '/' + 'Users' + '/example/project'
            vendor.write_text(repr(absolute), encoding='utf-8')
            own = py / 'app.py'; own.write_text('pass', encoding='utf-8')
            build = java / 'target/classes'; build.mkdir(parents=True)
            (build / 'Demo.class').write_bytes(b'class')
            (root / 'images').mkdir(); (java / 'database').mkdir(); (java / 'results').mkdir(); (py / 'results').mkdir()
            with patch.multiple(validation, REPO=root, JAVA_CODE=java, PY=py), redirect_stdout(io.StringIO()):
                v = validation.Validation('software'); validation.portable_source_paths(v)
                self.assertEqual(v.items[-1]['status'], 'PASS')
                own.write_text(repr(absolute), encoding='utf-8'); validation.portable_source_paths(v)
                self.assertEqual(v.items[-1]['status'], 'FAIL'); self.assertIn('app.py', v.items[-1]['detail'])
                self.assertNotIn('vendor.py', v.items[-1]['detail'])
                installed = validation.Validation('clean-release'); validation.clean_release(installed)
                self.assertTrue(all(item['status'] == 'PASS' for item in installed.items))
                package = validation.Validation('package'); validation.clean_release(package, strict_package=True)
                self.assertEqual(package.items[-1]['status'], 'FAIL')
            self.assertEqual(set(validation.generated_artifacts(root)), {str(Path('python_code/.venv')), str(Path('java_code/target'))})

    def test_fallback_python_is_actual_interpreter(self):
        with tempfile.TemporaryDirectory() as tmp, patch.dict(os.environ, {}, clear=True):
            self.assertEqual(mdip_paths.venv_python(Path(tmp)), sys.executable)

    @unittest.skipUnless(shutil.which('java') and shutil.which('javac'), 'JDK unavailable')
    def test_unicode_transport_in_legacy_java_charset(self):
        from PIL import Image
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp); (root / 'java_code').mkdir(); (root / 'java_code/pom.xml').touch()
            build = root / 'classes'; names = ('MDIPPaths', 'MDIPRuns', 'MDIPJava', 'MDIPUnicodeLauncher')
            subprocess.run(['javac', '-encoding', 'UTF-8', '--release', '17', '-d', str(build), *[str(ROOT / 'java_code/src' / (name + '.java')) for name in names]], check=True, capture_output=True)
            folder = root / 'dossier with spaces' / 'صور é'; folder.mkdir(parents=True)
            path = folder / 'chien été.png'; Image.new('RGB', (32, 32), (90, 140, 30)).save(path)
            cmd = java_runner.direct_command(shutil.which('java'), str(build), 'MDIPJava', path)
            self.assertTrue(all(t.isascii() for t in cmd[5:])); cmd.insert(1, '-Dfile.encoding=windows-1252')
            result = subprocess.run(cmd, cwd=root, capture_output=True, encoding='utf-8')
            self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
            run = Path(next(line[9:] for line in result.stdout.splitlines() if line.startswith('RUN_DIR: ')))
            self.assertTrue((run / 'gaussian_k3_s0.70.png').is_file()); self.assertIn('COMPLETE', (run / 'run_manifest.json').read_text(encoding='utf-8'))
