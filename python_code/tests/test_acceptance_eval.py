"""Offline acceptance-harness tests. No YOLO model, no live MDIP DB writes."""
import sys as _s
from pathlib import Path as _P
_PY = _P(__file__).resolve().parents[1]
_s.path[:0] = [str(_PY), str(_PY / 'evaluation'), str(_PY / 'tools')]
from pathlib import Path
import csv
import hashlib
import tempfile
import unittest
from evaluate_holdout import all_metrics, output_files, scan_data, find_model


def row(label,pred,accepted=True,error='',duplicate=False):
    return {'true_label':label, 'supported_class':label in {'bird','dog'},
            'predicted_label':pred,'accepted':accepted,
            'correct_accepted':accepted and label==pred,
            'outcome':'ERROR' if error else 'CORRECT' if accepted and label==pred else 'WRONG' if accepted else 'ABSTAIN',
            'duplicate_sha256':duplicate,'error':error,
            'file':f'fake_{label}.png', 'confidence':0.9 if accepted else 0.2,'sha256':'abc'}

class EvaluatorTests(unittest.TestCase):
    def test_correct_wrong_abstain_are_distinct(self):
        rows=[row('bird','bird'),row('bird','dog'),row('dog','bird',False)]
        m=all_metrics(rows, {'bird','dog'}, min_count=1, min_classes=2)
        self.assertEqual(m['correct_accepted_supported'],1)
        self.assertEqual(m['wrong_accepted_supported'],1)
        self.assertEqual(m['abstained_supported'],1)
        self.assertEqual(m['supported_accuracy_all'],round(1/3,5))
    def test_unsupported_ground_truth_excluded(self):
        rows=[row('lion','bear'),row('bird','bird')]
        m=all_metrics(rows, {'bird','dog'}, min_count=1, min_classes=1)
        self.assertEqual(m['unsupported_labeled_images'],1)
        self.assertEqual(m['supported_accuracy_all'],1.0)
    def test_minimum_sample_size_enforced(self):
        m=all_metrics([row('bird','bird')], {'bird','dog'}, min_count=10,min_classes=6)
        self.assertEqual(m['verdict'],'INSUFFICIENT_DATA')
    def test_duplicate_causes_review(self):
        m=all_metrics([row('bird','bird',duplicate=True)], {'bird','dog'},min_count=1,min_classes=1)
        self.assertEqual(m['verdict'],'NEEDS_REVIEW')
    def test_results_have_confusion_matrix(self):
        rows=[row('bird','dog'),row('dog','dog')]
        m=all_metrics(rows, {'bird','dog'},1,2)
        with tempfile.TemporaryDirectory() as td:
            out=Path(td)
            output_files(out,rows,m,{'model':'test'})
            self.assertTrue((out/'per_image.csv').is_file())
            self.assertTrue((out/'confusion_matrix.csv').is_file())
            self.assertIn('INSUFFICIENT_DATA' if False else 'READY_FOR_HUMAN_REVIEW',(out/'holdout_report.md').read_text())
    def test_scan_does_not_count_placeholder_text(self):
        with tempfile.TemporaryDirectory() as td:
            p=Path(td)/'bird';p.mkdir()
            (p/'README.txt').write_text('This is not a photo')
            with self.assertRaises(ValueError): scan_data(Path(td))
    def test_unknown_model_is_error_not_download(self):
        with self.assertRaises(FileNotFoundError):find_model('definitely_missing_model_weights_aa.pt')

if __name__=='__main__':unittest.main()
