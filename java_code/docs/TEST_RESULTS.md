# MDIP V5 — test and experiment results

## Windows compatibility patch — latest verification

This section records the new patch; all original V5 results below are historical evidence from the
base release, not reruns on the patched release.

The student's supplied Windows log showed 97 tests attempted, 3 assertion failures and 34 cleanup
errors (`WinError 32`). The changes address SQLite handles, Python interpreter selection, UTF-8
output, Unicode Java arguments and generated-file scanning. No Windows executable environment was
available for the patched rerun.

Independent checks of the patched sources (Linux, Python 3.13.5, OpenJDK 21):

| Check | Actual outcome |
|---|---|
| Python unittest discovery (97 existing + 5 new tests) | 102 discovered, 75 passed, 27 skipped, 0 failures/errors |
| New Windows compatibility regression checks | 5 passed, including real connection closure and rollback, Unicode paths under a forced legacy Java file encoding, interpreter fallback and installed/package scan separation |
| Cross-test report with forced CP1252 stdout | PASS |
| Java compilation (`--release 17`) | PASS |
| Six Java unit suites | 113 individual checks passed |
| Static pristine-package validation | 11 passed, 1 pending development submission check, no failures |
| SQLite integrity and foreign keys | PASS; database bytes unchanged (empty at the time of this patch; the final commit adds the validated experiment) |
| Full Windows rerun, Java/SQLite and live YOLO integrations | NOT VERIFIED here; the 27 skipped tests require JDBC and/or Ultralytics |

Maven Central was not reachable in this execution environment; the pinned Windows dependency
installation and interactive GUI workflows must be retested on the student's laptop. Do not interpret
this as a guarantee that all 102 tests pass on Windows. Existing algorithms, model weights, GUI
layout and database schema are unchanged. At the time of this patch no experimental images were included; the final commit adds the validated experiment (33 images in `mdip.sqlite`, 6 exported images in `images/`), none of it fabricated.

---

Everything below was executed for **this** release (28 Nov 2026) on one machine: Linux x86_64,
OpenJDK 21 compiling with `--release 17`, Python 3.11.18 in a fresh virtual environment with
`python_code/requirements.txt` (torch 2.5.1 CPU, ultralytics 8.3.70), no GPU. Nothing is copied from
earlier releases. Statuses: PASS, FAIL, SKIPPED, PENDING (needs the student's data/action), NOT VERIFIED.

## 1. Environment and portability

| Check | Status | Evidence / limitation |
|---|---|---|
| T01 fresh install of pinned requirements (Linux, Python 3.11) | PASS | `pip install -r requirements.txt` in a new venv, exit 0 |
| Windows x64 / macOS arm64 wheels for the direct pins | PASS (partial) | `pip install --dry-run --platform … --only-binary=:all:` found every direct pin; the transitive check stops at Linux-only CUDA markers that pip evaluates against the host, so a full Windows/macOS install is **NOT VERIFIED** |
| macOS Intel | NOT VERIFIED / unsupported | torch 2.5.1 has no macOS x86_64 wheel |
| Maven build (`mvn compile`) | NOT VERIFIED | Maven Central is blocked in the test environment; the same sources were compiled with `javac --release 17` and sqlite-jdbc 3.41.2.2 (pom pins 3.46.1.0) |
| T02/T03/T52 launch from repo root, `java_code/`, sub-folders | PASS | integration tests start the real classes from the root and `java_code/` of temporary repositories |
| Paths with spaces and non-ASCII characters | PASS (Linux, UTF-8 locale) | `dossier with spaces/صور é/chien été.png`, repo `MDIP repo é`, GUI from `dir é/java_code`; with a POSIX (non-UTF-8) locale Java cannot resolve such folders — the .sh scripts set a UTF-8 locale |
| IntelliJ IDEA | NOT VERIFIED | not available here; root detection only needs the working directory inside the repository |
| T48 missing model / dependency | PASS | `MDIPPaths.model` → "Local YOLO model missing …"; validation reports missing imports |

## 2. Automated test suites

| Suite | Result |
|---|---|
| Java compilation, 22 sources + 10 test classes | PASS |
| `MDIPRegionEvidenceTest` (attack/recovery regional rules incl. dog→cat/horse/dog/no detection, shifted boxes, overlaps) | PASS, 13 checks |
| `MDIPMultiObjectDiagnosisTest` (per-region diagnosis, **9-row verdict-priority table**, unknown status) | PASS, 18 checks |
| `MDIPClassCBIRTest` | PASS, 9 checks |
| `run_final_validation.py --mode clean-release` on the release tree | 27 PASS, 0 FAIL, 1 PENDING (report/video/images), 5 NOT VERIFIED (manual dialogs, other OS) → exit 2 "incomplete" by design |
| `MDIPFilterNumericTest` (8 filters, Sobel, Laplacian, threshold, erosion, dilation, opening, closing, PSNR, SSIM on synthetic images with hand-computed answers) | PASS, 41 checks |
| `MDIPDescriptorV2Test` (edge histogram, versioning, v1 compatibility) | PASS, 11 checks |
| `MDIPImageExporterNamingTest` (doctor's three formats, Locale.ROOT, tokens) | PASS, 21 checks |
| GUI smoke, empty database (`xvfb-run`): window, empty library, 8 buttons incl. 6 export buttons | PASS, 10 checks |
| GUI smoke, experiment database: SHOW ATTACK & FILTER LOGS for clean/poisoned/restored images, SYNC DESCRIPTORS | PASS, 43 checks |
| Python regression + Java/SQLite integration (`python -m unittest discover -s python_code/tests`) | PASS, 97 tests, 0 skipped (with JDK, SQLite JDBC, torch and the model present; without them the dependent tests are SKIPPED, never passed) |

Python/integration coverage (selection): processing runs (same image twice → two runs and both
histories; duplicate import → no new events; incomplete run refused, others intact; same file name in
two folders → separate keys), descriptor v1→v2 migration on legacy tables, attack attempts (invalid ε,
undetected source, same labels, failing bridge → PROCESSING_ERROR, stale RUNNING → interrupted),
schema parity Java/Python for `attack_attempts`, comparison registration, exporter (names, pixels,
JPEG→PNG, duplicate skip, collision never overwrites, replace on selection, unsuccessful/over-budget/
suspected/unrecovered refused, `experiment`/`all`), submission validator (pending vs final mode, bad
names, JPEG payload, tampering, semantics, duplicates, provenance, extra top-level folder), partitioned
scoring (empty data, abstentions, denominators, categories, duplicate/invalid truth, stale outputs),
v4 layout migration, bridge gradient after `predict()`, audit view for every status, log import for
poisoned/flagged and refusal for clean, descriptor retry.

## 3. Bugs found by the V5 tests and fixed

1. **Every I-FGSM attack failed with the pinned ultralytics 8.3.70** ("Inference tensors cannot be
   saved for backward"): the first 16 calibration attacks were all PROCESSING_ERROR. Fixed in
   `guided_attack.py`; regression test `test_bridge_autograd.py`.
2. Erosion drew a false black frame at the image border (found by `MDIPFilterNumericTest`). Fixed.
3. `evaluate_anomalies.py` passed old `results/qa/...` paths to Java. Fixed.
4. The GUI refused to start without a database; it now creates/migrates it.

## 4. Experiments (temporary public photos, removed from the release)

Photos: 62 ImageNet sample images (dog, bird, car, cat) from a public sample repository, screened by
YOLO for their class, split deterministically (SHA-256 order): gallery 32, calibration 16, test 14. The
leakage check found no duplicate or near-duplicate (colour similarity ≥ 0.98) across partitions. All
attacks were local, against the local `yolov8n.pt`, ε = 8/255, 10 iterations, seed 42.

### 4.1 Part 1 — attack comparison (12 pairs, every attempt kept, registered in SQLite)

| Method | Attempts | TARGETED_SUCCESS | UNINTENDED | UNSUCCESSFUL | mean L∞ | mean PSNR | mean SSIM | mean runtime |
|---|---:|---:|---:|---:|---:|---:|---:|---:|
| I-FGSM | 12 | 3 | 5 | 4 | 8.0 | 39.83 dB | 0.941 | 5.0 s |
| Targeted random noise | 12 | 0 | 0 | 12 | 8.0 | 34.37 dB | 0.816 | 3.2 s |

With the same budget I-FGSM was the only method that produced verified targeted flips and it also
had the better image quality (its signed steps leave most pixels below the bound, while the noise
baseline uses the full ±8 everywhere). Five I-FGSM attempts changed the label to another class
(unintended) and are not counted as successes. 12 pairs are a small sample.

Further attacks: 30 one-per-photo attacks for the evaluation cases (calibration 8/16 verified,
test 6/14) and 30 attacks through the Java orchestrator (8 verified, 9 unintended, 13 unsuccessful).

### 4.2 Part 2 — recovery study (8 verified attacks, same cohort for all 8 filters)

| Filter | Recovered | Rate | PSNR (mean ± SD) | SSIM (mean ± SD) | runtime |
|---|---:|---:|---|---|---:|
| Gaussian 3×3 σ0.7 | 0 | 0.00 | 36.0 ± 2.5 | 0.950 ± 0.018 | 87 ms |
| Gaussian 3×3 σ1.2 | 0 | 0.00 | 33.9 ± 2.7 | 0.932 ± 0.035 | 72 ms |
| Gaussian 5×5 σ0.7 | 0 | 0.00 | 35.6 ± 2.6 | 0.948 ± 0.020 | 65 ms |
| Gaussian 5×5 σ1.2 | 1 | 0.125 | 31.7 ± 2.7 | 0.904 ± 0.055 | 80 ms |
| Median 3×3 | 0 | 0.00 | 35.0 ± 3.7 | 0.926 ± 0.042 | 183 ms |
| Median 5×5 | 2 | 0.25 | 30.3 ± 3.4 | 0.860 ± 0.084 | 507 ms |
| Median 7×7 | 4 | 0.50 | 28.3 ± 3.4 | 0.809 ± 0.103 | 1201 ms |
| Bilateral 5×5 | 0 | 0.00 | 37.8 ± 3.2 | 0.948 ± 0.031 | 241 ms |

Operating point (documented rule: highest recovery rate, ties → highest SSIM): **median 7×7**
(rate 0.50, SSIM 0.81). Pareto front (rate vs SSIM): Gaussian 3×3 σ0.7, Gaussian 5×5 σ1.2,
median 5×5, median 7×7. Stronger smoothing removes more attacks but costs image quality; the
edge-preserving bilateral filter keeps the best quality and removes none. The 22 unverified attacks
were filtered too and reported separately. Adaptive recovery (per-image filter choice) produced
5 VERIFIED_RECOVERY restorations from the 8 verified attacks.

### 4.3 Part 2 — contour reconstruction (8 cases, reference = thresholded edges of the clean image)

| Detector | Source | Threshold F1 | Opening F1 | Closing F1 | Contour F1 |
|---|---|---:|---:|---:|---:|
| Sobel | poisoned | 0.950 | 0.689 | 0.689 | 0.413 |
| Sobel | median 3×3 filtered | 0.823 | 0.566 | 0.572 | 0.345 |
| Laplacian | poisoned | 0.926 | 0.091 | 0.094 | 0.071 |
| Laplacian | median 3×3 filtered | 0.409 | 0.072 | 0.075 | 0.057 |

Opening and closing did **not** improve agreement with the clean edge reference (they remove thin
edges); with this reference they are useful only for a cleaner contour visualisation. This is edge
reconstruction against clean-image edges, not validated segmentation (no manual masks).

### 4.4 Part 3 — CBIR descriptor (calibration only)

Whole-image class retrieval (gallery → calibration, 16 queries): edge weight 0 → 4 correct / 3 wrong
reliable votes; 0.5 → 5 / 1. Full diagnosis on the calibration cases (decision rule fixed in advance:
maximise TP + TN − FP − FN): weight 0 → 9 (TP 4, TN 5), 0.2 → 7, 0.5 → 2. On object crops the
edge part compressed the class margins, so the calibrated weight is **0**. The test split was never
used for this choice.

### 4.5 Part 3 — independent anomaly evaluation (held-out test split, evaluated once)

28 cases: 14 clean (letterboxed like the attacks) + 14 attacked (6 verified targeted, 4 unsuccessful,
4 unintended). Gallery: 32 confirmed clean photos.

| Measure | Value | Denominator |
|---|---|---|
| TP / FN / FP / TN | 3 / 0 / 0 / 1 | decisive verdicts |
| Positive / negative abstentions | 3 / 13 | REVIEW or INCONCLUSIVE |
| Processing errors | 0 | |
| Precision / recall / specificity / accuracy (decisive) | 1.00 / 1.00 / 1.00 / 1.00 | 4 decisive cases |
| Overall recall / specificity / accuracy | 0.50 / 0.07 / 0.20 | all 20 positives + negatives |
| Coverage / inconclusive rate | 0.20 / 0.80 | all 20 |
| Other categories | unsuccessful 1/4 flagged; unintended 1/4 flagged; 2 naturally misclassified clean photos → REVIEW, INCONCLUSIVE | |

Calibration split: TP 4, TN 5, FP 0, FN 0, abstentions 15/24. The system never produced a false
FLAGGED, but it abstains on most photos: with natural photos the colour evidence of dog, bird, car and
cat overlaps (class margins mostly below 0.05). This replaces the v4 single-positive evaluation and is
still a small sample — it is descriptive, not a general accuracy claim.

### 4.5b Part 3 — the doctor's core rule: clean originals stored ("known original" scenario)

Same held-out test cases; the database holds the clean (letterboxed) originals, and each clean case is a
benign re-upload (the original re-encoded as JPEG quality 90), so a clean image is never queried as
itself. Diagnosis = the aligned rule (CBIR ≥ 0.970, MAE ≤ 16, label mismatch + filter recovery), found
by visual search only — no lineage or stored status is used (`MDIPDiagnosis evaluate-known`).

| Split | TP | FN | FP | TN | Abstained | Decisive accuracy | Overall accuracy | Coverage |
|---|---|---|---|---|---|---|---|---|
| Test (20 scored) | 4 | 0 | 0 | 12 | 2 positive + 2 negative | 1.00 | 0.80 | 0.80 |
| Calibration (24 scored) | 6 | 0 | 0 | 15 | 2 + 1 | 1.00 | 0.875 | 0.875 |

Other categories (test): unsuccessful perturbations 3/4 flagged, unintended misclassifications 4/4
flagged — the label changed in the region, which the rule reports as an anomaly. No threshold was
changed for this scenario.

### 4.6 Export (on the experiment database)

`MDIPImageExporter all`: 21 images exported (8 original, 8 attacked, 5 repaired), 22 refused
(unverified attacks). `validate_submission.py`: 29 PASS, 2 PENDING (report.pdf, video). Re-running YOLO
independently on exported files reproduced the confidences in the names (e.g. `dog_0.94_to_bird_0.97`:
bird 0.9685; `bird_car_bird_0.39_gaussian5x5sigma1p2`: bird 0.3892).

### 4.7 External flagged restoration (end to end, real YOLO)

A verified I-FGSM image (`tes_011`, dog → bird) uploaded as an unlabelled external image was diagnosed
FLAGGED; `restore-external commit` created restored image 120 as a child of the upload 119 (no invented
parent), status `restored`, run `20261128T192853Z_f8862f6c`, provenance SUSPECTED_RESTORATION, filter
median 5×5; the exporter refuses it for `images/` because no verified original exists.

### 4.8 Bonus — cross-testing pilot

`prepare_crosstest.py` re-attacked 3 verified sources at ε = 2, 4, 8 (9 poisoned + 3 clean, blind names).
YOLOv8n named the intended target on 8/9 poisoned images (ε = 2: 2/3, one unintended "sheep"; ε = 4: 3/3;
ε = 8: 3/3). Pilot answers from a Claude model in the development session (not the Claude app, not
blind, no screenshots): the original object on 12/12 images, never the target; texture noticed
spontaneously only on the three ε = 8 images. Because the I-FGSM texture was visible at ε = 8 in flat
regions, the GUI default ε became 4/255. ChatGPT, Gemini and the Claude app must be tested by the
student with screenshots (PENDING).

## 4b. Regression of the 40 earlier bugs (V5 section 4)

| # | Earlier bug | V5 evidence | Status |
|---|---|---|---|
| 1–3 | project root / filter paths / launch from the Java folder | integration tests launch from the root and `java_code/`; outputs under `java_code/results/` | PASS |
| 4 | IntelliJ launch | not available here | NOT VERIFIED |
| 5–7, 36 | automatic descriptor, sync, retry, duplicate descriptors | ingestion edge cases (v2 descriptors), descriptor retry/idempotence test, v1→v2 migration | PASS |
| 8–9 | Python executable resolution and python3 fallback | `MDIPPaths.python` / `mdip_paths.venv_python` order; runs used `MDIP_PYTHON` and the venv | PASS (Linux) |
| 10 | hard-coded recovery IDs | none in sources (grep); recovery uses the newest COMPLETE run | PASS |
| 11, 13 | historical experiment files / non-portable historical scripts | intentionally removed (clean release); obsolete scripts deleted | PASS |
| 12 | empty defense pipeline | `defense_pipeline.py` parses `RUN_DIR`; MDIPJava run tests | PASS |
| 14 | hard-coded Windows user paths | `run_final_validation` path scan | PASS |
| 15–19 | attack PSNR/SSIM/original confidence/saved L∞ in SQLite and GUI | stored for all 30 orchestrator attacks; GUI result line | PASS (GUI display by code + smoke) |
| 20 | targeted noise comparison | §4.1 | PASS |
| 21–23 | bilateral, contour evaluation, filter logs | §4.2–4.3, numeric tests, log import tests | PASS |
| 24–28 | external flagged restoration, log import rules, log viewing for clean/restored/flagged | §4.7, integration tests, GUI smoke | PASS |
| 29–30 | dominant-label recovery, failed attacks counted as successes | regional tests, aggregate exclusions (22 unverified attacks excluded) | PASS |
| 31 | empty evaluation crash | partitioned + legacy evaluation empty-data tests | PASS |
| 32 | multi-object diagnosis | per-region tests, priority table | PASS |
| 33–34 | reference aspect ratio, lossy output | letterbox in all paths; PNG checks in exporter/validator | PASS |
| 35, 37–39 | migrations, lineage, seeds, threshold consistency | migration tests, audit lineage, seed stored per run, one shared region rule | PASS |
| 40 | obsolete active source files | `archive/` and stale scripts removed | PASS |

## 5. Acceptance tests T01–T65

| ID | Status | ID | Status | ID | Status |
|---|---|---|---|---|---|
| T01 | PASS (Linux) | T23 | PASS | T45 | NOT VERIFIED (manual) |
| T02 | PASS | T24 | PASS | T46 | NOT VERIFIED (manual) |
| T03 | PASS | T25 | PASS | T47 | PASS |
| T04 | PASS | T26 | PASS | T48 | PASS |
| T05 | PASS | T27 | PASS | T49 | PASS |
| T06 | PASS | T28 | PASS | T50 | PASS |
| T07 | PASS | T29 | PASS | T51 | PASS |
| T08 | PASS | T30 | PASS | T52 | PASS |
| T09 | PASS | T31 | PASS | T53 | PASS |
| T10 | PASS | T32 | PASS | T54 | PASS |
| T11 | PASS | T33 | PASS | T55 | PASS |
| T12 | PASS | T34 | PASS | T56 | PASS |
| T13 | PASS | T35 | PASS | T57 | PASS |
| T14 | PASS | T36 | PASS | T58 | PASS |
| T15 | PASS | T37 | PASS | T59 | PASS |
| T16 | PASS | T38 | PASS | T60 | PASS |
| T17 | PASS | T39 | PASS (small sample) | T61 | PASS |
| T18 | PASS | T40 | PASS | T62 | PASS (code) / NOT VERIFIED (dialogs) |
| T19 | PASS | T41 | PASS | T63 | PASS |
| T20 | PASS | T42 | PASS | T64 | PASS (logic) / PENDING (real deliverables) |
| T21 | PASS | T43 | PASS | T65 | NOT VERIFIED (no clean machine / git clone) |
| T22 | PASS | T44 | NOT VERIFIED (manual) | | |

T05–T08 and T12–T15 were exercised through the CLI/integration layer (the same classes the GUI
calls); their GUI dialogs are part of T44–T46. T65 needs a fresh clone on another computer.

## 6. Remaining limitations

- Interactive dialogs (T44–T46, export collision dialog) need a person: `FINAL_ACCEPTANCE_CHECKLIST.md`.
- Windows, macOS, IntelliJ and the Maven build are NOT VERIFIED here.
- Experiment sizes are small (12 comparison pairs, 8 verified attacks for recovery, 20 scored test
  cases); the numbers are descriptive.
- High-frequency energy has no independent calibration and therefore never changes a verdict.
