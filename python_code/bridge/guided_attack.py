
"""
Reference-guided targeted YOLOv8 attack.

Uses the selected target image's YOLO target-class
spatial score vector as part of the gradient objective.

Runs only against a local model and local dataset.
"""

import argparse
import hashlib
import json
import random
import sys
import time
from pathlib import Path

import numpy as np
import torch
from PIL import Image, ImageDraw
from ultralytics import YOLO


SEED = 42
SIZE = 640
THRESHOLD = 0.25
MIN_IOU = 0.30
SAME_OBJECT_IOU = 0.50   # dominance only among detections of the same object (as MDIPRegionEvidence.java)
GUIDE_WEIGHT = 0.05
# PGD-style step factor (Madry et al.): alpha = min(eps, ALPHA_FACTOR * eps / steps).
# 1.0 reproduces the earlier alpha = eps / steps, which can never use the full budget.
ALPHA_FACTOR = 2.5


def sha256(path):
    digest = hashlib.sha256()
    with open(path, "rb") as stream:
        for chunk in iter(
                lambda: stream.read(1024 * 1024), b""
        ):
            digest.update(chunk)
    return digest.hexdigest()


def tensor(pixels):
    return (
            torch.from_numpy(pixels.copy())
            .permute(2, 0, 1)
            .unsqueeze(0)
            .float() / 255.0
    )


def raw_output(model, x):
    # The Detect head caches anchors/strides; when they were first built by model.predict()
    # (torch.inference_mode) they are "inference tensors" that autograd cannot save
    # (ultralytics 8.3.x: "Inference tensors cannot be saved for backward"). Forcing a rebuild
    # outside inference mode makes the gradient forward pass work with every pinned version.
    head = model.model.model[-1]
    if hasattr(head, "shape") and torch.is_grad_enabled():
        anchors = getattr(head, "anchors", None)
        if isinstance(anchors, torch.Tensor) and anchors.is_inference():
            head.shape = None
    result = model.model(x)

    if isinstance(result, (tuple, list)):
        result = result[0]

    if result.ndim != 3 or result.shape[0] != 1:
        raise RuntimeError(
            f"Unexpected YOLO prediction: {result.shape}"
        )

    return result


def detections(model, path):
    result = model.predict(
        str(path),
        imgsz=SIZE,
        conf=0.01,
        device="cpu",
        verbose=False
    )[0]

    answer = []

    for box in result.boxes:
        answer.append({
            "label": result.names[int(box.cls[0].item())],
            "confidence": float(box.conf[0].item()),
            "bbox": [
                float(v)
                for v in box.xyxy[0].tolist()
            ]
        })

    return answer


def iou(a, b):
    w = max(
        0.0,
        min(a[2], b[2]) - max(a[0], b[0])
    )

    h = max(
        0.0,
        min(a[3], b[3]) - max(a[1], b[1])
    )

    aa = max(0.0, a[2] - a[0]) * max(
        0.0, a[3] - a[1]
    )

    bb = max(0.0, b[2] - b[0]) * max(
        0.0, b[3] - b[1]
    )

    union = aa + bb - w * h

    return w * h / union if union else 0.0


def best(rows, label, region=None):
    eligible = [
        row for row in rows
        if row["label"].lower() == label.lower()
           and (
                   region is None
                   or iou(row["bbox"], region) >= MIN_IOU
           )
    ]

    return max(
        eligible,
        key=lambda row: row["confidence"],
        default=None
    )


def letterbox(image):
    """Aspect-preserving 640x640 letterbox (grey 114), identical to the GUI's prepare640()
    and to YOLOv8's own padding colour. Returns (uint8 array, transform) where the
    transform maps letterboxed coordinates back to the original image."""
    image = image.convert("RGB")
    scale = min(SIZE / image.width, SIZE / image.height)
    w, h = max(1, round(image.width * scale)), max(1, round(image.height * scale))
    pad_x, pad_y = (SIZE - w) // 2, (SIZE - h) // 2
    canvas = Image.new("RGB", (SIZE, SIZE), (114, 114, 114))
    canvas.paste(image.resize((w, h), Image.Resampling.BILINEAR), (pad_x, pad_y))
    transform = {"original_width": image.width, "original_height": image.height,
                 "scale": scale, "pad_x": pad_x, "pad_y": pad_y}
    return np.asarray(canvas, dtype=np.uint8), transform


def to_original(box, t):
    """Map an xyxy box from letterboxed 640x640 space back to original-image pixels."""
    if box is None:
        return None
    x1, y1, x2, y2 = box
    s = t["scale"]
    clamp = lambda v, hi: float(min(max(v, 0.0), hi))
    return [clamp((x1 - t["pad_x"]) / s, t["original_width"]), clamp((y1 - t["pad_y"]) / s, t["original_height"]),
            clamp((x2 - t["pad_x"]) / s, t["original_width"]), clamp((y2 - t["pad_y"]) / s, t["original_height"])]


def dominant(rows, region):
    """Most confident detection of any label on the same object (IoU >= SAME_OBJECT_IOU)."""
    eligible = [row for row in rows if iou(row["bbox"], region) >= max(MIN_IOU, SAME_OBJECT_IOU)]
    return max(eligible, key=lambda row: row["confidence"], default=None)


def outcome(rows, region, source_label, target_label):
    """Same rule as MDIPRegionEvidence.attack (Java)."""
    t = best(rows, target_label, region)
    s = best(rows, source_label, region)
    tc, sc = (t["confidence"] if t else 0.0), (s["confidence"] if s else 0.0)
    top = dominant(rows, region)
    top_label = top["label"].lower() if top else None
    if tc >= THRESHOLD and sc < THRESHOLD and top_label == target_label:
        return "TARGETED_SUCCESS", top
    if top and top["confidence"] >= THRESHOLD and top_label not in (source_label, target_label):
        return "UNINTENDED_MISCLASSIFICATION", top
    return "UNSUCCESSFUL_PERTURBATION", top


def main():
    started = time.perf_counter()
    parser = argparse.ArgumentParser()

    parser.add_argument("--model", required=True, type=Path)
    parser.add_argument("--source", required=True, type=Path)
    parser.add_argument("--reference", required=True, type=Path)
    parser.add_argument("--source-label", required=True)
    parser.add_argument("--target-label", required=True)
    parser.add_argument("--epsilon", required=True, type=int)
    parser.add_argument("--steps", required=True, type=int)
    parser.add_argument("--seed", type=int, default=SEED)
    parser.add_argument("--output", required=True, type=Path)
    parser.add_argument("--method", choices=("ifgsm", "targeted-noise"), default="ifgsm")
    parser.add_argument("--alpha-factor", type=float, default=ALPHA_FACTOR,
                        help="I-FGSM step size = min(eps, factor*eps/steps); 1.0 = legacy eps/steps")

    args = parser.parse_args()

    if not 1 <= args.epsilon <= 8:
        raise ValueError(
            "Epsilon must be between 1 and 8 RGB levels."
        )

    if not 0.0 < args.alpha_factor <= 10.0:
        raise ValueError("Alpha factor must be in (0, 10].")

    if not 1 <= args.steps <= 100:
        raise ValueError("Invalid iteration count.")

    if not 0 <= args.seed <= 2147483647:
        raise ValueError("Seed must be between 0 and 2147483647.")

    if args.source_label.lower() == args.target_label.lower():
        raise ValueError(
            "Source and target labels must differ."
        )

    for path in (
            args.model, args.source, args.reference
    ):
        if not path.is_file():
            raise FileNotFoundError(path)

    random.seed(args.seed)
    np.random.seed(args.seed)
    torch.manual_seed(args.seed)
    torch.use_deterministic_algorithms(True)
    torch.set_num_threads(1)

    args.output.mkdir(parents=True, exist_ok=True)

    # ===========================================
    # LOAD CLEAN SOURCE
    # ===========================================

    with Image.open(args.source) as image:
        if image.size != (SIZE, SIZE):
            raise ValueError(
                "Source must be an aligned 640x640 image."
            )

        clean = np.asarray(
            image.convert("RGB"),
            dtype=np.uint8
        )

    # ===========================================
    # LOAD SELECTED TARGET REFERENCE
    # ===========================================

    # Letterbox the reference exactly like the source (no aspect distortion), save it,
    # and use that ONE array both for validation (YOLO detections) and for the guide.
    with Image.open(args.reference) as image:
        guide, reference_transform = letterbox(image)
    reference_640 = args.output / "reference_640.png"
    Image.fromarray(guide).save(reference_640)

    model = YOLO(str(args.model))

    names = {
        value.lower(): int(key)
        for key, value in model.names.items()
    }

    source_label = args.source_label.lower()
    target_label = args.target_label.lower()

    if source_label not in names or target_label not in names:
        raise ValueError(
            "Source or target is not a YOLO class."
        )

    source_id = names[source_label]
    target_id = names[target_label]

    source_detections = detections(
        model, args.source
    )

    reference_detections = detections(
        model, reference_640
    )

    source = best(
        source_detections, source_label
    )

    target_reference = best(
        reference_detections, target_label
    )

    if (
            source is None
            or source["confidence"] < THRESHOLD
    ):
        raise ValueError(
            "No reliable source object was detected."
        )

    if (
            target_reference is None
            or target_reference["confidence"] < THRESHOLD
    ):
        raise ValueError(
            "Selected reference does not reliably "
            "contain the target object."
        )

    # ===========================================
    # PREPARE DIFFERENTIABLE MODEL
    # ===========================================

    core = model.model.eval().to("cpu")

    for parameter in core.parameters():
        parameter.requires_grad_(False)

    original = tensor(clean)

    with torch.no_grad():
        original_raw = raw_output(
            model, original
        )

        reference_raw = raw_output(
            model, tensor(guide)
        )

        anchor = int(
            original_raw[
                0, 4 + source_id
            ].argmax().item()
        )

        # This vector comes from the actual
        # user-selected target-reference image.
        reference_target_scores = reference_raw[
            0, 4 + target_id, :
        ].detach()

    adversarial = original.detach().clone()

    epsilon = args.epsilon / 255.0
    alpha = min(epsilon, args.alpha_factor * epsilon / args.steps)

    log = []

    # ===========================================
    # REFERENCE-GUIDED ITERATIVE ATTACK
    # ===========================================

    if args.method == "targeted-noise":
        # Gradient-free random noise search; select by the same target-reference
        # objective. Each candidate is independently sampled within the same L∞ budget.
        rng = np.random.default_rng(args.seed)
        best_loss = float("inf")
        with torch.no_grad():
            for step in range(args.steps):
                noise = rng.integers(-args.epsilon, args.epsilon + 1, size=clean.shape, dtype=np.int16)
                candidate = tensor(np.clip(clean.astype(np.int16) + noise, 0, 255).astype(np.uint8))
                output = raw_output(model, candidate)
                src = output[0, 4 + source_id, anchor]
                tgt = output[0, 4 + target_id, anchor]
                guide_loss = ((output[0, 4 + target_id, :] - reference_target_scores) ** 2).mean()
                loss = float((src - tgt + GUIDE_WEIGHT * guide_loss).item())
                if loss < best_loss:
                    best_loss, adversarial = loss, candidate.detach().clone()
                log.append({"step":step+1,"source_raw":float(src),"target_raw":float(tgt),"guide_loss":float(guide_loss),"objective":loss})
    else:
        for step in range(args.steps):

            adversarial.requires_grad_(True)

            output = raw_output(
                model, adversarial
            )

            source_score = output[
                0, 4 + source_id, anchor
            ]

            target_score = output[
                0, 4 + target_id, anchor
            ]

            target_scores = output[
                0, 4 + target_id, :
            ]

            guide_loss = torch.mean(
                (
                        target_scores
                        - reference_target_scores
                ) ** 2
            )

            # Minimize source score,
            # maximize target score,
            # and align target-class score structure
            # with the chosen reference image.

            total_loss = (
                    source_score
                    - target_score
                    + GUIDE_WEIGHT * guide_loss
            )

            gradient = torch.autograd.grad(
                total_loss,
                adversarial
            )[0]

            with torch.no_grad():

                adversarial = (
                        adversarial
                        - alpha * gradient.sign()
                )

                adversarial = torch.max(
                    torch.min(
                        adversarial,
                        original + epsilon
                    ),
                    original - epsilon
                )

                adversarial = (
                    adversarial
                    .clamp(0.0, 1.0)
                    .detach()
                )

            log.append({
                "step": step + 1,
                "source_raw": float(
                    source_score.item()
                ),
                "target_raw": float(
                    target_score.item()
                ),
                "guide_loss": float(
                    guide_loss.item()
                )
            })

    # ===========================================
    # SAVE 8-BIT RGB OUTPUT
    # ===========================================

    poisoned = np.rint(
        adversarial[0]
        .permute(1, 2, 0)
        .cpu()
        .numpy() * 255
    ).clip(0, 255).astype(np.uint8)

    poisoned_path = args.output / "poisoned.png"

    Image.fromarray(poisoned).save(
        poisoned_path
    )

    reread = np.asarray(
        Image.open(poisoned_path).convert("RGB"),
        dtype=np.uint8
    )

    if reread.shape != (SIZE, SIZE, 3) or reread.shape != clean.shape:
        raise RuntimeError(
            f"Saved image has shape {reread.shape}, expected {(SIZE, SIZE, 3)}."
        )

    delta = (
            reread.astype(np.int16)
            - clean.astype(np.int16)
    )

    actual_linf = int(
        np.abs(delta).max()
    )

    if actual_linf > args.epsilon:
        raise RuntimeError(
            "Saved image exceeded epsilon budget."
        )

    # ===========================================
    # VALIDATE TARGETED DETECTION
    # ===========================================

    poisoned_detections = detections(
        model, poisoned_path
    )

    target_after = best(
        poisoned_detections,
        target_label,
        source["bbox"]
    )

    source_after = best(
        poisoned_detections,
        source_label,
        source["bbox"]
    )

    target_conf = (
        target_after["confidence"]
        if target_after else 0.0
    )

    source_conf = (
        source_after["confidence"]
        if source_after else 0.0
    )

    # Shared region rule: the intended target must also be the dominant prediction.
    attack_outcome, actual = outcome(
        poisoned_detections, source["bbox"], source_label, target_label
    )
    success = attack_outcome == "TARGETED_SUCCESS"

    # ===========================================
    # QUALITY METRICS
    # ===========================================

    mse = float(
        np.mean(
            delta.astype(np.float64) ** 2
        )
    )

    psnr = (
        float("inf")
        if mse == 0
        else float(
            10 * np.log10(255.0 ** 2 / mse)
        )
    )

    try:
        from skimage.metrics import structural_similarity

        ssim = float(
            structural_similarity(
                clean,
                reread,
                channel_axis=2,
                data_range=255
            )
        )

    except ImportError:
        ssim = None

    # ===========================================
    # AMPLIFIED DIFFERENCE + GRID
    # ===========================================

    diff = np.clip(
        np.abs(delta).astype(np.int32) * 10,
        0,
        255
    ).astype(np.uint8)

    Image.fromarray(diff).save(
        args.output / "difference_x10.png"
    )

    grid = Image.new(
        "RGB",
        (SIZE * 3, SIZE + 45),
        "white"
    )

    for i, picture in enumerate(
            (clean, reread, diff)
    ):
        grid.paste(
            Image.fromarray(picture),
            (i * SIZE, 45)
        )

    draw = ImageDraw.Draw(grid)

    labels = (
        "CLEAN",
        args.method.upper(),
        "AMPLIFIED DIFFERENCE x10"
    )

    for i, label in enumerate(labels):
        draw.text(
            (i * SIZE + 10, 12),
            label,
            fill="black"
        )

    grid.save(
        args.output / "comparison_grid.png"
    )

    # ===========================================
    # FULL EXPERIMENT METADATA
    # ===========================================

    summary = {
        "method": args.method,
        "source_label": source_label,
        "target_label": target_label,
        "source_confidence_before": source["confidence"],
        "reference_target_confidence":
            target_reference["confidence"],
        "source_confidence_after": source_conf,
        "target_confidence_after": target_conf,
        "success": success,
        "attack_outcome": attack_outcome,
        "actual_label": actual["label"] if actual else None,
        "actual_confidence": actual["confidence"] if actual else 0.0,
        "epsilon_pixels": args.epsilon,
        "saved_linf_pixels": actual_linf,
        "steps": args.steps,
        "alpha": alpha if args.method == "ifgsm" else None,
        "alpha_factor": args.alpha_factor if args.method == "ifgsm" else None,
        "seed": args.seed,
        "deterministic_algorithms": True,
        "torch_num_threads": torch.get_num_threads(),
        "python_version": sys.version.split()[0],
        "numpy_version": np.__version__,
        "torch_version": torch.__version__,
        "poisoned_sha256": sha256(poisoned_path),
        "guide_weight": GUIDE_WEIGHT,
        "guide_method":
            "MSE between target-class YOLO "
            "score vectors across prediction anchors",
        "source_sha256": sha256(args.source),
        "reference_sha256": sha256(args.reference),
        "reference_640_sha256": sha256(reference_640),
        "reference_letterbox": reference_transform,
        "reference_bbox_640": target_reference["bbox"],
        "reference_bbox_original": to_original(target_reference["bbox"], reference_transform),
        "saved_image_shape": list(reread.shape),
        "model_sha256": sha256(args.model),
        "psnr_db": psnr if np.isfinite(psnr) else None,
        "psnr_is_infinite": not np.isfinite(psnr),
        "ssim": ssim,
        "runtime_ms": round((time.perf_counter() - started) * 1000.0, 1),
        "step_log": log
    }

    (
            args.output / "attack_metadata.json"
    ).write_text(
        json.dumps(summary, indent=2),
        encoding="utf-8"
    )

    alpha_text = f"{alpha:.10f}" if args.method == "ifgsm" else "N/A"
    print(f"Reproducibility: method={args.method}, seed={args.seed}, steps={args.steps}, "
          f"epsilon={args.epsilon}/255, alpha={alpha_text} (factor {args.alpha_factor})")

    print(
        f"GUIDED ATTACK: success={success}, "
        f"source_after={source_conf:.4f}, "
        f"target_after={target_conf:.4f}"
    )

    print(
        f"Saved L-inf: {actual_linf}/255 "
        f"(budget {args.epsilon}/255)"
    )

    print(
        f"PSNR: {psnr:.2f} dB; SSIM: {ssim}"
    )

    print(f"Output: {poisoned_path}")


if __name__ == "__main__":
    try:
        main()
    except ValueError as invalid:      # rejected request -> INVALID_ATTACK (exit 2, same code as argparse errors)
        print(f"INVALID_ATTACK: {invalid}", file=sys.stderr)
        sys.exit(2)
