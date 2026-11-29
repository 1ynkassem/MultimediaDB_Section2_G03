"""Prepare blinded, leave-source-out anomaly cases and score real Java/YOLO output.
The labeled holdout photos are from the supplied licensed dataset. Historical attacks
are selected only if their target flip was verified; at most one per unique source.
No new attack is generated and no SQLite records are written.
"""
import argparse,csv,hashlib,json,sqlite3,subprocess,sys
from pathlib import Path
ROOT=Path(__file__).resolve().parents[2];OUT=ROOT/'python_code/results/qa/unseen_anomalies'
VERDICTS={'FLAGGED','NOT_FLAGGED','REVIEW','INCONCLUSIVE','ERROR'}
STATUSES={'CLEAN','POISONED'}
NO_CASES_MESSAGE=('No evaluation cases are available. Provide labelled clean test photos in '
                  'java_code/database/qa_holdout/<label>/ and/or run verified targeted attacks (guided_attack_runs.'
                  'verified_target_flip = 1), then rerun. No accuracy, precision, recall or F1 is reported '
                  'for an empty dataset.')


def digest(p):
    return hashlib.sha256(Path(p).read_bytes()).hexdigest()


def open_database():
    path=ROOT/'java_code/database/mdip.sqlite'
    if not path.is_file():   # sqlite3.connect would silently create an empty database
        raise SystemExit(f'Database not found: {path}. Run the GUI or MDIPDatabase init first.')
    return sqlite3.connect(path)


def prepare():
    OUT.mkdir(parents=True,exist_ok=True);cases=[];seen=set();skipped=[]
    db=open_database()
    try:
        stored={r[0] for r in db.execute('SELECT sha256 FROM images')}
        for f in sorted((ROOT/'java_code/database/qa_holdout').glob('*/*')):
            if f.suffix.lower() not in {'.jpg','.jpeg','.png','.bmp','.webp'}:continue
            try:h=digest(f)
            except OSError as e:skipped.append(f'{f}: {e}');continue
            if h in seen or h in stored:continue
            seen.add(h);cases.append((f'clean_{len(cases)+1:03d}',str(f.relative_to(ROOT)),'-','CLEAN',f.parent.name))
        try:
            attacks=db.execute('''SELECT s.file_path,p.file_path,s.known_label FROM guided_attack_runs g JOIN images s ON s.id=g.source_image_id JOIN images p ON p.id=g.poisoned_image_id WHERE g.verified_target_flip=1 ORDER BY g.id''').fetchall()
        except sqlite3.OperationalError:
            attacks=[]   # no attack has been run yet: table does not exist
        for source,poison,label in attacks:
            if not (ROOT/source).is_file() or not (ROOT/poison).is_file():
                skipped.append(f'missing image file for attack {poison}');continue
            h=digest(ROOT/source)
            if h in seen:continue
            seen.add(h);cases.append((f'attack_{len(cases)+1:03d}',poison,source,'POISONED',label))
    finally:
        db.close()
    with (OUT/'manifest.tsv').open('w',encoding='utf-8') as f:
        for row in cases:f.write('\t'.join(row[:3])+'\n')
    with (OUT/'ground_truth.csv').open('w',newline='',encoding='utf-8') as f:w=csv.writer(f);w.writerow(['case_id','path','excluded_source','status','source_label']);w.writerows(cases)
    for msg in skipped:print('SKIPPED:',msg)
    print(f'Prepared {len(cases)} cases: {sum(r[3]=="CLEAN" for r in cases)} clean, {sum(r[3]=="POISONED" for r in cases)} verified historical attacks from distinct source hashes.')
    return cases


def compute_metrics(truth,pred):
    """Pure scoring. truth: {case_id: {'status': CLEAN|POISONED, ...}};
    pred: {case_id: {'verdict': ...}}. Returns (result, per_case_rows).
    Never invents a metric: undefined ratios are None and an empty set reports no metrics."""
    if not truth:
        return {'status':'NO_CASES','message':NO_CASES_MESSAGE,'cases':0},[]
    missing=sorted(set(truth)-set(pred));unexpected=sorted(set(pred)-set(truth))
    if missing or unexpected:
        raise ValueError(f'Incomplete or unexpected case IDs; no final score (missing {missing[:5]}, unexpected {unexpected[:5]}).')
    counts={k:0 for k in ['TP','TN','FP','FN','ABSTAIN_POSITIVE','ABSTAIN_NEGATIVE','ERROR_POSITIVE','ERROR_NEGATIVE']}
    rows=[];invalid=[]
    for k,t in truth.items():
        status=str(t.get('status','')).strip().upper()
        verdict=str(pred[k].get('verdict','')).strip().upper()
        if status not in STATUSES:invalid.append(f'{k}: invalid ground-truth status {status!r}');continue
        if verdict not in VERDICTS:verdict='ERROR'   # unknown/missing verdict counts as an error, never as correct
        positive=status=='POISONED'
        if verdict=='FLAGGED':c='TP' if positive else 'FP'
        elif verdict=='NOT_FLAGGED':c='FN' if positive else 'TN'
        else:c=('ERROR_' if verdict=='ERROR' else 'ABSTAIN_')+('POSITIVE' if positive else 'NEGATIVE')
        counts[c]+=1;rows.append({**t,**pred[k],'verdict':verdict,'outcome':c})
    if not rows:
        return {'status':'NO_VALID_CASES','message':'All cases were invalid; no metrics reported.','invalid_records':invalid,'cases':0},[]
    tp,tn,fp,fn=(counts[x] for x in ['TP','TN','FP','FN'])
    pos=tp+fn+counts['ABSTAIN_POSITIVE']+counts['ERROR_POSITIVE'];neg=tn+fp+counts['ABSTAIN_NEGATIVE']+counts['ERROR_NEGATIVE']
    div=lambda a,b:a/b if b else None   # undefined -> None, never a fabricated 0 or 1
    precision=div(tp,tp+fp);recall=div(tp,pos)
    f1=None if precision is None or recall is None else (2*precision*recall/(precision+recall) if precision+recall else 0.0)
    result={'status':'OK','cases':len(rows),'counts':counts,'precision':precision,'recall_all_positives':recall,'f1':f1,
            'specificity_all_negatives':div(tn,neg),'coverage':div(tp+tn+fp+fn,pos+neg),'accuracy_all_cases':div(tp+tn,pos+neg),
            'invalid_records':invalid,
            'scope':'Retrospective known successful attacks with source excluded from gallery; independent supplied clean photos; not newly crafted held-out attacks. Color-histogram source exclusion is a conservative near-duplicate proxy.'}
    return result,rows


def read_table(path,delimiter=','):
    if not path.is_file():
        raise SystemExit(f'Missing file: {path}. Run without --score-only first.')
    with path.open(newline='',encoding='utf-8') as f:
        return {r['case_id']:r for r in csv.DictReader(f,delimiter=delimiter) if r.get('case_id')}


def score():
    OUT.mkdir(parents=True,exist_ok=True)
    truth=read_table(OUT/'ground_truth.csv')
    pred=read_table(OUT/'predictions.tsv','\t') if truth else {}
    result,rows=compute_metrics(truth,pred)
    (OUT/'metrics.json').write_text(json.dumps(result,indent=2),encoding='utf-8')
    if result['status']!='OK':
        print(result['message']);return result
    print(json.dumps(result,indent=2))
    with (OUT/'per_case.csv').open('w',newline='',encoding='utf-8') as f:
        fields=list(dict.fromkeys(k for r in rows for k in r))
        w=csv.DictWriter(f,fieldnames=fields);w.writeheader();w.writerows(rows)
    return result


def main():
    p=argparse.ArgumentParser();p.add_argument('--prepare-only',action='store_true');p.add_argument('--score-only',action='store_true');args=p.parse_args()
    if args.score_only:score();return
    cases=prepare()
    if args.prepare_only:return
    if not cases:
        OUT.mkdir(parents=True,exist_ok=True)
        (OUT/'metrics.json').write_text(json.dumps({'status':'NO_CASES','message':NO_CASES_MESSAGE,'cases':0},indent=2),encoding='utf-8')
        print(NO_CASES_MESSAGE);return
    import shutil
    mvn=shutil.which('mvn') or shutil.which('mvn.cmd')
    if not mvn:raise SystemExit('Maven not installed. Install Maven and rerun; no results fabricated.')
    subprocess.run([mvn,'-f','java_code/pom.xml','compile','exec:java','-Dexec.mainClass=MDIPDiagnosis','-Dexec.args=evaluate-unseen python_code/results/qa/unseen_anomalies/manifest.tsv python_code/results/qa/unseen_anomalies/predictions.tsv'],cwd=ROOT,check=True)
    score()
if __name__=='__main__':main()
