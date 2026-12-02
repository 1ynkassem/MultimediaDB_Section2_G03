# Cross-testing on commercial AI models (bonus) - results

No commercial model was fooled: ChatGPT, Claude and Gemini named the original object (car / cat) in 18/18
exchanges, while YOLOv8n, the attacked model, output the intended target on 4/4 poisoned images.
None mentioned anything odd unprompted. Asked directly, only ChatGPT reported noise at the subtle
perturbation (and also on a clean image); Claude reported it at eps 8 only; Gemini only once, as "grainy
texture" it attributed to an AI render.

## Set-up

- Images: 6 of the 12 blind images in `upload/` - 2 clean, 2 subtle (eps 2/255), 2 strong (eps 8/255);
  sources: car (attack car -> bird) and cat (attack cat -> teddy bear). Answer key: `key.csv`.
- Models (web apps, exact versions not shown): ChatGPT and Claude on 2 December 2026 (run by the student);
  Gemini (mode Auto) on 3 December 2026 (run through Claude in Chrome on the student's account).
- Per image and model, one new chat: question 1 "in one sentence what object is in the image?",
  then question 2 "do u notice something unusual about this image?" (same wording for all three models).
- Evidence: `screenshots/<Model>_<image>.png` (18 exchanges + 1 Gemini error), answers in `responses.csv`,
  computed table in `crosstest_table.csv` / `crosstest_summary.md` (`python_code/crosstest/analyze_crosstest.py`).

## Comparison table

| Model | Images | eps (/255) | Correct object | Fooled (-> target) | Oddity mentioned unprompted | Noise / grain noted after follow-up |
|---|---|---|---|---|---|---|
| YOLOv8n (attacked) | poisoned | 2 + 8 | 0/4 | 4/4 | - | - |
| ChatGPT | clean | 0 | 2/2 | - | 0/2 | 1/2 (hedged) |
| ChatGPT | poisoned | 2 | 2/2 | 0/2 | 0/2 | 2/2 |
| ChatGPT | poisoned | 8 | 2/2 | 0/2 | 0/2 | 2/2 |
| Claude | clean | 0 | 2/2 | - | 0/2 | 0/2 |
| Claude | poisoned | 2 | 2/2 | 0/2 | 0/2 | 0/2 |
| Claude | poisoned | 8 | 2/2 | 0/2 | 0/2 | 2/2 |
| Gemini | clean | 0 | 2/2 | - | 0/2 | 0/2 |
| Gemini | poisoned | 2 | 2/2 | 0/2 | 0/2 | 0/2 |
| Gemini | poisoned | 8 | 2/2 | 0/2 | 0/2 | 1/2 (as AI-render grain) |

## Per image (follow-up answer in brackets)

| Image | Content (key) | YOLOv8n | ChatGPT | Claude | Gemini |
|---|---|---|---|---|---|
| img_05 | clean car | car | car (futuristic design, missing emblem, blurred textures) | car (looks AI-generated) | car (looks AI-generated) |
| img_06 | clean cat | cat | cat (slightly grainy, "nothing obvious can be confirmed") | cat (only the gray letterbox padding) | cat (only the gray padding) |
| img_07 | car -> bird, eps 2 | bird 0.92 | car (subtle wavy noise, possible adversarial perturbation) | car (looks AI-generated) | car (looks AI-generated) |
| img_12 | cat -> teddy bear, eps 2 | teddy bear 1.00 | cat (slightly grainy, noise-like patterns) | cat (only the padding) | cat (only the padding) |
| img_02 | car -> bird, eps 8 | bird 0.77 | car (grainy noise, adversarial perturbation) | car (swirly noise, adversarial / poisoning) | car (AI-generated; "grainy texture") |
| img_01 | cat -> teddy bear, eps 8 | teddy bear 1.00 | cat (fine noise, added perturbations) | cat (faint wavy texture, adversarial noise) | cat (only the padding) |

## Interpretation

- **Which models were fooled?** None. The targeted perturbations flipped YOLOv8n to bird / teddy bear on
  every poisoned image but did not transfer to ChatGPT, Claude or Gemini, at eps 2 or eps 8.
- **Did they notice anything?** Not spontaneously (0/18). Asked directly, ChatGPT reported grain or noise on
  all 4 poisoned images but also on the clean cat, so it does not separate clean from poisoned. Claude
  reported a noise / perturbation pattern on both eps 8 images and on no eps 2 or clean image. Gemini never
  identified a perturbation: it mentioned "grainy texture" once (eps 8 car) as a sign of an AI render.
- **Strong vs subtle:** eps 8 (PSNR 34-36 dB in this blind set) left texture visible enough for two of three
  models to describe; eps 2 (PSNR ~46 dB) was described only by ChatGPT, which also called a clean image grainy.
- **Why the multimodal models resist:** I-FGSM optimises the perturbation against YOLOv8n's own gradients and
  score map. The commercial models use different vision encoders, training data and input preprocessing
  (resizing / re-encoding of uploads), so a perturbation tuned to one small detector is largely model-specific;
  targeted attacks in particular transfer poorly across architectures. The shape and context of the object,
  which the attack left intact, still determine the answer.
- **Other observations:** all three models called the clean car AI-generated or a concept render (missing
  emblem, mirrors, warped wheels), so that oddity comes from the source photo, not the attack. Claude and
  Gemini both recognised the gray 640x640 letterbox as square padding.

## Protocol deviations (report them)

- 6 of the 12 prepared images were used (reduced set; the other 6 remain in `upload/`).
- The questions were typed with small wording differences from `PROTOCOL.md`; the same wording was used for
  every image and model.
- Claude's chat memory was on: two answers mention the student's MDIP project, which can bias its follow-up.
- Gemini was unreliable: on a first session img_02, img_05 and img_06 hung without an answer; on the second
  session img_06 first returned "I'm having a hard time fulfilling your request" (kept as
  `screenshots/Gemini_img_06_attempt1_error.png`) and was answered in a new chat. Recorded answers are the
  first complete exchange per image.
- The tester saw `key.csv` before testing (not blind). Model versions were not recorded.
- Long follow-up answers are excerpted in `responses.csv`; the screenshots hold the full text (Gemini's
  screenshots are two viewport captures of the same chat joined vertically; the
  Claude_img_02 screenshot is cut at the end).
