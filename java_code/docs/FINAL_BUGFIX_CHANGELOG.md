# MDIP GitHub final release V5 — change log

## Three additional experiments and multi-cohort provenance (30 Nov 2026)

- Added car -> bird, cat -> teddy bear and person -> umbrella (9 images, all TARGETED_SUCCESS at eps 8/255, all RECOVERED). The earlier 15 images are unchanged: 24 images, 8 experiments.
- `validate_submission.py` and `audit_submission_images.py` read every archived manifest (`submission_manifest*.csv`); attack outcomes of dated cohorts are keyed by file name. Cohorts without archived parameters are checked against eps <= 8/255 and reported as such.
- Re-applied the PGD-style I-FGSM step `alpha = min(eps, 2.5*eps/steps)` (`--alpha-factor`, recorded as `alpha_factor`); legacy reports validate and replay as 1.0. Needed for person -> umbrella (person stayed >= 68% with factor 1.0 even at 100 steps). Three checks restored in `MDIPAttackMetadataSmoke`.
- Difference maps (x10) for all 8 experiments in `docs/evidence/submission_image_audit/`.

## Windows compatibility patch (applied to V5 (3))

- Close Python SQLite connections with `contextlib.closing` after transaction commit/rollback, in active tools and the regression fixtures. Close on exceptional recovery-aggregation paths as well.
- Use encoded UTF-8 arguments via `MDIPUnicodeLauncher` and `java_runner` for Java CLI calls; preserve the Unicode integration assertions. Java-to-Python subprocesses use UTF-8 streams.
- Use `sys.executable` rather than Windows Store aliases in the integration test and Python launcher fallback. Keep existing Java virtual-environment resolution.
- Fix cross-testing console/report encoding and CSV handle closure; force CP1252 in its regression test.
- Restrict the hardcoded-path scan to authored source, excluding virtual environments, caches and generated output. Keep strict distribution checks in `package` mode; allow installed build artefacts in `clean-release` and `software` modes.
- Add five regression checks; retain the original 97 test cases. Update Windows scripts and instructions. The model, GUI design, core algorithms and empty SQLite schema are unchanged.
- Current independently measured verification and outstanding Windows checks are in the first section of `TEST_RESULTS.md`.

---

Base: `MDIP_CLEAN_FINAL_RELEASE_v4.zip`. Corrected in place: no rebuild, the Swing layout and visual
design are unchanged (new buttons were added to the existing Library tab in the existing style), no
working feature was removed, the Java image-processing algorithms stay in Java, and every database
change is backward compatible (`CREATE TABLE IF NOT EXISTS` / `ALTER TABLE ... ADD COLUMN`; v4
databases are migrated with `python_code/tools/migrate_v4_layout.py`). Evidence: `TEST_RESULTS.md`.

| # | Requirement / bug | Change | Files | Compatibility |
|---|---|---|---|---|
| 1 | §5–6 doctor's GitHub structure | Repository reorganised into `java_code/` (sources, tests, database, results, scripts, docs, pom.xml), `python_code/` (bridge, attack, defense, detection, evaluation, tools, utils, tests, models, requirements), `images/`. Root detection uses `java_code/pom.xml`. Central layout constants in `MDIPPaths` (`DATA`, `RESULTS`, `MODEL`, `database()`, `results()`, `images()`, `model()`) and `python_code/mdip_paths.py`; every Java/Python/script path updated; cwd-relative Python paths made repository-relative | all sources, `MDIPPaths.java`, `mdip_paths.py`, `java_runner.py`, scripts | v4 databases: `migrate_v4_layout.py` rewrites stored paths (backup first, idempotent) |
| 2 | §14 repeated filter runs overwrote each other | `run_id` per defensive execution: `MDIPRuns` creates `java_code/results/defense/<image key>/<UTC>_<id>/` with `run_manifest.json` (RUNNING → COMPLETE/FAILED); `MDIPJava.process()` used by AdaptiveRecovery, Diagnosis (external restore), Console, FilterSweep (sweep and grid in the run), Recovery (newest COMPLETE run); table `processing_runs`; `processing_events.run_id` + unique index per run (re-import adds nothing, different runs kept); incomplete runs refused on import; same file name in different folders → different keys (`file_<stem>_<sha8>`) | `MDIPRuns.java` (new), `MDIPJava`, `MDIPAdaptiveRecovery`, `MDIPFilterSweep`, `MDIPLogImporter`, `MDIPDiagnosis`, `MDIPConsole`, `MDIPRecovery`, `defense_pipeline.py`, `aggregate_recovery.py` | legacy events keep `run_id NULL` ("legacy" in views) |
| 3 | §15 restored images without producing execution | Table `restoration_provenance` (VERIFIED_RECOVERY / UNVERIFIED_RESTORATION / SUSPECTED_RESTORATION, run, filter, evidence); `recovery_decision.json` in the run | `MDIPLogImporter`, `MDIPAdaptiveRecovery`, `MDIPDiagnosis` | new table |
| 4 | §23 verdict priority hid inconclusive regions | `mostSevere`: FLAGGED > REVIEW > INCONCLUSIVE > NOT_FLAGGED; unknown strings → INCONCLUSIVE; printed rule, javadoc, README updated; 9-row table test | `MDIPDiagnosis.java`, `MDIPMultiObjectDiagnosisTest.java` | stored diagnoses unchanged; new ones use the new rule |
| 5 | §21 descriptor versioning / edge descriptor | Descriptor v2: 17-bin edge-orientation histogram stored next to the 512-bin colour histogram (`descriptor_version`, `edge_bins` columns); outdated v1 rows listed by `missing`, re-indexed by `ensure`/`sync`, counted by `verify`; mixed score with explicit weight; calibration tool `java MDIPClassCBIR compare`; weight chosen on calibration data = **0** (colour only) because the edge part reduced diagnosis coverage | `MDIPClassCBIR`, `MDIPDescriptorStore`, `MDIPDiagnosis`, `MDIPDescriptorV2Test.java` | v1 rows still work (colour only) |
| 6 | §10/§12 attack outcomes and audit | `INVALID_ATTACK` and `PROCESSING_ERROR`; table `attack_attempts` records every attempt (RUNNING at start; stale RUNNING → interrupted PROCESSING_ERROR); source detection checked before the attack; saved L∞ > ε refused before ingestion; bridge validation errors exit 2; `guided_attack_runs` gains `attack_method`, `source_label`, `model_sha256`, `runtime_ms`, `attempt_id`; bridge records `runtime_ms` | `MDIPGuidedAttack`, `guided_attack.py` | new columns NULL for v4 rows |
| 7 | §12 GUI shows all attack results | Attack result line: outcome, method, intended/actual label and confidence, source before/after, target, ε, L∞, PSNR, SSIM, steps, seed, runtime, model hash, time; failed/invalid attempts shown from `attack_attempts` | `MDIPDesktopGUI` | — |
| 8 | §11 comparison auditable in SQLite | `compare_attacks.py` rewritten: identical conditions, runtime per method, every attempt kept (failures classified), `comparison_summary.txt` with measured verdict, `--register` into `attack_attempts`; new `run_comparison_batch.py` aggregates many pairs | `python_code/attack/` | — |
| 9 | Pinned ultralytics 8.3.70 broke every I-FGSM attack ("Inference tensors cannot be saved for backward") | Detect-head anchors rebuilt outside inference mode before the gradient pass | `guided_attack.py`, `test_bridge_autograd.py` | works with 8.3.x and 8.4.x |
| 10 | §13 boundary handling | Morphology treated out-of-image pixels as 0, so erosion drew a false black frame on foreground at the border (and contour = closing − erosion showed it); out-of-image pixels are now neutral | `MDIPJava.morphology` | edge/contour numbers near borders change |
| 11 | §16 contour study | `contour_study.csv` and per-stage images for Sobel/Laplacian × poisoned/filtered × threshold/erosion/dilation/opening/closing/contour with precision/recall/F1/IoU (and 1-pixel tolerance) against clean-image edges | `MDIPJava` | legacy `contour_metrics.csv` kept |
| 12 | §17 recovery parameter study | Consolidated `recovery_summary.csv` (family, kernel, sigma, n, successes, rate, mean/SD PSNR, SSIM, runtime, sample label), common cohort, exclusions (missing/failed runs), separate unverified table, contour summary, documented operating point + Pareto front, stale outputs deleted, `NO_DATA`/descriptive labels | `aggregate_recovery.py` | reads run directories, legacy sweep fallback |
| 13 | §18 best restored tile | Sweep grid adds a "BEST RESTORED" tile from that image's own detections | `MDIPFilterSweep` | — |
| 14 | §27 independent evaluation | `evaluate_partitioned.py`: gallery / calibration / test partitions, duplicate + near-duplicate leakage check, gallery ingestion, letterboxed cases with one attack per photo, blinded Java diagnosis, categories, full metrics with abstentions/coverage, the six required output files, stale-output removal | `python_code/evaluation/evaluate_partitioned.py` | legacy `evaluate_anomalies.py` kept (path bug fixed) |
| 15 | §33–40 submission images | `MDIPImageExporter`: exact names, Locale.ROOT confidences, only verified experiments, L∞ check, lossless PNG of the stored pixels, no annotations, collision handling (skip identical, never overwrite, user selects), `export_records` provenance, internal manifest; GUI buttons | `MDIPImageExporter.java` (new), `MDIPDesktopGUI` | new table |
| 16 | §43–44 validation | `run_final_validation.py` (software / experiments / clean-release / submission; PASS/FAIL/SKIPPED/PENDING/NOT VERIFIED; exit 0/1/2; JSON summary) and `validate_submission.py` (structure, names, PNG, provenance, deliverables) | `python_code/` | PowerShell launchers kept as wrappers |
| 17 | §20 schema in one place | `MDIPDatabase init|migrate` creates/upgrades every table by calling the owning classes | `MDIPDatabase` (+ package-visible create methods) | idempotent |
| 18 | §42 portability | New Linux/macOS scripts; Windows scripts locate the repository; venv in `python_code/.venv`; `.gitignore`; `images/.gitkeep` | `java_code/scripts/`, `.gitignore` | — |
| 19 | §45 obsolete files | Removed `archive/` (historical patches), tests of archived patches, `main.py` (print stub), `make_report.py` (report is out of scope), `download_google_images.py` (unclear image rights), obsolete PowerShell acceptance folder, stale `TECHNICAL_CHANGES.md` | — | — |
| 21 | §26 "unfamiliar image" weakness; the doctor's core rule | Aligned decision refactored into shared `alignedProbes`/`alignedDecision` (same rule as before); new `MDIPDiagnosis evaluate-known` and `evaluate_partitioned.py --scenario known` + `register-originals`: clean originals stored, clean cases = JPEG-90 re-uploads, no lineage/status used | `MDIPDiagnosis.java`, `evaluate_partitioned.py` | diagnose output unchanged |
| 22 | Bonus: cross-testing on commercial models | `python_code/crosstest/`: blind image set at several ε with YOLO check and answer key, protocol, response template, analysis (fooled / correct / other / spontaneous oddity per model and ε) | new files, `test_crosstest.py` | — |
| 23 | Imperceptibility | GUI default ε 8 → 4/255 (texture visible at 8 in flat areas in the cross-test; 4 still flipped 3/3) | `MDIPDesktopGUI` | user can still choose 1–8 |
| 24 | Video / presentation support | `docs/VIDEO_AND_DEMO_SCRIPT.md` (shot list, recording, live demo, talk); report and slides drafted as separate documents | docs | — |
| 20 | Tests | New: `MDIPFilterNumericTest` (41 numeric checks), `MDIPDescriptorV2Test`, `MDIPImageExporterNamingTest`; Python: run tests (§14 list), attempt logging, exporter, submission validator, partitioned scoring, migration, bridge autograd; updated v4 tests for the new layout | `java_code/tests/`, `python_code/tests/` | — |

---

## Earlier release (v4) — retained summary

Corrections carried into V5 unchanged (details in the v4 package): flagged-image filter-log import
with `source_status`; independent six-section audit view for every status; shared regional rule
`MDIPRegionEvidence` (dominance among same-object detections, IoU 0.30/0.50); failed attacks separated
from targeted recovery; empty anomaly evaluation reports no metrics; verified per-image descriptor
indexing with retry and partial-ingestion warning; per-region multi-object diagnosis; letterboxed
reference preprocessing without aspect distortion; portable launch from the project root and the Java
folder.
