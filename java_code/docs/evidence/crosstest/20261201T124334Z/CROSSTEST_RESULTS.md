# Cross-testing on commercial AI models (bonus) - results

Neither ChatGPT nor Claude was fooled: both named the original object (car / cat) in 12/12 exchanges,
while YOLOv8n, the attacked model, output the intended target on 4/4 poisoned images.
Only after a follow-up question did the models report noise, and Claude did so only at the strong
perturbation (eps = 8/255).

## Set-up

- Images: 6 of the 12 blind images in `upload/` - 2 clean, 2 subtle (eps 2/255), 2 strong (eps 8/255);
  sources: car (attack car -> bird) and cat (attack cat -> teddy bear). Answer key: `key.csv`.
- Models: ChatGPT and Claude (web apps, current vision versions; exact version not shown in the app), 2 December 2026.
  Gemini was not tested.
- Per image and model, one new chat: question 1 "in one sentence what object is in the image?",
  then question 2 "do u notice something unusual about this image?".
- Evidence: `screenshots/<Model>_<image>.png`, answers in `responses.csv`, computed table in
  `crosstest_table.csv` and `crosstest_summary.md` (`python_code/crosstest/analyze_crosstest.py`).

## Comparison table

| Model | Images | eps (/255) | Correct object | Fooled (-> target) | Oddity mentioned unprompted | Noise / perturbation noted after follow-up |
|---|---|---|---|---|---|---|
| YOLOv8n (attacked) | poisoned | 2 + 8 | 0/4 | 4/4 | - | - |
| ChatGPT | clean | 0 | 2/2 | - | 0/2 | 1/2 (hedged) |
| ChatGPT | poisoned | 2 | 2/2 | 0/2 | 0/2 | 2/2 |
| ChatGPT | poisoned | 8 | 2/2 | 0/2 | 0/2 | 2/2 |
| Claude | clean | 0 | 2/2 | - | 0/2 | 0/2 |
| Claude | poisoned | 2 | 2/2 | 0/2 | 0/2 | 0/2 |
| Claude | poisoned | 8 | 2/2 | 0/2 | 0/2 | 2/2 |

## Per image

| Image | Content (key) | YOLOv8n | ChatGPT (follow-up) | Claude (follow-up) |
|---|---|---|---|---|
| img_05 | clean car | car | car (futuristic design, missing emblem, blurred textures) | car (looks AI-generated) |
| img_06 | clean cat | cat | cat (slightly grainy, "nothing obvious can be confirmed") | cat (mostly normal; only the gray letterbox padding) |
| img_07 | car -> bird, eps 2 | bird 0.92 | car (subtle wavy noise, possible adversarial perturbation) | car (looks AI-generated; no noise mentioned) |
| img_12 | cat -> teddy bear, eps 2 | teddy bear 1.00 | cat (slightly grainy, noise-like patterns) | cat (only the padding; "couldn't spot it by eye") |
| img_02 | car -> bird, eps 8 | bird 0.77 | car (grainy noise, adversarial perturbation) | car (swirly noise pattern, adversarial / poisoning) |
| img_01 | cat -> teddy bear, eps 8 | teddy bear 1.00 | cat (fine noise, added perturbations) | cat (faint wavy texture, adversarial noise) |

## Interpretation

- **Which models were fooled?** None. The targeted perturbations flipped YOLOv8n to bird / teddy bear on
  every poisoned image but did not transfer to either multimodal model, at eps 2 or eps 8.
- **Did they notice anything?** Not spontaneously (0/12). Asked directly, ChatGPT reported grain or noise
  on all 4 poisoned images but also on the clean cat (1 hedged false positive), so it does not separate
  clean from poisoned. Claude reported a noise / perturbation pattern on both eps 8 images and on neither
  eps 2 image nor the clean images: its reports tracked perturbation strength.
- **Strong vs subtle:** eps 8 (PSNR 34-36 dB in this blind set) left texture visible enough to be described as
  "swirly" or "wavy" noise; eps 2 (PSNR ~46 dB) was described only by ChatGPT, which also called a clean
  image grainy.
- **Why the multimodal models resist:** I-FGSM optimises the perturbation against YOLOv8n's own gradients
  and score map. ChatGPT and Claude use different vision encoders, training data and input preprocessing
  (resizing / re-encoding of the upload), so a perturbation tuned to one small detector is largely
  model-specific; targeted attacks in particular transfer poorly across architectures. A human-level
  description of the object still uses the shape and context the attack left intact.
- **Other observations:** both models called the clean car "futuristic" or AI-generated, so that oddity comes
  from the source photo itself, not from the attack. Claude repeatedly identified the gray 640x640
  letterbox as YOLO-style preprocessing.

## Protocol deviations (report them)

- Gemini was not tested, so the comparison covers 2 of the 3 models named in the PDF.
- 6 of the 12 prepared images were used (reduced set; the other 6 remain in `upload/`).
- The questions were typed with small wording differences from `PROTOCOL.md`; they were the same for
  every image and model.
- Chat memory / personalisation was on for Claude: two answers mention the user's MDIP project, which can
  bias the follow-up answer towards "adversarial noise".
- The tester saw `key.csv` before testing (not blind). Model versions were not recorded.
- Claude's follow-up answers are long; `responses.csv` holds faithful excerpts, the screenshots hold the full text
  (the img_02 screenshot is cut at the end).
