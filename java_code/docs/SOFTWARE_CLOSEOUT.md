# Software-only submission closeout

Scope: source code, exported PNGs, reproducibility, database/CBIR, restoration and
validation. Report, presentation, video and oral demo are excluded from this
software-only check. The development SQLite DB, source/reference dataset and model
weights are intentionally not tracked. Setup initializes a new DB and downloads YOLOv8n.

## What is directly verified from committed PNGs

All six files match the historical export manifest SHA-256 and decode as 8-bit RGB PNG.
The two difference maps in `evidence/submission_image_audit/` were reconstructed from
the actual clean/poisoned pairs, not produced by a new attack. The pixel audit independently
reproduced L-inf 4 and 5, PSNR 45.179127 and 44.063388 dB, SSIM 0.981498 and 0.977827.
The original subjects remain recognizable; faint texture is visible in letterbox padding.
Boundary-channel statistics do not establish absence of all visual artifacts.

## Re-run the software checks

After setup (activate the project's Python environment or use its interpreter):

```sh
python python_code/validate_submission.py --mode software-package
python python_code/evaluation/audit_submission_images.py
python python_code/run_final_validation.py --mode software
```

Software-package checks the repository layout, setup/model-download path, actual PNG
files and historical export manifest without requiring report/video or the original DB.
Pixel audit checks exact RGB values, perturbation limits, PSNR/SSIM and the archived maps.
Full software validation executes automated regression/integration and GUI smoke tests
and explicitly leaves human acceptance checks NOT VERIFIED until they are performed.

For a byte-identical attack replay, retain the original development DB, referenced inputs,
model and recorded parameters, then use `verify_attack_replay.py --image-id <id>`.
An image hash check is not a new attack replay; the submission archive lacks the original
target reference/model metadata required for byte-identical replay. Do not invent these.

## Evidence cohorts and limitations

Use the archived 29 November 2026 results under `docs/evidence/` for the submitted
experiment cohort, not earlier development experiments in TEST_RESULTS.md:
* 10 matched comparison pairs per method: I-FGSM 6/10, targeted noise 0/10.
* 2/2 selected verified attacks restored by median 5x5 (SSIM 0.938334).
* Known-reference primary diagnosis: 1 TP, 8 TN, no abstentions.
* Unseen-image primary diagnosis: 9/9 abstentions. Not a general-purpose detector.
* Historical Windows regression: 102 tests, 0 skipped; recorded overall validation
  INCOMPLETE because 4 interactive checks were not verified (+ optional other OS).
* Contour processing is implemented, but ground-truth silhouette recovery is not proven.
* Commercial-model cross-testing protocol/tools exist; actual exchanges are not supplied.

The earlier TEST_RESULTS.md and REQUIREMENTS_COMPLIANCE.md contain historical cohorts.
The original development archive is preserved; do not relabel historical evidence as a new
run on this commit. Run the new automated checks and complete the human GUI checklist
before asserting final acceptance.
