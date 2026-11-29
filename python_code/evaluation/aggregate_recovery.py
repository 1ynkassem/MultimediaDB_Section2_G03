"""Recovery parameter study (Part 2) from REAL recorded runs; no invented results.

Primary benchmark: only attacks whose guided run is a verified TARGETED_SUCCESS (region rule,
see MDIPRegionEvidence.java). For each such attack the newest COMPLETE processing run that
contains a filter sweep is used (legacy results/java/sweep/image_<id>/ as a fallback).
All configurations are compared on the SAME eligible image set (the common cohort);
images missing a configuration are listed in recovery_exclusions.csv.
Attacks that are not verified are processed experimentally and reported separately.

Outputs (results/qa/revised_release/, previous outputs of this script are removed first):
  attack_outcomes.csv, recovery_per_image.csv, recovery_summary.csv (consolidated),
  common_cohort_summary.csv, recovery_experimental_unverified.csv, recovery_exclusions.csv,
  contour_summary.csv, operating_point.json, run_info.json
"""
from contextlib import closing
import csv, hashlib, json, re, sqlite3, statistics
from collections import defaultdict
from datetime import datetime, timezone
from pathlib import Path

import numpy as np
from PIL import Image
from skimage.metrics import peak_signal_noise_ratio, structural_similarity

ROOT = Path(__file__).resolve().parents[2]   # repository root (java_code/, python_code/, images/)
OUT = ROOT / 'python_code/results/qa/revised_release'
OUTPUTS = ('attack_outcomes.csv', 'recovery_per_image.csv', 'recovery_summary.csv', 'common_cohort_summary.csv',
           'recovery_experimental_unverified.csv', 'recovery_exclusions.csv', 'contour_summary.csv',
           'operating_point.json', 'run_info.json')
RECOVER_MIN = SUPPRESS_MAX = 0.25; MIN_IOU = 0.30; SAME_OBJECT_IOU = 0.50   # same defaults as MDIPRegionEvidence.java
FILTERS = ('gaussian_k3_s0.70.png', 'gaussian_k3_s1.20.png', 'gaussian_k5_s0.70.png', 'gaussian_k5_s1.20.png',
           'median_k3.png', 'median_k5.png', 'median_k7.png', 'bilateral_k5.png')


def records(path):
    with path.open(encoding='utf-8-sig', newline='') as f:
        return list(csv.DictReader(f))


def save(path, rows):
    if not rows:
        path.unlink(missing_ok=True); return
    fields = list(dict.fromkeys(k for r in rows for k in r))
    with path.open('w', encoding='utf-8', newline='') as f:
        w = csv.DictWriter(f, fieldnames=fields); w.writeheader(); w.writerows(rows)


def iou(a, b):
    w = max(0.0, min(a[2], b[2]) - max(a[0], b[0])); h = max(0.0, min(a[3], b[3]) - max(a[1], b[1])); inter = w * h
    u = max(0, a[2] - a[0]) * max(0, a[3] - a[1]) + max(0, b[2] - b[0]) * max(0, b[3] - b[1]) - inter
    return inter / u if u > 0 else 0.0


def table_exists(c, name):
    return c.execute("SELECT 1 FROM sqlite_master WHERE type='table' AND name=?", (name,)).fetchone() is not None


def boxes(c, image_id):
    # Older databases may store detections without boxes: then no region evidence exists.
    if not {'x1', 'y1', 'x2', 'y2'} <= {r[1] for r in c.execute('PRAGMA table_info(detections)')}:
        return []
    return [(r[0].lower(), r[1], (r[2], r[3], r[4], r[5])) for r in
            c.execute('SELECT label,confidence,x1,y1,x2,y2 FROM detections WHERE image_id=? AND x1 IS NOT NULL', (image_id,))]


def attack_outcome(c, poisoned_id, parent_id, source, target, g):
    """Outcome in the clean object's region; the recorded v4+ outcome wins when present."""
    source, target = (source or '').lower(), (target or '').lower()
    clean = [b for b in boxes(c, parent_id) if b[0] == source]
    if not clean:
        return 'UNKNOWN_NO_CLEAN_ANCHOR', '', 0.0
    anchor = max(clean, key=lambda b: b[1])[2]
    region = [b for b in boxes(c, poisoned_id) if iou(b[2], anchor) >= MIN_IOU]
    top = max((b for b in region if iou(b[2], anchor) >= SAME_OBJECT_IOU), key=lambda b: b[1], default=None)
    conf = lambda L: max([b[1] for b in region if b[0] == L], default=0.0)
    if g is not None and 'attack_outcome' in g.keys() and g['attack_outcome']:
        outcome = g['attack_outcome']
    elif conf(target) >= RECOVER_MIN and conf(source) < SUPPRESS_MAX and top and top[0] == target:
        outcome = 'TARGETED_SUCCESS'
    elif top and top[1] >= RECOVER_MIN and top[0] not in (source, target):
        outcome = 'UNINTENDED_MISCLASSIFICATION'
    else:
        outcome = 'UNSUCCESSFUL_PERTURBATION'
    return outcome, (top[0] if top else ''), (round(top[1], 6) if top else 0.0)


def latest_sweep(c, poisoned_id):
    """(run_dir, sweep_csv, run_id) of the newest COMPLETE run with a sweep, else legacy, else None."""
    if table_exists(c, 'processing_runs'):
        for run_id, run_dir in c.execute("SELECT run_id, run_dir FROM processing_runs WHERE source_image_id=? "
                                         "AND status='COMPLETE' ORDER BY created_utc DESC, run_id DESC", (poisoned_id,)):
            d = ROOT / run_dir
            if (d / 'filter_sweep.csv').is_file() and (d / 'run_manifest.json').is_file():
                if json.loads((d / 'run_manifest.json').read_text(encoding='utf-8')).get('status') == 'COMPLETE':
                    return d, d / 'filter_sweep.csv', run_id
    legacy = ROOT / f'java_code/results/sweep/image_{poisoned_id}/filter_sweep.csv'
    return (None, legacy, 'legacy') if legacy.is_file() else None


def filter_params(name):
    m = re.match(r'(gaussian|median|bilateral)_k(\d+)(?:_s([0-9.]+))?\.png$', name)
    if not m:
        return dict(family='', kernel='', sigma='')
    fam, k, s = m.groups()
    sigma = s if s else ('space=2;color=30' if fam == 'bilateral' else '')
    return dict(family=fam, kernel=f'{k}x{k}', sigma=sigma)


def mean_sd(values):
    vals = [v for v in values if v is not None]
    if not vals:
        return '', ''
    return round(statistics.mean(vals), 6), (round(statistics.stdev(vals), 6) if len(vals) >= 3 else '')


def runtimes(run_dir):
    f = None if run_dir is None else run_dir / 'filter_runtime.csv'
    if f is None or not f.is_file():
        return {}
    return {r['pipeline'] + '.png': float(r['runtime_ms']) for r in records(f)}


def sample_label(n):
    return ('NO_DATA' if n == 0 else 'DESCRIPTIVE_SINGLE_EXPERIMENT' if n == 1
            else 'DESCRIPTIVE_SMALL_SAMPLE' if n < 5 else 'SAMPLE')


def main():
    OUT.mkdir(parents=True, exist_ok=True)
    for name in OUTPUTS:                       # never leave stale results from an earlier execution
        (OUT / name).unlink(missing_ok=True)
    db_path = ROOT / 'java_code/database/mdip.sqlite'
    if not db_path.is_file():
        raise SystemExit(f'Database not found: {db_path}')
    with closing(sqlite3.connect(db_path)) as c:
        c.row_factory = sqlite3.Row
        details, experimental, excluded, attempts, contour_rows = [], [], [], [], []
        seen = set()
        for r in c.execute('SELECT a.*,i.parent_id,i.file_path FROM attacks a JOIN images i ON i.id=a.image_id ORDER BY i.id'):
            g = c.execute('SELECT * FROM guided_attack_runs WHERE poisoned_image_id=? ORDER BY id DESC LIMIT 1',
                          (r['image_id'],)).fetchone() if table_exists(c, 'guided_attack_runs') else None
            truth = c.execute('SELECT known_label,file_path FROM images WHERE id=?', (r['parent_id'],)).fetchone()
            if not truth:
                continue
            outcome, actual, actual_conf = attack_outcome(c, r['image_id'], r['parent_id'], truth['known_label'],
                                                          r['target_label'], g)
            verified = bool(g['verified_target_flip']) if g else False
            if outcome.startswith('UNKNOWN'):      # no region evidence (old DB): the recorded verification decides
                outcome = 'TARGETED_SUCCESS' if verified else 'NOT_VERIFIED'
            success = verified and outcome == 'TARGETED_SUCCESS'
            attempts.append(dict(image_id=r['image_id'], source_label=truth['known_label'], intended_target=r['target_label'],
                                 actual_region_label=actual, actual_region_confidence=actual_conf, attack_outcome=outcome,
                                 target_verified=success, seed=r['seed'], steps=r['steps'], epsilon_pixels=r['epsilon_pixels']))
            found = latest_sweep(c, r['image_id'])
            if found is None:
                excluded.append(dict(image_id=r['image_id'], reason='no complete processing run with a filter sweep'))
                continue
            run_dir, sweep, run_id = found
            rows = records(sweep)
            if not success:
                excluded.append(dict(image_id=r['image_id'], reason=f'targeted attack not verified ({outcome}); experimental only'))
                for row in rows:
                    experimental.append(dict(image_id=r['image_id'], run_id=run_id, attack_outcome=outcome,
                                             intended_target=r['target_label'], actual_region_label=actual,
                                             filter=row['filter'], recovery_status=row['recovery_status'],
                                             correct_confidence=row['correct_label_confidence'],
                                             wrong_confidence=row['wrong_label_confidence']))
                continue
            clean_file, poison_file = ROOT / truth['file_path'], ROOT / r['file_path']
            key = hashlib.sha256(poison_file.read_bytes()).hexdigest()
            if key in seen:
                excluded.append(dict(image_id=r['image_id'], reason='identical poisoned image already included')); continue
            seen.add(key)
            folder = run_dir if run_dir is not None else ROOT / 'java_code/results/defense' / poison_file.stem
            clean_arr = np.asarray(Image.open(clean_file).convert('RGB'))
            times = runtimes(run_dir)
            present = set()
            for row in rows:
                file = folder / row['filter']
                if not file.is_file():
                    excluded.append(dict(image_id=r['image_id'], reason=f'missing filter output {row["filter"]} in run {run_id}'))
                    continue
                restored = np.asarray(Image.open(file).convert('RGB'))
                if clean_arr.shape != restored.shape:
                    excluded.append(dict(image_id=r['image_id'], reason=f'shape mismatch {row["filter"]}')); continue
                present.add(row['filter'])
                details.append(dict(image_id=r['image_id'], source_image_id=r['parent_id'], run_id=run_id, filter=row['filter'],
                                    recovery_status=row['recovery_status'], correct_confidence=row['correct_label_confidence'],
                                    wrong_confidence=row['wrong_label_confidence'], dominant_label=row.get('dominant_label', ''),
                                    psnr_db=round(float(peak_signal_noise_ratio(clean_arr, restored, data_range=255)), 6),
                                    ssim=round(float(structural_similarity(clean_arr, restored, channel_axis=2, data_range=255)), 6),
                                    runtime_ms=times.get(row['filter'])))
            for missing in sorted(set(FILTERS) - present):
                excluded.append(dict(image_id=r['image_id'], reason=f'configuration {missing} not available in run {run_id}'))
            study = None if run_dir is None else run_dir / 'contour_study.csv'
            if study is not None and study.is_file():
                for row in records(study):
                    contour_rows.append(dict(image_id=r['image_id'], **row))

    # ---- consolidated summary (all eligible rows per configuration) and common cohort
    grouped = defaultdict(list)
    for d in details:
        grouped[d['filter']].append(d)
    images_per_filter = {f: {d['image_id'] for d in rows} for f, rows in grouped.items()}
    cohort = set.intersection(*images_per_filter.values()) if len(images_per_filter) == len(FILTERS) else set()
    summary, comparable = [], []
    for name in sorted(grouped):
        rows = grouped[name]; n = len(rows); rec = sum(x['recovery_status'] == 'RECOVERED' for x in rows)
        mp, sp = mean_sd([x['psnr_db'] for x in rows]); ms, ss = mean_sd([x['ssim'] for x in rows])
        mt, st = mean_sd([x['runtime_ms'] for x in rows])
        summary.append(dict(filter=name, **filter_params(name), eligible_experiments=n, successful_recoveries=rec,
                            recovery_rate=round(rec / n, 6), mean_psnr_db=mp, sd_psnr_db=sp, mean_ssim=ms, sd_ssim=ss,
                            mean_runtime_ms=mt, sd_runtime_ms=st, sample=sample_label(n)))
        coh = [x for x in rows if x['image_id'] in cohort]
        if coh:
            rec_c = sum(x['recovery_status'] == 'RECOVERED' for x in coh)
            comparable.append(dict(filter=name, **filter_params(name), cohort_size=len(coh), successful_recoveries=rec_c,
                                   recovery_rate=round(rec_c / len(coh), 6),
                                   mean_ssim=round(statistics.mean(x['ssim'] for x in coh), 6),
                                   mean_psnr_db=round(statistics.mean(x['psnr_db'] for x in coh), 6)))
    # ---- contour summary
    cgroups = defaultdict(list)
    for row in contour_rows:
        cgroups[(row['detector'], row['source'], row['stage'])].append(row)
    contour_summary = []
    for (det, src, stg), rows in sorted(cgroups.items()):
        num = lambda k: [float(x[k]) for x in rows if x.get(k) not in (None, '')]
        contour_summary.append(dict(detector=det, source=src, stage=stg, images=len(rows),
                                    mean_precision=mean_sd(num('precision'))[0], mean_recall=mean_sd(num('recall'))[0],
                                    mean_f1=mean_sd(num('f1'))[0], sd_f1=mean_sd(num('f1'))[1], mean_iou=mean_sd(num('iou'))[0],
                                    mean_f1_tol1=mean_sd(num('f1_tol1'))[0]))
    # ---- operating point (documented trade-off) and Pareto front
    best, pareto = None, []
    if comparable:
        best = max(comparable, key=lambda r: (r['recovery_rate'], r['mean_ssim']))
        pareto = [r['filter'] for r in comparable
                  if not any(o['recovery_rate'] >= r['recovery_rate'] and o['mean_ssim'] >= r['mean_ssim']
                             and (o['recovery_rate'] > r['recovery_rate'] or o['mean_ssim'] > r['mean_ssim'])
                             for o in comparable)]
    n_cohort = len(cohort)
    for name, rows in (('attack_outcomes.csv', attempts), ('recovery_per_image.csv', details),
                       ('recovery_exclusions.csv', excluded), ('recovery_summary.csv', summary),
                       ('common_cohort_summary.csv', comparable), ('recovery_experimental_unverified.csv', experimental),
                       ('contour_summary.csv', contour_summary)):
        save(OUT / name, rows)
    (OUT / 'operating_point.json').write_text(json.dumps({
        'criterion': 'maximum recovery rate on the common cohort; ties broken by maximum mean SSIM to the clean '
                     'original (gentlest filter that still removes the attack). The Pareto front lists every '
                     'configuration not dominated in (recovery rate, mean SSIM).',
        'selected': best, 'pareto_front': pareto, 'common_cohort_images': sorted(cohort),
        'sample': sample_label(n_cohort),
        'note': ('No eligible verified sweeps: no operating point is reported.' if not best else
                 'Descriptive result on a small development set; validate on held-out cases before generalising.')},
        indent=2), encoding='utf-8')
    (OUT / 'run_info.json').write_text(json.dumps({
        'generated_utc': datetime.now(timezone.utc).isoformat(), 'database_sha256': hashlib.sha256(db_path.read_bytes()).hexdigest(),
        'verified_attacks_in_benchmark': len({d['image_id'] for d in details}), 'common_cohort': n_cohort,
        'experimental_attacks': len({e['image_id'] for e in experimental}), 'attempts': len(attempts)}, indent=2), encoding='utf-8')
    counts = defaultdict(int)
    for a in attempts:
        counts[a['attack_outcome']] += 1
    print('Attack outcomes:', dict(counts) or 'none recorded')
    print(f'Verified targeted attacks in recovery statistics: {len({d["image_id"] for d in details})}; '
          f'common cohort: {n_cohort}; experimental (excluded) sweeps: {len({e["image_id"] for e in experimental})}')
    print('Operating point:', best['filter'] if best else 'none (no eligible data)', '|', sample_label(n_cohort))


if __name__ == '__main__':
    main()
