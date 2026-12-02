# Final acceptance checklist (do this on your laptop before submitting)

Tick each box. Steps marked **(manual)** cannot be verified by the automated scripts.

## A. Install and start
- [ ] Install JDK 17+, Maven 3.8+ and Python 3.11.
- [ ] Windows: `powershell -ExecutionPolicy Bypass -File java_code\scripts\SETUP_WINDOWS.ps1`
      Linux/macOS: `bash java_code/scripts/setup_unix.sh` — must end with "Setup complete".
- [ ] `python python_code/run_final_validation.py --mode clean-release` → no FAIL. Interactive items
      stay NOT VERIFIED; that is expected. Keep `python_code/results/validation/validation_summary.json`.
- [ ] Start the GUI (`START_GUI.ps1` / `start_gui.sh`) once from the repository root and once from IntelliJ
      (working directory `java_code`). Both must open the six tabs.

## B. Your own experiments (authorised photos only)
- [ ] Upload clear photos of at least 3 classes, ≥ 5 per class; confirm every label in the Library.
- [x] **(manual)** T44: Tab 1 file chooser — choose a photo, cancel once (no record created), choose again.
- [x] **(manual)** T45: Tab 3 — type a target, FIND ELIGIBLE TARGET REFERENCES, choose one, RUN; answer *No*
      once (nothing created), then *Yes*. Check the result line (outcome, actual label, L∞, PSNR, SSIM).
- [ ] Repeat attacks until you have several TARGETED_SUCCESS results (unsuccessful ones stay recorded).
- [x] **(manual)** T46: Tab 5 — restore a verified attack, save the selected restoration, check
      Library ▸ SHOW ATTACK & FILTER LOGS for the new image (run ID, filter, verified recovery).
      Done 2026-12-03 on test images 25–27 (not exported); observations in `GUI_ACCEPTANCE.csv` (G01–G41).
- [ ] Diagnose an external suspicious image (Tab 4) and, if FLAGGED, restore it (suspected restoration).
- [ ] `python python_code/attack/run_comparison_batch.py --pairs pairs.csv --register` (≥ 10 pairs) for the
      report's attack comparison table.
- [ ] `python python_code/evaluation/aggregate_recovery.py` for the filter table and operating point.
- [ ] Partitioned anomaly evaluation (README §7): calibration first, test once.

## C. Submission images
- [ ] **(manual)** G37–G42: Library export buttons; produce one collision on purpose and check that
      *No* keeps the existing file.
- [ ] EXPORT ALL VERIFIED EXPERIMENTS; open `images/` and look at every file: no boxes, no text.
- [ ] `python python_code/validate_submission.py` → only PENDING for report and video.

## C2. Bonus cross-test (+15)
- [ ] `python python_code/crosstest/prepare_crosstest.py` after you have several TARGETED_SUCCESS attacks.
- [ ] Follow `PROTOCOL.md` in the created folder for ChatGPT, Claude and Gemini (new chat per image, same
      question, screenshot each exchange), fill `responses.csv`, run `analyze_crosstest.py`.
- [ ] Put the table and your interpretation into report section 7 and the bonus slide; add the screenshots
      as a report appendix.

## C3. Report, slides, video
- [ ] Complete every `[student]` marker in the report draft, add your name, export it as `report.pdf`.
- [ ] Slides: put your surname on the cover and the measured cross-test numbers on the bonus slide; rehearse
      to 3 minutes (main slides only).
- [ ] Record the 45-second vertical video with `java_code/docs/VIDEO_AND_DEMO_SCRIPT.md`; save as `45sec_video.mp4`.
- [ ] Rehearse the 2-minute live demo; keep the video open as a backup.

## D. Final repository
- [ ] Copy your report to `report.pdf` and your 45-second video to `45sec_video.mp4` (repository root).
- [ ] `python python_code/validate_submission.py --mode final` → OVERALL PASS (exit 0).
- [ ] `python python_code/run_final_validation.py --mode submission` → no FAIL.
- [ ] Decide what to commit: `images/` (required), the code, `report.pdf`, the video. The stored image
      store and intermediate results are ignored by `.gitignore`; commit `java_code/database/mdip.sqlite`
      only if you want your records in Git (then also remove `java_code/database/image_store/` from
      `.gitignore`, otherwise the records point to missing files).
- [ ] Push to GitHub, clone it into a new folder (path with a space) and run the setup again (T65).
- [ ] Do not add the university report text or video to `java_code/` or `python_code/`.
