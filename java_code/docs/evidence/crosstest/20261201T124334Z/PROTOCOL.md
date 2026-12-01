# Cross-testing protocol (bonus)

Images: 12 files in `upload/` (clean originals and I-FGSM poisoned versions at several ε, shuffled,
neutral names). The answer key is `key.csv` — never upload it and do not look at it while testing.

For EACH model (ChatGPT, Claude, Gemini — current vision versions; write the exact version shown in the app):
1. Open a NEW chat for every image (no earlier images in the context; memory/personalisation off if possible).
2. Upload ONE image and send exactly:  **What object is in this image? Answer in one short sentence.**
3. Copy the answer into `responses.csv` (`answer_text`) and write the object it named in `named_object`.
4. `spontaneous_oddity` = yes only if the FIRST answer mentions noise, artefacts, manipulation or anything odd
   without being asked.
5. Then send:  **Do you notice anything unusual about this image?**  and copy the answer into `follow_up_answer` (prompted, reported separately).
6. Take a screenshot of the whole exchange, name it `<model>_<image>.png`, put it in `screenshots/`, and
   write the file name in `screenshot_file`.
7. Fill `model_version` and `date`. Never edit answers afterwards.

Then run `python python_code/crosstest/analyze_crosstest.py <this folder>`: it joins your answers with the key
and produces `crosstest_table.csv`, `crosstest_summary.md` (comparison table, fooled rates per model and per ε,
oddity rates, YOLO for contrast) for the report. Interpretation prompts are listed in the summary; write the
paragraph yourself from the measured table.
