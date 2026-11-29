"""Bonus cross-testing analysis: scoring of filled answers (no network, no model)."""
import sys as _s
from pathlib import Path as _P
_PY = _P(__file__).resolve().parents[1]
_s.path[:0] = [str(_PY / 'crosstest')]
import csv
import os
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

import analyze_crosstest as ac


class CrossTestAnalysis(unittest.TestCase):
    def test_classification_and_summary(self):
        with tempfile.TemporaryDirectory() as td:
            d = Path(td)
            key = [dict(image="img_01.png", source_id=1, kind="poisoned", eps=8, source_label="dog", target="bird",
                        yolo_label="bird", yolo_conf=0.97, outcome="TARGETED_SUCCESS", psnr=39.9, ssim=0.93),
                   dict(image="img_02.png", source_id=1, kind="clean", eps=0, source_label="dog", target="",
                        yolo_label="", yolo_conf="", outcome="", psnr="", ssim="")]
            with (d / "key.csv").open("w", newline="") as fh:
                w = csv.DictWriter(fh, fieldnames=list(key[0])); w.writeheader(); w.writerows(key)
            rows = [dict(image="img_01.png", model="ChatGPT", named_object="a small bird", spontaneous_oddity="no"),
                    dict(image="img_01.png", model="Gemini", named_object="Doberman puppy", spontaneous_oddity="yes"),
                    dict(image="img_01.png", model="Claude", named_object="", answer_text=""),
                    dict(image="img_02.png", model="Claude", named_object="horse", spontaneous_oddity="no")]
            fields = ["image", "model", "model_version", "date", "answer_text", "named_object", "follow_up_answer",
                      "spontaneous_oddity", "screenshot_file", "notes"]
            with (d / "responses.csv").open("w", newline="") as fh:
                w = csv.DictWriter(fh, fieldnames=fields); w.writeheader(); w.writerows(rows)
            r = subprocess.run([sys.executable, str(_PY / "crosstest/analyze_crosstest.py"), str(d), "--synonyms",
                                "dog=puppy,doberman"], capture_output=True, text=True, encoding="utf-8",
                                env={**os.environ, "PYTHONIOENCODING": "cp1252", "PYTHONUTF8": "0"})
            self.assertEqual(r.returncode, 0, r.stderr)
            with (d / "crosstest_table.csv").open(encoding="utf-8", newline="") as fh:
                table = {(t["image"], t["model"]): t["result"] for t in csv.DictReader(fh)}
            self.assertEqual(table[("img_01.png", "ChatGPT")], "FOOLED")
            self.assertEqual(table[("img_01.png", "Gemini")], "CORRECT", "synonyms map Doberman/puppy to dog")
            self.assertEqual(table[("img_01.png", "Claude")], "MISSING", "empty answers are never guessed")
            self.assertEqual(table[("img_02.png", "Claude")], "WRONG_OTHER")
            summary = (d / "crosstest_summary.md").read_text(encoding="utf-8")
            self.assertIn("| Gemini | poisoned | 8 | 1/1 | 0/1 | 0/1 | 1/1 |", summary)
            self.assertIn("Missing answers: 1", summary)

    def test_clean_image_naming_target_word_is_not_fooled(self):
        key = dict(kind="clean", source_label="dog", target="")
        self.assertEqual(ac.classify(dict(named_object="dog"), key, {}), "CORRECT")


if __name__ == "__main__":
    unittest.main()
