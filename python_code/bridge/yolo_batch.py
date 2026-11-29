
"""
MDIP — YOLO inference bridge.

This file is called automatically by Java.
It performs detection only.
"""

import csv
import sys
from pathlib import Path

from ultralytics import YOLO


def main():

    if len(sys.argv) != 4:
        raise SystemExit(
            "Usage: yolo_batch.py "
            "<model.pt> <manifest.tsv> <output.tsv>"
        )

    model_path, manifest_path, output_path = map(
        Path, sys.argv[1:]
    )

    entries = []

    with manifest_path.open(encoding="utf-8") as file:

        for line in file:

            line = line.rstrip("\n\r")

            if not line:
                continue

            key, image_path = line.split("\t", 1)

            if not Path(image_path).is_file():
                raise FileNotFoundError(image_path)

            entries.append((key, image_path))

    if not entries:
        raise ValueError("No images to evaluate")

    model = YOLO(str(model_path))

    results = model.predict(
        source=[path for _, path in entries],
        imgsz=640,
        conf=0.01,
        device="cpu",
        verbose=False
    )

    if len(results) != len(entries):
        raise RuntimeError(
            "YOLO returned an unexpected number of results"
        )

    output_path.parent.mkdir(
        parents=True,
        exist_ok=True
    )

    with output_path.open(
            "w",
            encoding="utf-8",
            newline=""
    ) as file:

        writer = csv.writer(
            file,
            delimiter="\t",
            lineterminator="\n"
        )

        writer.writerow([
            "key", "label", "confidence",
            "x1", "y1", "x2", "y2"
        ])

        for (key, _), result in zip(entries, results):

            if result.boxes is None:
                continue

            for box in result.boxes:

                cls = int(box.cls[0].item())

                writer.writerow([
                    key,
                    result.names[cls],
                    float(box.conf[0].item()),
                    *[
                        float(x)
                        for x in box.xyxy[0].tolist()
                    ]
                ])

    print(
        f"YOLO evaluated {len(entries)} images."
    )

    print(
        f"Detections saved to: {output_path}"
    )


if __name__ == "__main__":
    main()
