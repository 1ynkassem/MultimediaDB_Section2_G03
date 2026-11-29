"""Regression (V5): the I-FGSM gradient pass must work after model.predict() with the pinned ultralytics.

ultralytics 8.3.x caches the Detect-head anchors as inference tensors during predict(); a later gradient
forward then failed with "Inference tensors cannot be saved for backward" and every attack became a
PROCESSING_ERROR. Skipped (not passed) when torch/ultralytics or the local model are unavailable.
"""
import importlib.util
import sys
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
MODEL = ROOT / "python_code/models/yolov8n.pt"
HAVE = all(importlib.util.find_spec(m) for m in ("torch", "ultralytics", "numpy", "PIL")) and MODEL.is_file()


@unittest.skipUnless(HAVE, "torch/ultralytics or python_code/models/yolov8n.pt unavailable")
class BridgeAutogradTests(unittest.TestCase):
    def test_gradient_after_predict(self):
        import numpy as np
        import torch
        from PIL import Image
        from ultralytics import YOLO
        sys.path.insert(0, str(ROOT / "python_code/bridge"))
        import guided_attack as ga
        import tempfile
        model = YOLO(str(MODEL))
        with tempfile.TemporaryDirectory() as td:
            img = Path(td) / "x.png"
            Image.fromarray(np.full((640, 640, 3), 114, np.uint8)).save(img)
            ga.detections(model, img)                    # predict() first: builds inference-mode anchors
            x = ga.tensor(np.full((640, 640, 3), 114, np.uint8)).requires_grad_(True)
            out = ga.raw_output(model, x)
            out[0, 4:, :].max().backward()
        self.assertIsNotNone(x.grad)
        self.assertTrue(torch.isfinite(x.grad).all())


if __name__ == "__main__":
    unittest.main()
