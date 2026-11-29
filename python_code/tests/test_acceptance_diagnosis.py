import sys as _s
from pathlib import Path as _P
_PY = _P(__file__).resolve().parents[1]
_s.path[:0] = [str(_PY), str(_PY / 'evaluation'), str(_PY / 'tools')]
import unittest
from evaluate_saved_diagnoses import score

class DiagnosesTests(unittest.TestCase):
    def test_undecided_not_treated_as_negative(self):
        rows=[{'status':'poisoned','verdict':'FLAGGED'}, {'status':'poisoned','verdict':'REVIEW'},
              {'status':'clean','verdict':'NOT_FLAGGED'}, {'status':'clean','verdict':'INCONCLUSIVE'}]
        metrics=score(rows)
        self.assertEqual(metrics['counts']['TP'],1)
        self.assertEqual(metrics['counts']['TN'],1)
        self.assertEqual(metrics['abstentions'],2)
        self.assertEqual(metrics['sensitivity_decisive'],1.)
        self.assertEqual(metrics['specificity_decisive'],1.)
    def test_wrong_decisive_votes_count_as_fp_fn(self):
        rows=[{'status':'poisoned','verdict':'NOT_FLAGGED'}, {'status':'clean','verdict':'FLAGGED'}]
        metrics=score(rows)
        self.assertEqual(metrics['counts']['FN'],1)
        self.assertEqual(metrics['counts']['FP'],1)
        self.assertEqual(metrics['precision_flagged'],0)

if __name__=='__main__':unittest.main()
