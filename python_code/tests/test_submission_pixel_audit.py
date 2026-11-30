"""Regression tests for unsigned RGB and exact archived-pixel checks."""
import sys
from pathlib import Path
import unittest

import numpy as np

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "evaluation"))
from audit_submission_images import evaluate_pair


class SubmissionPixelAuditTests(unittest.TestCase):
    def test_signed_delta_and_difference_map(self):
        clean = np.full((8, 8, 3), 128, dtype=np.uint8)
        poisoned = clean.copy()
        poisoned[0, 0] = [124, 132, 128]
        stats, diff = evaluate_pair(clean, poisoned, 4)
        self.assertEqual(stats["saved_linf_pixels"], 4)
        self.assertEqual(diff[0, 0].tolist(), [40, 40, 0])
        self.assertEqual(diff.dtype, np.uint8)
        self.assertGreater(stats["psnr_db"], 40)
        self.assertGreater(stats["ssim"], 0.95)

    def test_out_of_budget_and_wrong_dtype_rejected(self):
        clean = np.full((8, 8, 3), 128, dtype=np.uint8)
        poisoned = clean.copy()
        poisoned[0, 0, 0] = 133
        with self.assertRaises(ValueError):
            evaluate_pair(clean, poisoned, 4)
        with self.assertRaises(ValueError):
            evaluate_pair(clean.astype(np.float32), poisoned, 5)

    def test_boundary_counts_distinguish_existing_and_new_values(self):
        clean = np.full((8, 8, 3), 128, dtype=np.uint8)
        clean[0, 0] = [0, 254, 1]
        poisoned = clean.copy()
        poisoned[0, 0] = [0, 255, 0]
        stats, _ = evaluate_pair(clean, poisoned, 2)
        self.assertAlmostEqual(stats["newly_zero_channel_fraction"], 1 / 192)
        self.assertAlmostEqual(stats["newly_255_channel_fraction"], 1 / 192)


if __name__ == "__main__":
    unittest.main()
