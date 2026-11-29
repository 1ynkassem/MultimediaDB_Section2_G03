"""Independent held-out image evaluation, using LOCAL YOLO model only.

Directory: data/qa_holdout/<ground_truth_class>/*.[png|jpg|jpeg|bmp|webp]
Never writes to MDIP SQLite. No weight downloading or network calls.

Usage: python evaluate_holdout.py --data data/qa_holdout
       python evaluate_holdout.py --data java_code/database/qa_holdout --model python_code/models/yolov8n.pt
"""
from __future__ import annotations
import argparse
import csv
import hashlib
import json
import math
import random
from collections import Counter, defaultdict
from datetime import datetime, timezone
from pathlib import Path

EXTS = {'.png', '.jpg', '.jpeg', '.bmp', '.webp'}
MODEL_CANDIDATES = [
    'python_code/models/yolov8n.pt', 'attack/attack/yolov8n.pt', 'attack/yolov8n.pt',
    'yolov8n.pt', 'detection/yolov8n.pt', 'models/yolov8n.pt',
]


def sha256(path: Path) -> str:
    h = hashlib.sha256()
    with path.open('rb') as fh:
        for part in iter(lambda: fh.read(1 << 20), b''):
            h.update(part)
    return h.hexdigest()


def find_model(spec: str) -> Path:
    if spec != 'auto':
        path = Path(spec)
        if not path.is_file():
            raise FileNotFoundError(f'Missing model: {path}. The tool never auto-downloads weights.')
        return path
    for spec in MODEL_CANDIDATES:
        path = Path(spec)
        if path.is_file():
            return path
    raise FileNotFoundError('Cannot locate a local yolov8n.pt. Use --model path/to/yolov8n.pt')


def scan_data(root: Path):
    if not root.is_dir():
        raise ValueError(f'Folder does not exist: {root}. Create label subfolders, add independent photos.')
    pairs = []
    for folder in sorted(p for p in root.iterdir() if p.is_dir()):
        label = folder.name.strip().lower()
        if not label:
            continue
        for f in sorted(folder.rglob('*')):
            if f.is_file() and f.suffix.lower() in EXTS:
                pairs.append((label, f))
    if not pairs:
        raise ValueError('No images in labeled folders. Evaluation is NOT complete.')
    return pairs


def all_metrics(rows: list[dict], supported: set[str], min_count: int, min_classes: int):
    active = [r for r in rows if r['supported_class']]
    tested_classes = sorted({r['true_label'] for r in active})
    by_label = {}
    for label in sorted({r['true_label'] for r in rows}):
        items = [r for r in rows if r['true_label'] == label]
        n = len(items)
        ok = sum(x['correct_accepted'] for x in items)
        covered = sum(x['accepted'] for x in items)
        failed = sum(bool(x['error']) for x in items)
        by_label[label] = {
            'n': n, 'supported_by_model': label in supported,
            'correct_accepted': ok, 'wrong_accepted': covered - ok,
            'abstentions': sum(x['outcome'] == 'ABSTAIN' for x in items),
            'file_or_inference_errors': failed,
            'coverage': round(covered/n, 5),
            'correct_per_all': round(ok/n, 5),
            'correct_given_accepted': round(ok/covered, 5) if covered else None,
        }
    n = len(active)
    good = sum(x['correct_accepted'] for x in active)
    covered = sum(x['accepted'] for x in active)
    bad = covered - good
    errors = sum(bool(x['error']) for x in rows)
    dupes = [x for x in rows if x['duplicate_sha256']]
    enough = (len(tested_classes) >= min_classes and
              all(by_label[x]['n'] >= min_count for x in tested_classes))
    return {
        'all_images': len(rows), 'supported_labeled_images': n,
        'unsupported_labeled_images': len(rows) - n,
        'supported_classes_tested': tested_classes,
        'supported_class_count': len(tested_classes),
        'correct_accepted_supported': good,
        'wrong_accepted_supported': bad,
        'accepted_supported': covered,
        'abstained_supported': sum(x['outcome'] == 'ABSTAIN' for x in active),
        'errors': errors, 'duplicate_exact_files': len(dupes),
        'supported_accuracy_all': round(good/n, 5) if n else None,
        'coverage_supported': round(covered/n, 5) if n else None,
        'accepted_accuracy_supported': round(good/covered, 5) if covered else None,
        'by_label': by_label,
        'protocol': {
            'minimum_supported_classes': min_classes,
            'minimum_images_per_class': min_count,
            'minimum_counts_met': enough,
            'independence_verified_by_human': False,
            'note': 'Exact SHA duplicates are checked; near-duplicates and label accuracy need human verification.'
        },
        'verdict': ('NEEDS_REVIEW' if errors or dupes else 'INSUFFICIENT_DATA' if not enough
                    else 'READY_FOR_HUMAN_REVIEW'),
    }


def output_files(out: Path, rows: list[dict], metrics: dict, params: dict):
    out.mkdir(parents=True, exist_ok=True)
    columns = ['file','true_label','supported_class','predicted_label','confidence',
               'accepted','correct_accepted','outcome','sha256','duplicate_sha256','error']
    with (out/'per_image.csv').open('w', newline='', encoding='utf-8-sig') as fp:
        w = csv.DictWriter(fp, fieldnames=columns)
        w.writeheader()
        w.writerows({k: r[k] for k in columns} for r in rows)
    target_labels = sorted({r['true_label'] for r in rows})
    pred_labels = sorted({r['predicted_label'] for r in rows if r['predicted_label']})
    cols = sorted(set(target_labels + pred_labels)) + ['ABSTAIN', 'ERROR']
    with (out/'confusion_matrix.csv').open('w', newline='', encoding='utf-8-sig') as fp:
        w = csv.writer(fp)
        w.writerow(['actual\\predicted', *cols])
        for actual in target_labels:
            counts = Counter((r['predicted_label'] if r['accepted'] else 'ABSTAIN') if not r['error'] else 'ERROR'
                             for r in rows if r['true_label'] == actual)
            w.writerow([actual, *(counts.get(x, 0) for x in cols)])
    (out/'results.json').write_text(json.dumps({'configuration': params, 'metrics': metrics}, indent=2), encoding='utf-8')
    lines = ['# MDIP Independent-image evaluation', '',
             '**Status:** ' + metrics['verdict'], '',
             '> No figures here are based on the existing 57-image library unless you deliberately put those images into this evaluation folder. Avoid that.', '',
             f"Images: {metrics['all_images']} | supported labels: {metrics['supported_labeled_images']} | unsupported labels: {metrics['unsupported_labeled_images']}",
             f"Supported image accuracy (correct and accepted / all supported images): {metrics['supported_accuracy_all']}",
             f"Accepted prediction accuracy (correct / accepted supported): {metrics['accepted_accuracy_supported']}",
             f"Coverage on supported labels: {metrics['coverage_supported']}",
             f"Wrong accepted: {metrics['wrong_accepted_supported']} | Abstentions: {metrics['abstained_supported']} | Errors: {metrics['errors']}",
             f"Exact duplicate files: {metrics['duplicate_exact_files']}", '',
             '| True class | n | Supported | Correct accepted | Wrong accepted | Abstain | Coverage |',
             '|---|---:|---|---:|---:|---:|---:|']
    for label, s in metrics['by_label'].items():
        lines.append(f"| {label} | {s['n']} | {s['supported_by_model']} | {s['correct_accepted']} | {s['wrong_accepted']} | {s['abstentions']} | {s['coverage']} |")
    lines += ['', '## Integrity & interpretation',
              '- Label folders must be manually checked; a folder name is not proof of ground truth.',
              '- Verify photos are truly **independent**, not the same scenes as prior attacks or database inputs.',
              '- Exact SHA-256 duplicate checking is implemented; visually similar/near duplicates still require review.',
              '- The model returns object detections; the **highest-confidence box** is used as a proxy for the expected object.',
              '- For multi-object images, this rule may misrepresent the intended target; choose single clear object images.',
              '- Unsupported ground-truth labels are described separately, not counted as supported-class errors.',
              '- A wrong accepted prediction is different from an abstention (no detection over threshold).',
              '- This is a clean-image baseline; attack success, anomaly precision/recall and restoration generalization need **separate** labeled experiments.',
              '- Never claim universal accuracy from a finite held-out set.', '']
    (out/'holdout_report.md').write_text('\n'.join(lines), encoding='utf-8')


def main(argv=None):
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument('--data', default='java_code/database/qa_holdout')
    ap.add_argument('--model', default='auto')
    ap.add_argument('--out', default='python_code/results/qa/holdout')
    ap.add_argument('--threshold', type=float, default=.60)
    ap.add_argument('--seed', type=int, default=42)
    ap.add_argument('--device', default='cpu')
    ap.add_argument('--min-per-class', type=int, default=10)
    ap.add_argument('--min-classes', type=int, default=6)
    args = ap.parse_args(argv)
    if not 0 < args.threshold <= 1:
        ap.error('threshold must be >0 and <=1')
    try:
        pairs = scan_data(Path(args.data))
        model_path = find_model(args.model)
    except (ValueError, FileNotFoundError) as exc:
        ap.error(str(exc))
    try:
        import numpy as np
        import torch
        from ultralytics import YOLO
        from PIL import Image
    except ImportError as exc:
        ap.error(f'Missing library: {exc}. Activate .venv first.')
    random.seed(args.seed)
    np.random.seed(args.seed % (2**32))
    torch.manual_seed(args.seed)
    model = YOLO(str(model_path))
    names = model.names if isinstance(model.names, dict) else dict(enumerate(model.names))
    names = {int(k): str(v).strip().lower() for k, v in names.items()}
    supported = set(names.values())
    seen = {}
    rows = []
    for truth, path in pairs:
        row = dict(file=str(path), true_label=truth, supported_class=truth in supported,
                   predicted_label='', confidence=0., accepted=False, correct_accepted=False,
                   outcome='ABSTAIN', sha256='', duplicate_sha256=False, error='')
        try:
            digest = sha256(path)
            row['sha256'] = digest
            row['duplicate_sha256'] = digest in seen
            seen.setdefault(digest, str(path))
            with Image.open(path) as image:
                image.verify()
            result = model.predict(source=str(path), imgsz=640, conf=.01,
                                   device=args.device, verbose=False)[0]
            boxes = result.boxes
            if boxes is not None and len(boxes):
                scores = boxes.conf.detach().cpu().tolist()
                index = max(range(len(scores)), key=scores.__getitem__)
                class_id = int(boxes.cls[index].item())
                confidence = float(scores[index])
                row['predicted_label'] = names.get(class_id, f'UNKNOWN_ID_{class_id}')
                row['confidence'] = round(confidence, 6)
                row['accepted'] = confidence >= args.threshold
                row['correct_accepted'] = row['accepted'] and row['predicted_label'] == truth
                row['outcome'] = 'CORRECT' if row['correct_accepted'] else 'WRONG' if row['accepted'] else 'ABSTAIN'
        except Exception as exc:
            row['error'] = f'{type(exc).__name__}: {exc}'
            row['outcome'] = 'ERROR'
        rows.append(row)
        print(f"{truth:>14}  {path.name[:24]:24}  {row['predicted_label']:>15}  conf={row['confidence']:.3f}  {row['outcome']}")
    metrics = all_metrics(rows, supported, args.min_per_class, args.min_classes)
    params = {'data': str(Path(args.data).resolve()), 'model': str(model_path.resolve()),
              'model_sha256': sha256(model_path),
              'threshold': args.threshold, 'device': args.device, 'seed': args.seed,
              'evaluated_utc': datetime.now(timezone.utc).isoformat()}
    output_files(Path(args.out), rows, metrics, params)
    print('\nRESULT:', metrics['verdict'])
    print('Wrote:', Path(args.out)/'holdout_report.md')
    if metrics['verdict'] != 'READY_FOR_HUMAN_REVIEW':
        print('Warning: not an independently verified final evaluation. Review dataset size, duplication, and errors.')
    return 1 if metrics['errors'] or metrics['duplicate_exact_files'] else 0

if __name__ == '__main__':
    raise SystemExit(main())
