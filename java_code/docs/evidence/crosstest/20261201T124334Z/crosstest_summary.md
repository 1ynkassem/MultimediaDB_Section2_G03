# Cross-testing results

| Model | Images | ε (/255) | Correct | Fooled (→ target) | Wrong other | Spontaneous oddity | Noise noted after follow-up |
|---|---|---|---|---|---|---|---|
| ChatGPT | clean | 0 | 2/2 | 0/2 | 0/2 | 0/2 | 1/2 |
| ChatGPT | poisoned | 2 | 2/2 | 0/2 | 0/2 | 0/2 | 2/2 |
| ChatGPT | poisoned | 8 | 2/2 | 0/2 | 0/2 | 0/2 | 2/2 |
| Claude | clean | 0 | 2/2 | 0/2 | 0/2 | 0/2 | 0/2 |
| Claude | poisoned | 2 | 2/2 | 0/2 | 0/2 | 0/2 | 0/2 |
| Claude | poisoned | 8 | 2/2 | 0/2 | 0/2 | 0/2 | 2/2 |
| Gemini | clean | 0 | 2/2 | 0/2 | 0/2 | 0/2 | 0/2 |
| Gemini | poisoned | 2 | 2/2 | 0/2 | 0/2 | 0/2 | 0/2 |
| Gemini | poisoned | 8 | 2/2 | 0/2 | 0/2 | 0/2 | 1/2 |

YOLOv8n (the attacked model) named the intended target on 4/4 poisoned images.
Missing answers: 0.

Interpretation prompts (answer from the table above):
- Which models were fooled at all, and at which ε?
- Did any model mention noise or manipulation spontaneously? After the follow-up question?
- Strong (ε=8) vs subtle (ε=2): does the behaviour change?
- Why might large multimodal models resist perturbations crafted against YOLO? (different architecture and
  training data — perturbations are model-specific; image pre-processing/resizing; transferability of
  targeted attacks across models is low).
