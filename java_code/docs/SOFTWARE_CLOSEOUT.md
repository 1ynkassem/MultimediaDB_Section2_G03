# Software-only submission closeout

Scope: source code, exported PNGs, reproducibility, database/CBIR, restoration and
validation. Report, presentation, video and oral demo are excluded from this
software-only check. The development SQLite DB, source/reference dataset and model
weights are intentionally not tracked. Setup initializes a new DB and downloads YOLOv8n.

## What is directly verified from committed PNGs

All 24 files (8 experiments) match their archived export manifest SHA-256 and decode as
8-bit RGB PNG. The difference maps (x10) in `evidence/submission_image_audit/` were
reconstructed from the actual clean/poisoned pairs, not produced by a new attack.
`audit_submission_images.py` reproduces:

| Experiment | Cohort | eps | L-inf | PSNR (dB) | SSIM | Steps | alpha factor | Repair (confidence) |
|---|---|---|---|---|---|---|---|---|
| bear -> dog | 29 Nov | 5 | 5 | 44.06 | 0.9778 | archived | 1.0 | median 5x5 (bear 0.85) |
| dog -> cat | 29 Nov | 4 | 4 | 45.18 | 0.9815 | archived | 1.0 | median 5x5 (dog 0.59) |
| dog -> bird | 30 Nov | 8 | 8 | 44.00 | 0.9883 | 100 | 1.0 | median 5x5 (dog 0.82) |
| giraffe -> cat | 30 Nov | 8 | 8 | 44.55 | 0.9787 | 100 | 1.0 | median 7x7 (giraffe 0.77) |
| zebra -> cat | 30 Nov | 8 | 8 | 42.47 | 0.9795 | 100 | 1.0 | bilateral 5x5 (zebra 0.92) |
| car -> bird | 30 Nov (b) | 8 | 8 | 39.84 | 0.9226 | 10 | 1.0 | median 7x7 (car 0.49) |
| cat -> teddy bear | 30 Nov (b) | 8 | 8 | 42.72 | 0.9769 | 22 | 1.0 | gaussian 5x5 s1.2 (cat 0.93) |
| person -> umbrella | 30 Nov (b) | 8 | 8 | 40.32 | 0.9593 | 100 | 2.5 | gaussian 5x5 s1.2 (person 0.92) |

The original 30 Nov cohort's attack parameters were recovered from the
development SQLite database on 1 December 2026 and matched to the original
submitted image SHA-256 hashes. All three experiments used seed 42,
100 iterations, epsilon 8/255 and alpha factor 1.0.
The original attack and restoration evidence is archived alongside
`evidence/java_code/results/export/attack_outcomes_20261130.csv`.
All eight submitted experiments now have archived attack parameters.
The updated numerical audit passed for all 24 exported PNGs.
No attacks were repeated and no submitted images were replaced. Cohort (b) attack parameters, filter sweeps and comparison grids are in
`evidence/java_code/results/export/attack_outcomes_20261130b.csv`, `evidence/java_code/results/defense/`
and `evidence/java_code/results/guided_attack/`. Failed cohort (b) attempts (1 unintended
misclassification, 6 unsuccessful person -> umbrella perturbations) stay in the development DB.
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
* 29 Nov cohort: 2/2 selected verified attacks restored by median 5x5 (SSIM 0.938334).
* 30 Nov cohort: 3/3 verified recoveries (median 7x7, bilateral 5x5, median 5x5); original restoration evidence archived.
* 30 Nov (b) cohort: 3/3 verified attacks restored (median 7x7, gaussian 5x5 s1.2 x2); 8-filter sweeps archived.
* Known-reference primary diagnosis: 1 TP, 8 TN, no abstentions.
* Unseen-image primary diagnosis: 9/9 abstentions. Not a general-purpose detector.
* Historical Windows regression: 102 tests, 0 skipped; recorded overall validation
  INCOMPLETE because 4 interactive checks were not verified (+ optional other OS).
* Contour processing is implemented, but ground-truth silhouette recovery is not proven.
* Commercial-model cross-testing done for ChatGPT and Claude (6 blind images: 2 clean, 2 at eps 2, 2 at eps 8):
  neither model was fooled (12/12 correct) while YOLOv8n was fooled 4/4; Gemini not tested. Screenshots,
  answers, table and interpretation: `evidence/crosstest/20261201T124334Z/CROSSTEST_RESULTS.md`.

The earlier TEST_RESULTS.md and REQUIREMENTS_COMPLIANCE.md contain historical cohorts.
The original development archive is preserved; do not relabel historical evidence as a new
run on this commit. Run the new automated checks and complete the human GUI checklist
before asserting final acceptance.
