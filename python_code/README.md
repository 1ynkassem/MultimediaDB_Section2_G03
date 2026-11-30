
## Final submission packaging - Group 03

The pretrained YOLOv8n weights and full image dataset
are intentionally excluded according to the instructor's
submission requirements.

The setup scripts obtain YOLOv8n separately and initialize
a new SQLite database. Internet access is required for
first-time installation.

The 24 unannotated submission images (8 experiments: original / attacked / repaired) are in images/.
Archived experimental evidence is in java_code/docs/evidence/.
These results were generated using the original populated
development database and are not new test results from
the empty submission database.

# python_code — YOLOv8, attacks, evaluation and validation

Main documentation: `../java_code/README.md`. This folder holds the Python half of MDIP.

| Folder / file | Content |
|---|---|
| `bridge/guided_attack.py` | targeted I-FGSM and targeted random-noise baseline (called by Java and by the comparison) |
| `bridge/yolo_batch.py` | YOLOv8 inference used by the Java ingestion, sweep and diagnosis |
| `attack/compare_attacks.py`, `attack/run_comparison_batch.py` | method comparison (one pair / many pairs), `--register` into SQLite |
| `defense/defense_pipeline.py` | portable launcher for one Java defensive run (+ optional YOLO sweep) |
| `detection/baseline_detection.py` | baseline detection of a clean photo |
| `evaluation/aggregate_recovery.py` | Part 2 parameter study |
| `evaluation/evaluate_partitioned.py` | Part 3 independent evaluation (gallery / calibration / test; `--scenario known` = clean originals stored) |
| `crosstest/prepare_crosstest.py`, `crosstest/analyze_crosstest.py` | bonus: blind image set for ChatGPT / Claude / Gemini and the comparison table |
| `evaluation/evaluate_anomalies.py`, `evaluate_holdout.py`, `evaluate_saved_diagnoses.py` | earlier evaluation tools (kept) |
| `tools/` | backup, descriptor migration, v4 layout migration, QA audit, GUI checklist tools, Commons downloader |
| `tests/` | Python regression and Java/SQLite integration tests |
| `models/yolov8n.pt` | local detector (6.3 MB, no Git LFS needed) |
| `mdip_paths.py`, `java_runner.py` | repository layout and Java launcher shared by the scripts |
| `run_final_validation.py`, `validate_submission.py` | validation entry points |
| `requirements.txt` | pinned CPU environment (Python 3.11) |

Run every script from any folder; paths are resolved from the repository (`java_code/pom.xml`).
