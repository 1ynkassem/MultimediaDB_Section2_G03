from contextlib import closing

import csv
import sqlite3
from pathlib import Path

import numpy as np
from PIL import Image, ImageOps, ImageDraw

ROOT = Path(__file__).resolve().parents[2]   # repository root (java_code/, python_code/, images/)
DATABASE = ROOT / "java_code" / "database" / "mdip.sqlite"
OUTPUT = ROOT / "java_code" / "results" / "benchmark" / "attack_evidence"
OUTPUT.mkdir(parents=True, exist_ok=True)

# Original image ID, attacked image ID, description.
EXPERIMENTS = [
    (1, 8, "dog_to_cat"),
    (11, 12, "cat_to_dog"),
    (18, 19, "dog_target_cat_actual_horse"),
]

AMPLIFICATION = 20

def load_record(db, image_id):
    row = db.execute(
        "SELECT file_path FROM images WHERE id = ?",
        (image_id,)
    ).fetchone()

    if row is None:
        raise ValueError(f"Image ID {image_id} not found")

    filename = Path(row[0])
    if not filename.is_absolute():
        filename = ROOT / filename

    if not filename.is_file():
        raise FileNotFoundError(filename)

    with Image.open(filename) as img:
        return np.asarray(img.convert("RGB"), dtype=np.int16)

def make_visual(image):
    return Image.fromarray(
        np.clip(image, 0, 255).astype(np.uint8),
        mode="RGB"
    )

def comparison(clean, attacked, difference, title, output):
    width, height = 480, 480
    canvas = Image.new(
        "RGB", (width * 3, height + 85), "white"
    )
    draw = ImageDraw.Draw(canvas)
    labels = ["CLEAN", "ATTACKED", "AMPLIFIED DIFFERENCE"]

    for index, (array, label) in enumerate(
            zip([clean, attacked, difference], labels)
    ):
        image = ImageOps.contain(
            make_visual(array),
            (width - 20, height - 20)
        )
        x = index * width + (width - image.width) // 2
        y = 45 + (height - image.height) // 2
        canvas.paste(image, (x, y))

        draw.text(
            (index * width + 20, 12),
            label, fill="black"
        )

    draw.text(
        (20, height + 48),
        title + f" | Difference amplified {AMPLIFICATION}x",
        fill="black"
    )
    canvas.save(output)

records = []

with closing(sqlite3.connect(DATABASE)) as db, db:
    for source_id, attacked_id, name in EXPERIMENTS:
        print(f"\nChecking {name}")

        clean = load_record(db, source_id)
        attacked = load_record(db, attacked_id)

        if clean.shape != attacked.shape:
            print(
                "SIZE MISMATCH:",
                clean.shape,
                attacked.shape
            )
            print(
                "Skipping pixel-bound verification. "
                "Do not resize and claim the original "
                "epsilon budget was verified."
            )
            records.append({
                "source_id": source_id,
                "attacked_id": attacked_id,
                "experiment": name,
                "size_match": False,
                "max_channel_difference": "",
                "mean_absolute_difference": "",
                "within_8_255": "",
                "amplification": AMPLIFICATION
            })
            continue

        delta = attacked - clean
        absolute = np.abs(delta)

        maximum = int(absolute.max())
        mean = float(absolute.mean())

        # Amplify the signed perturbation around
        # neutral gray for visualization.
        amplified = np.clip(
            127 + delta * AMPLIFICATION,
            0, 255
        )

        image_path = (
                OUTPUT / f"amplified_difference_{name}.png"
        )
        make_visual(amplified).save(image_path)

        comparison(
            clean,
            attacked,
            amplified,
            name,
            OUTPUT / f"comparison_{name}.png"
        )

        within_budget = maximum <= 8

        print("Maximum absolute channel difference:", maximum)
        print("Mean absolute channel difference:", round(mean, 5))
        print("Within 8/255 pixel budget:", within_budget)
        print("Amplified map:", image_path.name)

        records.append({
            "source_id": source_id,
            "attacked_id": attacked_id,
            "experiment": name,
            "size_match": True,
            "max_channel_difference": maximum,
            "mean_absolute_difference": round(mean, 6),
            "within_8_255": within_budget,
            "amplification": AMPLIFICATION
        })

csv_path = OUTPUT / "attack_pixel_audit.csv"

with csv_path.open(
        "w", newline="", encoding="utf-8"
) as file:
    writer = csv.DictWriter(
        file, fieldnames=[
            "source_id",
            "attacked_id",
            "experiment",
            "size_match",
            "max_channel_difference",
            "mean_absolute_difference",
            "within_8_255",
            "amplification"
        ]
    )
    writer.writeheader()
    writer.writerows(records)

print("\nATTACK PIXEL AUDIT COMPLETE")
print("CSV:", csv_path)
print("Experiments processed:", len(records))
