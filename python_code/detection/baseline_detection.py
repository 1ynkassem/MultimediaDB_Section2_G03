"""
MDIP Part 1, step 1 - baseline detection (the reference for every attack).

Runs the local YOLOv8 model on a clean image (after the same 640x640 letterbox
the GUI uses), prints every detection and saves a JSON record + annotated PNG.

  python detection/baseline_detection.py --image data/clean/dog.jpg
"""

import argparse
import hashlib
import json
from pathlib import Path

from PIL import Image
from ultralytics import YOLO

ROOT = Path(__file__).resolve().parents[2]
SIZE = 640


def letterbox(path):
    with Image.open(path) as im:
        im = im.convert("RGB")
        s = min(SIZE / im.width, SIZE / im.height)
        w, h = max(1, round(im.width * s)), max(1, round(im.height * s))
        canvas = Image.new("RGB", (SIZE, SIZE), (114, 114, 114))
        canvas.paste(im.resize((w, h), Image.Resampling.BILINEAR), ((SIZE - w) // 2, (SIZE - h) // 2))
    return canvas


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--image", required=True, type=Path)
    ap.add_argument("--model", type=Path, default=ROOT / "python_code/models/yolov8n.pt")
    ap.add_argument("--conf", type=float, default=0.25, help="reporting threshold")
    ap.add_argument("--out", type=Path, default=ROOT / "python_code/results/baseline")
    a = ap.parse_args()

    a.out.mkdir(parents=True, exist_ok=True)
    aligned = a.out / f"{a.image.stem}_640.png"
    letterbox(a.image).save(aligned)
    result = YOLO(str(a.model)).predict(str(aligned), imgsz=SIZE, conf=a.conf, device="cpu", verbose=False)[0]
    rows = sorted(({"label": result.names[int(b.cls[0])], "confidence": round(float(b.conf[0]), 4),
                    "bbox_xyxy": [round(float(v), 1) for v in b.xyxy[0].tolist()]} for b in result.boxes),
                  key=lambda r: -r["confidence"])
    Image.fromarray(result.plot()[..., ::-1]).save(a.out / f"{a.image.stem}_baseline.png")
    record = {"image": str(a.image), "image_sha256": hashlib.sha256(a.image.read_bytes()).hexdigest(),
              "aligned_640": str(aligned), "model": str(a.model), "threshold": a.conf, "detections": rows,
              "reference": rows[0] if rows else None}
    (a.out / f"{a.image.stem}_baseline.json").write_text(json.dumps(record, indent=2), encoding="utf-8")
    for r in rows:
        print(f"{r['label']:15s} {r['confidence']:.4f}  {r['bbox_xyxy']}")
    print("Reference (top detection):", record["reference"])


if __name__ == "__main__":
    main()
