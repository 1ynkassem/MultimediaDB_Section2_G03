"""Read-only retrospective diagnosis evaluation on existing saved statuses.

IMPORTANT: This is NOT an independent accuracy estimate! It uses the same historical
clean/poisoned labels and images that were used during development. Only latest
verdict per image counts; REVIEW / INCONCLUSIVE are abstentions, not true negatives.
"""
from contextlib import closing
from datetime import datetime, timezone
from pathlib import Path
from collections import Counter
import sqlite3, csv, json, sys

DB = (Path(__file__).resolve().parents[2]/'java_code/database/mdip.sqlite')
OUT = (Path(__file__).resolve().parents[2]/'python_code/results/qa/diagnosis_review')


def score(rows):
    c=Counter()
    for row in rows:
        truth=row['status']
        verdict=str(row['verdict'] or '').upper().strip()
        if verdict in {'FLAGGED','NOT_FLAGGED'}:
            if truth=='poisoned' and verdict=='FLAGGED': key='TP'
            elif truth=='poisoned':key='FN'
            elif truth=='clean' and verdict=='FLAGGED':key='FP'
            else:key='TN'
        elif verdict in {'INCONCLUSIVE','REVIEW'}:
            key='ABSTAIN_' + truth.upper()
        else:key='UNKNOWN'
        row['evaluation']=key
        c[key]+=1
    tp,fp,tn,fn=(c[k] for k in ('TP','FP','TN','FN'))
    return {'counts':dict(c),
            'total_latest_diagnoses':len(rows),
            'decisive':tp+fp+tn+fn,
            'sensitivity_decisive':round(tp/(tp+fn),5) if tp+fn else None,
            'specificity_decisive':round(tn/(tn+fp),5) if tn+fp else None,
            'precision_flagged':round(tp/(tp+fp),5) if tp+fp else None,
            'abstentions':c['ABSTAIN_CLEAN']+c['ABSTAIN_POISONED']}


def main():
    if not DB.is_file():
        print(f'Missing {DB}. Initialise the database first.');return 2
    uri=f'file:{DB.resolve().as_posix()}?mode=ro'
    with closing(sqlite3.connect(uri, uri=True)) as conn:
        conn.row_factory=sqlite3.Row
        rows=[dict(x) for x in conn.execute('''
            SELECT i.id AS image_id, i.status AS status,
                   d.verdict AS verdict, d.id AS diagnosis_id
            FROM images i
            JOIN diagnoses d ON d.id = (
                SELECT MAX(id) FROM diagnoses WHERE image_id=i.id
            )
            WHERE i.status IN ('clean','poisoned')
            ORDER BY i.id
            ''')]
    metrics=score(rows)
    OUT.mkdir(parents=True,exist_ok=True)
    with (OUT/'latest_decisions.csv').open('w',encoding='utf-8-sig',newline='') as fp:
        w=csv.DictWriter(fp,fieldnames=['image_id','status','verdict','diagnosis_id','evaluation'])
        w.writeheader();w.writerows(rows)
    (OUT/'diagnosis_audit.json').write_text(json.dumps({
        'evaluated_at_utc':datetime.now(timezone.utc).isoformat(),
        'evaluation_type':'RETROSPECTIVE_DEVELOPMENT_LIBRARY_NOT_HOLDOUT',
        'metrics':metrics
    },indent=2),encoding='utf-8')
    summary=[
        '# Retrospective diagnosis audit — NOT an independent benchmark','',
        'Counts use only each image’s latest diagnosis. A saved `clean` or `poisoned` status is a database label, not independent blind annotation.',
        'Restored images are excluded. Inconclusive/review diagnoses are counted as abstentions, not false negatives or true negatives.',
        '', f"Diagnosed clean/poisoned images: {metrics['total_latest_diagnoses']}",
        '| Outcome | Number |','|---|---:|',
        *[f'| {k} | {metrics["counts"].get(k,0)} |' for k in ['TP','FP','TN','FN','ABSTAIN_CLEAN','ABSTAIN_POISONED','UNKNOWN']],
        '',f"Sensitivity among decisive labeled attacks: {metrics['sensitivity_decisive']}",
        f"Specificity among decisive labeled cleans: {metrics['specificity_decisive']}",
        f"Precision among FLAGGED decisions: {metrics['precision_flagged']}",
        '', '> Do not use these results as independent diagnosis precision/recall. Test a separate clean-control/attack dataset and document missing diagnoses.',
    ]
    (OUT/'diagnosis_audit.md').write_text('\n'.join(summary),encoding='utf-8')
    print(f'Retrospective latest-diagnosis counts: {metrics["counts"]}')
    print('Saved:',OUT/'diagnosis_audit.md')
    return 0

if __name__=='__main__':raise SystemExit(main())
