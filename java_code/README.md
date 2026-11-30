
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

For the current software-only checks, see [SOFTWARE_CLOSEOUT.md](docs/SOFTWARE_CLOSEOUT.md).
Use `python python_code/validate_submission.py --mode software-package` and
`python python_code/evaluation/audit_submission_images.py` to validate the committed
software and actual image evidence without report/video or the excluded development DB.

# MDIP — Adversarial Image Poisoning, Defensive Restoration & Multimedia Indexing

Course project for Dr. Jihad Al Akl (MDIP 2026/2027). V5 release, organised the way the doctor
requires for GitHub:

```text
MDIP/
├── java_code/      Java 17 + Swing GUI, image processing, SQLite database, CBIR, diagnosis, export
│   ├── src/            all Java sources (MDIPDesktopGUI = the application)
│   ├── tests/          Java algorithm tests (run by python_code/run_final_validation.py)
│   ├── database/       mdip.sqlite (empty, initialised schema) and the image store created at runtime
│   ├── results/        internal experiment outputs (filter runs, grids, edge maps, export manifest)
│   ├── scripts/        setup / start / validation launchers (Windows .ps1, Linux/macOS .sh)
│   ├── docs/           changelog, test results, requirement traceability, acceptance checklist
│   └── pom.xml
├── python_code/    YOLOv8 bridge, targeted attacks, evaluation, validation, tests, model weights
│   ├── bridge/         guided_attack.py (I-FGSM + targeted noise), yolo_batch.py (inference)
│   ├── attack/ defense/ detection/ evaluation/ tools/ utils/ tests/
│   ├── models/yolov8n.pt
│   ├── requirements.txt, run_final_validation.py, validate_submission.py
├── images/         ONLY the unannotated original / attacked / repaired submission images (24 images, 8 experiments)
├── report.pdf      added by the student (not generated)
└── 45sec_video.mp4 added by the student (not generated)
```

The documentation lives in `java_code/` (this file and `docs/`) so that the repository top level
contains exactly the five entries the doctor lists.

## 1. Required software

| Software | Version | Notes |
|---|---|---|
| JDK | 17 or newer | `java -version` |
| Maven | 3.8+ | downloads `sqlite-jdbc` |
| Python | 3.11 | CPU only; no GPU needed |
| Python packages | `python_code/requirements.txt` | torch 2.5.1, ultralytics 8.3.70, OpenCV, scikit-image, Pillow |

Intel Macs: torch 2.5.1 publishes no macOS x86_64 wheels; such machines need an older torch and are
**not verified**. Tested platform: Linux x86_64 (see `docs/TEST_RESULTS.md`). Windows and macOS (Apple
silicon) dependency resolution was checked with pip for the direct requirements only.

## 2. Installation and launch

The scripts work from any folder (they locate the repository through `java_code/pom.xml`).

**Windows (PowerShell)**
```powershell
powershell -ExecutionPolicy Bypass -File java_code\scripts\SETUP_WINDOWS.ps1   # venv, packages, compile, database
powershell -ExecutionPolicy Bypass -File java_code\scripts\START_GUI.ps1
```
**Linux / macOS**
```bash
bash java_code/scripts/setup_unix.sh
bash java_code/scripts/start_gui.sh
```
**IntelliJ IDEA**: open the repository, import `java_code/pom.xml` as a Maven project, run
`MDIPDesktopGUI` (working directory: the repository or `java_code/`). Set the environment variable
`MDIP_PYTHON` to `python_code/.venv/Scripts/python.exe` (Windows) or `python_code/.venv/bin/python`
if you created the virtual environment yourself.

The Java side finds Python in this order: `MDIP_PYTHON`, `python_code/.venv`, `.venv`, `python3`
(Linux/macOS), `python`. Paths with spaces and non-ASCII characters are supported (tested on Linux).

## 3. Workflow (GUI tabs 1–6)

1. **Choose file → Detect & save**: the image is validated and stored, YOLO runs, detections and
   boxes are saved, and the CBIR descriptor is generated **and verified**. A failed descriptor is
   reported as *partial ingestion* (the image is kept); retry with Library ▸ **SYNC DESCRIPTORS**.
   Confirm genuine labels in the Library before using an image.
2. **Diagnose**: FLAGGED, REVIEW, INCONCLUSIVE or NOT_FLAGGED with the full evidence and rule (§4).
3. **Attack** (authorised local experiment on an eligible clean image): type a target class, search
   the database by that label, choose a reference, set ε (1–8/255, default 4: at 8 the texture can become visible in flat areas) and iterations, confirm. The result
   shows the **outcome** (TARGETED_SUCCESS, UNINTENDED_MISCLASSIFICATION, UNSUCCESSFUL_PERTURBATION,
   INVALID_ATTACK, PROCESSING_ERROR), intended target, actual label and confidence, source confidence
   before and after, L∞, PSNR, SSIM, steps, seed, runtime and model. Every attempt (also rejected or
   failed ones) is stored in `attack_attempts`.
4. **Restore**: all eight filters are run in a new processing run, YOLO checks every candidate in the
   object region, before/after labels are shown and the selected restoration can be saved as a child
   of its actual source with its full processing history. External uploads get a *suspected*
   restoration, never an invented clean parent.
5. **Library / CBIR**: filter by status, search by text or image, preview, lineage,
   **SHOW ATTACK & FILTER LOGS** (works for every status; each section independent), and the export
   buttons (§6).

The same steps exist on the command line: `MDIPConsole` (text menu) and the classes in §8.

## 4. Decision rules (explicit)

All decisions are made in the **original object's region** (`MDIPRegionEvidence.java`, shared by the
Java classes, the Python bridge and `aggregate_recovery.py`). Labels are associated with IoU ≥ 0.30;
the **dominant** prediction is taken among detections of the same object (IoU ≥ 0.50). The confidence
threshold 0.25 is Ultralytics' default reporting floor (configurable: `-Dmdip.recoverMin`,
`-Dmdip.suppressMax`, `-Dmdip.minIou`, `-Dmdip.sameObjectIou`).

| Decision | Rule |
|---|---|
| TARGETED_SUCCESS | target ≥ 0.25 **and** source < 0.25 **and** target dominant in the region |
| UNINTENDED_MISCLASSIFICATION | another label dominates the region with ≥ 0.25 |
| UNSUCCESSFUL_PERTURBATION | source still dominant, no label ≥ 0.25 (incl. no detection), or target dominant without suppressing the source |
| INVALID_ATTACK | rejected request: bad ε/steps, same source and target, wrong reference, source not detected, saved L∞ above ε |
| PROCESSING_ERROR | the bridge failed or the process was interrupted (a stale RUNNING attempt is closed as interrupted) |
| RECOVERED | original label ≥ 0.25 **and** target < 0.25 **and** original label dominant |
| MIXED / NOT_RECOVERED | original returns but target or another label dominates / original < 0.25 |

Only TARGETED_SUCCESS attacks enter the verified recovery statistics; other attacks are processed
experimentally and reported separately.

**Anomaly diagnosis** (at least two signals). *Aligned path* (recorded parent or near-duplicate clean
reference): FLAGGED iff CBIR ≥ 0.970 and RGB MAE ≤ 16, YOLO's label in the reference region differs
from the reference label, and the reference label returns under Gaussian 3×3 or median 7×7.
*Class path*, per object region (detections ≥ 0.25, duplicates merged, max 5 regions):
signal A = CBIR semantic inconsistency (object-crop class vote against verified clean gallery photos
is reliable — ≥ 2 classes, ≥ 2 distinct photos in the winning class, score ≥ 0.35, margin ≥ 0.05 — and
differs from YOLO's label); signal B = prediction instability (the CBIR class returns in that region
after Gaussian and/or median filtering). Region verdict: A and B → FLAGGED; A only → REVIEW;
insufficient evidence → INCONCLUSIVE; reliable agreement that is stable → NOT_FLAGGED.
**Image verdict = most severe region verdict: FLAGGED > REVIEW > INCONCLUSIVE > NOT_FLAGGED**; an
image is NOT_FLAGGED only when every relevant region is verified clean; no region → INCONCLUSIVE.
Signal C (high-frequency energy) is recorded as a measurement only: no independently calibrated
threshold exists, so it never changes a verdict. The rule is printed with every diagnosis and shown
in the GUI.

**CBIR descriptor v2.** The doctor's normalized 512-bin RGB histogram (8 bins per channel, histogram
intersection) is kept. V5 adds a 17-bin edge-orientation histogram (Sobel, 8 orientations × 2
strengths + flat), stored with a `descriptor_version` and re-indexed automatically. Its weight was
chosen on the calibration partition: **0** (colour only) gave the best diagnosis (see
`docs/TEST_RESULTS.md`), so the edge part is stored but not used unless re-calibrated
(`-Dmdip.edgeWeight=w`).

## 5. Defensive processing runs

Every defensive execution creates its own run:
`java_code/results/defense/<image_<id> | file_<name>_<hash>>/<UTC time>_<id>/` with the eight filter
outputs (Gaussian 3×3/5×5 × σ 0.7/1.2, median 3/5/7, bilateral 5×5 σs 2 σc 30), Sobel/Laplacian
edge maps, thresholding, erosion, dilation, opening, closing, contour extraction and overlay,
`filter_log.csv`, `filter_runtime.csv`, `metrics.csv` (PSNR/SSIM), `contour_study.csv`
(precision/recall/F1/IoU against clean-image edges), the YOLO sweep and captioned grid
(`filter_sweep.csv`), `recovery_decision.json` and `run_manifest.json` (RUNNING → COMPLETE/FAILED).
Imported logs keep their `run_id`; importing the same run twice adds nothing; incomplete runs are
refused.

## 6. Submission image export (`images/`)

Library tab: **EXPORT ORIGINAL IMAGE**, **EXPORT ATTACKED IMAGE**, **EXPORT REPAIRED IMAGE**,
**EXPORT EXPERIMENT**, **EXPORT ALL VERIFIED EXPERIMENTS**, **OPEN SUBMISSION IMAGES FOLDER**
(command line: `MDIPImageExporter original|attacked|repaired <id>`, `experiment <poisonedId>`, `all`).

| Kind | Name | Example |
|---|---|---|
| Original | `originalObject_accuracy.png` | `dog_0.95.png` |
| Attacked | `originalObject_originalAccuracy_to_newObject_newAccuracy_model_attackAlgorithm.png` | `dog_0.95_to_cat_0.87_yolov8n_ifgsm.png` |
| Repaired | `originalObject_attackedObject_repairedObject_newAccuracy_repairAlgorithm.png` | `dog_cat_dog_0.93_median5x5.png` |

"accuracy" = the stored YOLO confidence of the relevant object, two decimals, locale independent.
Labels with spaces use `-` (`traffic-light`). Algorithm tokens: `ifgsm`, `targetednoise`;
`gaussian3x3sigma0p7`, `gaussian3x3sigma1p2`, `gaussian5x5sigma0p7`, `gaussian5x5sigma1p2`,
`median3x3`, `median5x5`, `median7x7`, `bilateral5x5`. Model token = the model file name (`yolov8n`).
Only verified experiments are exported (TARGETED_SUCCESS attacks within their ε; RECOVERED
restorations of such attacks); everything else stays internal. The stored, never-annotated pixels
are copied as PNG (JPEG originals are converted losslessly after a pixel check). An existing different
file with the same name is never overwritten: the GUI asks which image to submit; identical files are
skipped. Provenance: table `export_records` and `java_code/results/export/submission_manifest.csv`.
The submitted images come from three export cohorts made in different databases; their manifests are
archived in `java_code/docs/evidence/java_code/results/export/` (`submission_manifest.csv`,
`submission_manifest_20261130.csv`, `submission_manifest_20261130b.csv`, the last with
`attack_outcomes_20261130b.csv`). `validate_submission.py` and `audit_submission_images.py` read all of them.

**Attack step size.** I-FGSM uses the PGD-style step `alpha = min(eps, 2.5*eps/steps)` (`guided_attack.py
--alpha-factor`, default 2.5, recorded as `alpha_factor` in `attack_metadata.json`). The legacy
`alpha = eps/steps` (factor 1.0) can never move more than eps in total, so the eps-ball projection is never
active. Reports without `alpha_factor` are validated and replayed as factor 1.0.
No boxes, labels, grids or overlays ever go into `images/` (those stay in `java_code/results/`).

## 7. Experiments and evaluation

```bash
python python_code/detection/baseline_detection.py --image photo.jpg
python python_code/attack/compare_attacks.py --source dog.jpg --reference cat.jpg --source-label dog --target-label cat --register
python python_code/attack/run_comparison_batch.py --pairs pairs.csv --register        # many pairs, aggregated
python python_code/evaluation/aggregate_recovery.py                                    # Part 2 parameter study
python python_code/evaluation/evaluate_partitioned.py check-partitions --data DATA     # Part 3 evaluation
python python_code/evaluation/evaluate_partitioned.py ingest-gallery   --data DATA
python python_code/evaluation/evaluate_partitioned.py make-cases --data DATA --split calibration
python python_code/evaluation/evaluate_partitioned.py run --split calibration          # choose parameters here
python python_code/evaluation/evaluate_partitioned.py make-cases --data DATA --split test
python python_code/evaluation/evaluate_partitioned.py run --split test                 # final numbers, once
python python_code/evaluation/evaluate_partitioned.py register-originals --split test  # doctor's core rule:
python python_code/evaluation/evaluate_partitioned.py run --scenario known --split test   # originals stored
python python_code/crosstest/prepare_crosstest.py                                     # bonus: blind image set
python python_code/crosstest/analyze_crosstest.py python_code/results/crosstest/<run> # bonus: comparison table
```
Presentation material: `docs/VIDEO_AND_DEMO_SCRIPT.md` (45 s video shot list, live demo, 3-minute talk).
`DATA/gallery|calibration|test/<class>/` hold authorised photos. Empty data never produces metrics.
Outputs go to `python_code/results/` (attack comparisons, evaluation) and `java_code/results/`.

## 8. Command-line tools (Java)

`mvn -q -f java_code/pom.xml compile exec:java -Dexec.mainClass=<Class> -Dexec.args="..."`

| Class | Purpose |
|---|---|
| `MDIPDatabase init` | create / migrate every table (idempotent, backward compatible) |
| `MDIPAutoIngest ingest <img> clean <label>` | store + YOLO + verified descriptor |
| `MDIPGuidedAttack run <srcId> <target> <refId> [eps] [steps] [seed]` | authorised targeted attack |
| `MDIPJava <poisoned> [clean] [--image-id N]` | one defensive processing run (prints `RUN_DIR:`) |
| `MDIPAdaptiveRecovery preview\|commit <poisonedId>` | run + YOLO sweep + verified restoration |
| `MDIPDiagnosis diagnose <id> \| restore-external <id> commit` | anomaly diagnosis / suspected restoration |
| `MDIPAuditView <id>` | full audit of one image |
| `MDIPDescriptorStore sync \| verify \| ensure <id> \| missing \| search <img> [k]` | CBIR index |
| `MDIPLogImporter import <filter_log.csv> <id> \| show <id>` | processing history |
| `MDIPImageExporter ...` | submission images (§6) |

## 9. Validation

**Windows compatibility update:** The latest V5 patch closes SQLite connections after transactions,
uses the real running Python interpreter for integration tests, and passes Unicode file paths through
an ASCII-safe transport to the Java entry points. Existing installed environments can be updated
without reinstalling packages: apply the supplied Windows patch archive to the MDIP repository root,
then run `mvn -q -f java_code/pom.xml compile` and the software validation command below.

`software` validates an installed project (including one with user data). `clean-release` validates an
installed project with no experiment records or images; runtime-generated `.venv` and `target` are
allowed. `package` is the strict static check of a pristine distribution before installation.

```bash
python python_code/run_final_validation.py --mode software        # compile, all tests, DB checks, GUI smoke
python python_code/run_final_validation.py --mode clean-release   # installed, nothing preloaded
python python_code/run_final_validation.py --mode package         # pristine distribution, before setup
python python_code/run_final_validation.py --mode experiments     # + your experiment evidence (PENDING if absent)
python python_code/run_final_validation.py --mode submission      # + validate_submission.py --mode final
python python_code/validate_submission.py [--mode final]
```
Exit codes: 0 PASS, 1 FAIL, 2 incomplete (PENDING / NOT VERIFIED items). Interactive dialogs (file
chooser, attack confirmation, restoration save, export collision) are always NOT VERIFIED by the
scripts: test them by hand with `docs/FINAL_ACCEPTANCE_CHECKLIST.md`.

## 10. Troubleshooting

| Problem | Fix |
|---|---|
| `Cannot locate project root (java_code/pom.xml)` | start the program inside the repository |
| `Local YOLO model missing` | restore `python_code/models/yolov8n.pt` (Ultralytics release asset `yolov8n.pt`) |
| Attack ends with PROCESSING_ERROR | read the log in the result folder; check `MDIP_PYTHON` points to the venv with torch/ultralytics |
| `Descriptor check failed (outdated=…)` | Library ▸ SYNC DESCRIPTORS (re-indexes to descriptor v2) |
| Export reports COLLISION | another image already has that name; choose in the dialog or keep the existing one |
| Old v4 database | copy it to `java_code/database/mdip.sqlite`, then `python python_code/tools/migrate_v4_layout.py` |
| Intel Mac cannot install torch 2.5.1 | not supported by the pinned versions (NOT VERIFIED) |
| `Cannot locate project root` only in a folder with accents/Arabic letters (Linux/macOS) | Java needs a UTF-8 locale: `export LANG=C.UTF-8` (the .sh scripts do this when no locale is set) |

`.gitignore` excludes virtual environments, caches, build output, database backups, the runtime
image store and intermediate results; `images/.gitkeep` keeps the empty submission folder in Git.
Commit `java_code/database/mdip.sqlite` only in its empty initialised state (stored image files are
not committed).
