"""Recheck the actual submitted PNGs without a development database or YOLO.

This is a pixel/evidence audit, not a rerun of the detector or proof of visual
imperceptibility. Reconstructs absolute difference maps (x10) and compares their
decoded pixels to the archived maps. Never edits the submission images.
"""
import argparse
import csv
import hashlib
import json
from pathlib import Path

import numpy as np
from PIL import Image
from skimage.metrics import structural_similarity

ROOT = Path(__file__).resolve().parents[2]
EVIDENCE = Path("java_code/docs/evidence")
MANIFEST = EVIDENCE / "java_code/results/export/submission_manifest.csv"
OUTCOMES = EVIDENCE / "python_code/results/qa/revised_release/attack_outcomes.csv"
MAPS = EVIDENCE / "submission_image_audit"


def sha256(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def read_rgb(path):
    with Image.open(path) as im:
        if im.format != "PNG" or im.mode != "RGB":
            raise ValueError(f"{path.name}: expected RGB PNG, got {im.format}/{im.mode}")
        pixels = np.array(im)
    if pixels.dtype != np.uint8 or pixels.ndim != 3 or pixels.shape[2] != 3:
        raise ValueError(f"{path.name}: expected unsigned 8-bit RGB")
    return pixels


def evaluate_pair(clean, poisoned, epsilon):
    if clean.shape != poisoned.shape or clean.ndim != 3 or clean.shape[2] != 3:
        raise ValueError("Clean and poisoned RGB images must have matching dimensions")
    if clean.dtype != np.uint8 or poisoned.dtype != np.uint8:
        raise ValueError("Both images must be unsigned 8-bit RGB")
    if not 1 <= epsilon <= 8:
        raise ValueError("Epsilon must be in [1,8] RGB levels")
    delta = np.abs(poisoned.astype(np.int16) - clean.astype(np.int16))
    linf = int(delta.max())
    if not 0 < linf <= epsilon:
        raise ValueError(f"Invalid saved perturbation: L-inf={linf}, epsilon={epsilon}")
    mse = float(np.mean(delta.astype(np.float64) ** 2))
    h, w = clean.shape[:2]
    if min(h, w) < 7:
        raise ValueError("SSIM requires images of at least 7x7")
    stats = {
        "width": w, "height": h, "mode": "RGB", "bit_depth": 8,
        "epsilon_pixels": epsilon, "saved_linf_pixels": linf,
        "psnr_db": float(10 * np.log10(255 ** 2 / mse)),
        "ssim": float(structural_similarity(clean, poisoned, channel_axis=2, data_range=255)),
        "changed_channel_fraction": float(np.mean(delta != 0)),
        "clean_boundary_channel_fraction": float(np.mean((clean == 0) | (clean == 255))),
        "poisoned_boundary_channel_fraction": float(np.mean((poisoned == 0) | (poisoned == 255))),
        "newly_zero_channel_fraction": float(np.mean((poisoned == 0) & (clean != 0))),
        "newly_255_channel_fraction": float(np.mean((poisoned == 255) & (clean != 255))),
    }
    return stats, np.clip(delta * 10, 0, 255).astype(np.uint8)


def read_rows(path):
    with path.open(encoding="utf-8-sig", newline="") as f:
        return list(csv.DictReader(f))


def manifest_cohorts(repo):
    """First cohort (MANIFEST + OUTCOMES) plus dated cohorts submission_manifest_<tag>.csv,
    each with an optional attack_outcomes_<tag>.csv keyed by attacked filename."""
    first = repo / MANIFEST
    cohorts = [(first, repo / OUTCOMES, "image_id")]
    for m in sorted(first.parent.glob(first.stem + "_*" + first.suffix)):
        tag = m.stem[len(first.stem) + 1:]
        cohorts.append((m, m.parent / f"attack_outcomes_{tag}.csv", "filename"))
    return cohorts


def audit(repo, output, require_maps=True):
    rows, outcomes = [], {}
    for manifest, outcome_path, key in manifest_cohorts(repo):
        cohort = read_rows(manifest)
        rows += cohort
        if outcome_path.is_file():
            by_key = {r[key]: r for r in read_rows(outcome_path) if r["attack_outcome"] == "TARGETED_SUCCESS"}
            for r in cohort:
                rec = by_key.get(r["filename"] if key == "filename" else r["image_id"])
                if r["kind"] == "ATTACKED" and rec is not None:
                    outcomes[r["filename"]] = rec
    if not rows or len({r["filename"] for r in rows}) != len(rows):
        raise ValueError("Missing or duplicate export manifest entries")
    actual = {p.name for p in (repo / "images").iterdir() if p.is_file() and p.suffix.lower() == ".png"}
    if actual != {r["filename"] for r in rows}:
        raise ValueError("Submitted PNGs differ from the archived manifest")
    exports = {}
    for row in rows:
        path = repo / "images" / row["filename"]
        if path.parent != repo / "images" or sha256(path) != row["sha256"]:
            raise ValueError(f"Export SHA-256 mismatch: {path.name}")
        exports[row["filename"]] = read_rgb(path)
    output.mkdir(parents=True, exist_ok=True)
    cases = []
    for row in rows:
        if row["kind"] != "ATTACKED":
            continue
        rec = outcomes.get(row["filename"])
        original_name = row["filename"].split("_to_", 1)[0] + ".png"
        if original_name not in exports:
            raise ValueError("Missing clean image for " + row["filename"])
        if rec is not None and (rec["source_label"] != row["original_label"]
                                or rec["intended_target"] != row["result_label"]):
            raise ValueError("Archived attack labels disagree: " + row["filename"])
        # Without archived attack parameters, check against the PDF bound (epsilon <= 8/255).
        eps = int(float(rec["epsilon_pixels"])) if rec is not None else 8
        stats, diff = evaluate_pair(exports[original_name], exports[row["filename"]], eps)
        key = (row["original_label"] + "_to_" + row["result_label"]).replace(" ", "-")
        name = key + "_difference_x10.png"
        archived = repo / MAPS / name
        if require_maps and not archived.is_file():
            raise ValueError("Missing archived difference map: " + name)
        if archived.is_file() and not np.array_equal(read_rgb(archived), diff):
            raise ValueError("Archived difference map disagrees with actual pixels: " + name)
        Image.fromarray(diff).save(output / name)
        cases.append(dict(case=key, clean=original_name, poisoned=row["filename"],
                          clean_sha256=sha256(repo / "images" / original_name),
                          poisoned_sha256=row["sha256"],
                          seed=int(rec["seed"]) if rec is not None else None,
                          steps=int(rec["steps"]) if rec is not None else None,
                          attack_parameters=("archived" if rec is not None else
                                             "not archived; checked against PDF bound 8/255"),
                          **stats,
                          archived_map_matches_pixels=archived.is_file(),
                          visual_review="Not established by this numerical audit"))
    if not cases:
        raise ValueError("No verified exported attack pairs")
    summary = {"status": "PASS", "verified_export_files": len(rows), "cases": cases,
               "scope": "Actual exported PNG pixels and historical SHA-256 provenance; no new YOLO inference or replay"}
    (output / "audit_summary.json").write_text(json.dumps(summary, indent=2) + "\n", encoding="utf-8")
    return summary


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--repo", type=Path, default=ROOT)
    parser.add_argument("--output", type=Path)
    parser.add_argument("--generate-only", action="store_true",
                        help="Allow absent archived maps; existing maps must still agree")
    args = parser.parse_args()
    repo = args.repo.resolve()
    output = args.output or repo / "python_code/results/submission_image_audit"
    try:
        result = audit(repo, output, require_maps=not args.generate_only)
    except (ValueError, OSError, KeyError) as exc:
        parser.exit(1, f"[FAIL] {exc}\n")
    print(json.dumps(result, indent=2))


if __name__ == "__main__":
    main()
