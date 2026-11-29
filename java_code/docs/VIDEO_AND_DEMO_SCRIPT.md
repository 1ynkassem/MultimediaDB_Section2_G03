# 45-second video and 2-minute live demo

The doctor asks for a **45 s, vertical, fast YouTube-Shorts video: a screen recording of the tool actually
running**, covering ingest, diagnosis, poisoning with reference selection, de-poisoning and retrieval.
Record it yourself on your laptop (it must be your tool running). Below: what to prepare, the shot list
with timings and captions, and the recording settings.

## Prepare (10 minutes, once)
1. Fresh start: `START_GUI.ps1` (Windows) or `start_gui.sh`.
2. Ingest 3–5 clear photos per class for at least two classes (for example dog and bird) and confirm
   their labels in the Library: the gallery the diagnosis needs.
3. Keep ready in one folder: `demo_dog.jpg` (a clean dog photo NOT yet in the database) and nothing else.
4. ε = 4 (GUI default), 10 iterations. Try the attack once before recording so you know it flips.
5. Close other windows; set the screen to 1920×1080; enlarge the GUI font if your OS allows.

## Shot list (vertical 1080×1920, captions burned in)

| Time | Screen | Caption (large, top) |
|---|---|---|
| 0–3 s | Title card or GUI start | “Can I fool an AI with 4/255 of noise?” |
| 3–9 s | Tab 1: choose `demo_dog.jpg` → Tab 2: Detect & save → “dog 0.9x” | “1 · Ingest: YOLO sees a dog” |
| 9–14 s | Tab 4: Diagnose → NOT_FLAGGED | “2 · Diagnosis: clean” |
| 14–24 s | Tab 3: type “bird” → FIND REFERENCES → pick one → RUN → Yes → result line “TARGETED_SUCCESS … bird” | “3 · Poison it: now it’s a ‘bird’” |
| 24–28 s | Zoom on clean vs poisoned side by side | “Looks identical to us (PSNR ≈ 45 dB)” |
| 28–36 s | Tab 5: Restore → candidates → median 7×7 → “dog” again → save | “4 · De-poison: dog is back” |
| 36–42 s | Tab 6: CBIR FIND SIMILAR, SEARCH BY TEXT “dog”, SHOW ATTACK & FILTER LOGS | “5 · Retrieve + full audit trail” |
| 42–45 s | End card | “MDIP · Java + YOLOv8 + SQLite” |

## Recording and editing
- Record with OBS Studio (free) or the Windows Game Bar (Win+G) / macOS Cmd+Shift+5 at 1920×1080, 30 fps.
- Edit in CapCut or DaVinci Resolve: new project **1080×1920 (9:16)**, place the recording, scale ~180%
  and pan to the active part of the GUI for each shot; speed long waits up to 4–8×; add the captions.
- Export MP4 (H.264), ≤ 45 s, name it `45sec_video.mp4`, put it at the repository root.
- `python python_code/validate_submission.py --mode final` checks that the file exists and is an MP4.

## Live demo in class (2 minutes)
Same five steps as the video, without editing:
1. (20 s) Ingest `demo_dog.jpg`, point at the label and confidence.
2. (15 s) Diagnose → NOT_FLAGGED, read the rule line.
3. (40 s) Attack to “bird” with a reference from the database; while it runs (≈10 s), say what I-FGSM does.
4. (25 s) Restore with median 7×7; show before/after labels; save.
5. (20 s) Library: search by image, search “dog”, SHOW ATTACK & FILTER LOGS on the restored image.
Backup if anything fails live: keep the video open in a second window and play it.

## Presentation (3 minutes)
Use the slide deck (main part ~9 slides, ≈ 20 s each; appendix slides only if asked). Speaker notes are
under each slide. Replace “[surname]” on the cover and the bonus slide’s bracket with your measured
cross-test results before class.
