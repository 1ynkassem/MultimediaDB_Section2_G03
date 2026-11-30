# MDIP V5 — requirements traceability and grading audit

> Historical development-cohort audit. For the submitted 29 November evidence and
> current software-only checks, see [SOFTWARE_CLOSEOUT.md](SOFTWARE_CLOSEOUT.md).
> Do not combine the old cohort counts below with the final archived CSV/JSON files.

Reference: *MDIP_2026_2027_project (3).pdf* (Dr. Jihad Al Akl) plus his GitHub-structure and
image-naming instructions. **M** = mandatory (doctor), **E** = optional engineering improvement.
Evidence IDs refer to `TEST_RESULTS.md` (T-numbers, sections §).

## 1. Part 1 — attack and poisoning (25)

| Req | Type | Description | Implementation | DB table | Test / evidence | Status |
|---|---|---|---|---|---|---|
| 1.1 | M | Baseline YOLOv8 detection of the clean image (labels, confidences, boxes, multiple objects) | `MDIPAutoIngest` → `python_code/bridge/yolo_batch.py`; `detection/baseline_detection.py` | `detections`, `detection_runs` | T05, T08, ingestion edge-case tests | Compliant |
| 1.2 | M | Targeted attack toward a user-chosen class using a database reference | `MDIPGuidedAttack`, `guided_attack.py` (I-FGSM, reference guide, letterbox, seed) | `guided_attack_runs`, `attacks` | T15–T16, §4.1 | Compliant |
| 1.3 | M | Visually convincing (ε ≤ 8/255, PSNR, SSIM, L∞ on the saved PNG, ×10 difference map) | bridge metrics; Java re-checks L∞ before ingestion | `guided_attack_runs.psnr_db/ssim/saved_linf_pixels` | T19, T20 | Compliant |
| 1.4 | M | Compare two attack algorithms | `compare_attacks.py`, `run_comparison_batch.py` (targeted noise vs I-FGSM, same conditions, runtime) | `attack_attempts` (origin compare_attacks) | T21, §4.1 (12 pairs) | Compliant |
| 1.5 | M | Correct targeted-success semantics | `MDIPRegionEvidence.attack` (+ Python mirror); INVALID_ATTACK / PROCESSING_ERROR | `attack_attempts.status` | T16–T18, Java regional tests | Compliant |
| 1.6 | E | Every attempt audited (also failed/interrupted), GUI shows all metrics | `attack_attempts`, GUI result line | `attack_attempts` | attempt tests, T49 | Compliant |

## 2. Part 2 — defensive filtering and recovery (25)

| Req | Type | Description | Implementation | DB table | Test / evidence | Status |
|---|---|---|---|---|---|---|
| 2.1 | M | Gaussian and median filters with different kernels/sigmas | `MDIPJava.gaussian/median` (3×3/5×5 × σ0.7/1.2; 3/5/7) | `processing_events` | T22–T23, 41 numeric checks | Compliant |
| 2.2 | M | Bilateral (edge-preserving) filter | `MDIPJava.bilateral` 5×5 σs2 σc30 | `processing_events` | T24 | Compliant |
| 2.3 | M | Sobel / Laplacian, thresholding, morphology (opening, closing) to reconstruct contours | `MDIPJava.sobel/laplacian/threshold/erode/dilate`, `contourStudy` | run files `contour_study.csv` | T25–T28, §4.3 | Compliant (measured: morphology does not improve edge F1) |
| 2.4 | M | Re-run YOLO on restored images; recovery rate and quality per parameter set | `MDIPFilterSweep`, `MDIPAdaptiveRecovery`, `aggregate_recovery.py` | `adaptive_restoration_runs`, `restoration_provenance` | T29–T31, §4.2 | Compliant (8 verified attacks) |
| 2.5 | M | Side-by-side grids with YOLO labels/confidences | sweep grid + BEST RESTORED tile (labels from each saved image's detections) | — | §4.2 run directories | Compliant |
| 2.6 | M | Ordered filter-operation logs linked to the image | `filter_log.csv` per run, `MDIPLogImporter`, audit view | `processing_events` (run_id), `processing_runs` | T32–T36 | Compliant |
| 2.7 | E | Separate run per execution, provenance of restored images | `MDIPRuns`, manifests | `processing_runs`, `restoration_provenance` | §14 tests | Compliant |

## 3. Part 3 — database, CBIR and anomaly detection (25)

| Req | Type | Description | Implementation | DB table | Test / evidence | Status |
|---|---|---|---|---|---|---|
| 3.1 | M | SQLite store of clean/poisoned/restored images with lineage, labels, attack and filter metadata | `MDIPDatabase` (+ `migrateAll`) | `images`, `attacks`, `guided_attack_runs`, `filter_log`, … | T41–T43, T47 | Compliant |
| 3.2 | M | CBIR: normalized colour histogram, similarity search, query by image and text | `MDIPDescriptorStore`, `MDIPClassCBIR`, GUI CBIR buttons | `descriptors` (v2, versioned) | T09–T13 | Compliant |
| 3.3 | M | Automatic descriptor on every ingested/attacked/restored image | `MDIPAutoIngest.indexNewImage`, GUI `indexOrWarn` | `descriptors` | T09–T11 | Compliant |
| 3.4 | M | Automatic anomaly detection with ≥ 2 signals and an explicit rule | `MDIPDiagnosis` (CBIR inconsistency + filtering instability; HF energy recorded) | `diagnoses` | T37–T38 | Compliant |
| 3.5 | M | Workflow: upload → diagnose → restore suspicious image or run authorised poisoning | GUI tabs 1–6, `MDIPConsole` | all | T35, manual G-rows | Compliant (dialogs NOT VERIFIED) |
| 3.6 | M | Browse / audit by status, logs for every status | GUI library, `MDIPAuditView` | — | T36, GUI smoke (43 checks) | Compliant |
| 3.7 | E | Verdict priority FLAGGED > REVIEW > INCONCLUSIVE > NOT_FLAGGED | `MDIPDiagnosis.mostSevere` | — | 9-row table test, T37 | Compliant |
| 3.8 | E | Edge descriptor v2 with calibrated weight | `MDIPClassCBIR`, `compare` tool | `descriptors.descriptor_version`, `edge_bins` | §4.4 | Implemented; calibrated weight 0 |
| 3.9 | E | Independent partitioned evaluation, unfamiliar photos | `evaluate_partitioned.py` | — | T39–T40, §4.5 | Compliant (precise, abstains 80 %) |
| 3.10 | M | Doctor's core rule (“visual signature in the car cluster, detector says tree”) measured | `MDIPDiagnosis evaluate-known`, `--scenario known` | — | §4.5b: TP 4, FN 0, FP 0, TN 12, coverage 0.80 | Compliant |

## 3b. Bonus and non-software deliverables

| Req | Type | Description | Implementation / material | Status |
|---|---|---|---|---|
| B.1 | Bonus | Cross-testing on ChatGPT, Claude, Gemini: protocol, fooled or not, oddity noticed, strong vs subtle, screenshots, table, interpretation | `python_code/crosstest/` (blind set, key, template, analysis); pilot §4.8; report section 7 | Tooling done; app runs + screenshots PENDING (student) |
| D.1 | M | Written report (method, parameters, tables, figures, metrics, bonus, limitations, appendix) | draft report document with measured numbers and figures; `[student]` markers | Draft done; student completes and exports `report.pdf` |
| D.2 | M | 45 s vertical video of the tool running | `docs/VIDEO_AND_DEMO_SCRIPT.md` shot list | PENDING (student records) |
| D.3 | M | 3-minute presentation + appendix | slide deck (10 main + 3 appendix slides, speaker notes) | Draft done |
| D.4 | M | 2-minute live demo | demo script in `VIDEO_AND_DEMO_SCRIPT.md` | PENDING (in class) |

## 4. GitHub structure and submission images (doctor's instructions)

| Req | Type | Description | Implementation | Test / evidence | Status |
|---|---|---|---|---|---|
| 4.1 | M | `java_code/`, `python_code/`, `report.pdf`, `45sec_video.mp4`, `images/` | repository layout, `validate_submission.py` | T51 | Compliant (report/video added by the student) |
| 4.2 | M | Original name `originalObject_accuracy.png` | `MDIPImageExporter.originalName` | T53, T57 | Compliant |
| 4.3 | M | Attacked name `…_to_…_model_attackAlgorithm.png` with the ACTUAL result | `attackedName`, region rule, recorded model/method | T54, T58 | Compliant |
| 4.4 | M | Repaired name `original_attacked_repaired_accuracy_repairAlgorithm.png` | `repairedName`, filter tokens | T55, T59 | Compliant |
| 4.5 | M | No boxes or labels on the images | stored pixels copied, pixel equality checked | T56, T61 | Compliant |
| 4.6 | E | Collision control, provenance, GUI export | `export_records`, collision dialog | T60, T62 | Compliant (dialog NOT VERIFIED) |
| 4.7 | E | Clean machine install, validation entry points | scripts, `run_final_validation.py` | T01, T63–T65 | Linux verified; Windows/macOS NOT VERIFIED |

## 5. Grading audit

Software (Parts 1–3) is scored conservatively from measured evidence; the report, video, demo and the
bonus depend on work only the student can finish, so they are shown as ranges.

| Component | Max | Estimate | Justification |
|---|---:|---:|---|
| Part 1 — attack and poisoning | 25 | 23 | All required elements, measured on real photos, every outcome kept; ε default now 4/255 for imperceptibility. Withheld 2: moderate targeted success on full photos (8/30 via the tool) and 12 comparison pairs. |
| Part 2 — defensive filtering and recovery | 25 | 22 | All filters, edges, morphology, run histories, regional validation, parameter study with operating point. Withheld 3: 8 verified attacks; best single filter 4/8; no manual masks for silhouettes. |
| Part 3 — database, CBIR, anomaly detection | 25 | 23 | Doctor's core rule measured on held-out photos: 4/6 attacks flagged, 0 false flags, 80 % decided; complete database, versioned CBIR, auditable workflow. Withheld 2: unfamiliar photos mostly abstain; small sample. |
| **Software subtotal** | **75** | **68** | |
| Report quality & rigour | 10 | 8–10 | Draft with measured tables and figures; depends on the student completing the marked parts and the AI disclosure. |
| Video + presentation + live demo | 15 | 11–15 | Slides and scripts ready; depends on the recording and the delivery in class. |
| Bonus — commercial cross-testing | +15 | 0–15 | Graded on protocol rigour and analysis; the kit and protocol are ready, the app runs and screenshots are needed. |
| Bonus — working GUI | +5 | 4–5 | 53 automated checks; the last point after the student's manual dialog test. |

Estimated total: **87–98 of 100 before bonuses**, up to the course maximum with both bonuses, if the
pending student steps are completed as described. 100/100 cannot be guaranteed: the examiner grades
the report, video, demo and bonus analysis, and the measured limitations above remain true.
