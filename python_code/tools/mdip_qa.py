#!/usr/bin/env python3
"""MDIP non-destructive quality gate. Python 3.10+, Pillow; NumPy optional.
Run anywhere in the repository: python python_code/tools/mdip_qa.py --deep
Only writes reports under results/qa; opens SQLite in READ-ONLY mode.
"""
from __future__ import annotations
import sys as _sys
from pathlib import Path as _P
_sys.path.insert(0, str(_P(__file__).resolve().parents[1]))
from mdip_paths import find_repo  # noqa: E402
import argparse, collections, hashlib, json, math, os, sqlite3, struct, sys
from contextlib import closing
from datetime import datetime, timezone
from pathlib import Path
from urllib.parse import quote

VALID_STATUS = {'clean', 'poisoned', 'restored', 'flagged'}
VALID_VERDICT = {'FLAGGED', 'REVIEW', 'NOT_FLAGGED', 'INCONCLUSIVE'}
REQUIRED = {
    'images': {'id', 'file_path', 'status', 'known_label', 'parent_id'},
    'detections': {'image_id', 'label', 'confidence', 'x1', 'y1', 'x2', 'y2'},
    'descriptors': {'image_id', 'bins', 'width', 'height'},
    'diagnoses': {'image_id', 'verdict'},
    'attacks': set(),
}

class Audit:
    def __init__(self, root: Path, deep=False, limit=0):
        self.root = root.resolve()
        self.dbpath = self.root / 'java_code' / 'database' / 'mdip.sqlite'
        self.deep, self.limit = deep, limit
        self.results = []
        self.tables = set()
        self.schema = {}
        self.images = {}
        self.top = {}
        self.stats = {}

    def add(self, kind, title, detail=''):
        assert kind in ('PASS', 'WARN', 'FAIL', 'INFO')
        row = {'status': kind, 'test': title, 'detail': str(detail)}
        self.results.append(row)
        print(f'[{kind}] {title}' + (f': {detail}' if detail else ''))

    def query(self, sql, values=()):
        return self.conn.execute(sql, values).fetchall()

    def has(self, table, *cols):
        return table in self.tables and set(cols).issubset(self.schema[table])

    def run(self):
        if not self.dbpath.is_file():
            self.add('FAIL', 'SQLite file exists', str(self.dbpath)); return self
        from PIL import Image
        self.Image = Image
        uri = self.dbpath.as_uri() + '?mode=ro'
        with closing(sqlite3.connect(uri, uri=True, timeout=15)) as self.conn:
            self.conn.row_factory = sqlite3.Row
            check = self.query('PRAGMA quick_check')
            self.add('PASS' if len(check)==1 and check[0][0]=='ok' else 'FAIL',
                     'SQLite quick_check', [x[0] for x in check][:5])
            fks = self.query('PRAGMA foreign_key_check')
            self.add('PASS' if not fks else 'FAIL', 'Foreign key integrity', f'{len(fks)} violations')
            self.tables = {r[0] for r in self.query("SELECT name FROM sqlite_master WHERE type='table'")}
            self.schema = {name: {r[1] for r in self.query('PRAGMA table_info("'+name.replace('"','')+'")')}
                           for name in self.tables}
            self.test_schema()
            self.test_images()
            self.test_relationships()
            self.test_detections()
            self.test_descriptors()
            self.test_diagnosis()
            self.test_filter_logs()
            self.test_attack_metadata()
            self.test_label_audit()
            self.test_accuracy()
            if self.deep:
                self.test_pixel_pairs()
        return self

    def test_schema(self):
        for name, columns in REQUIRED.items():
            if name not in self.tables:
                self.add('FAIL', f'SQLite table {name}', 'missing')
            else:
                missing = columns - self.schema[name]
                self.add('FAIL' if missing else 'PASS', f'SQLite table {name}',
                         f'missing columns {sorted(missing)}' if missing else 'present')
        for name in ('processing_events', 'filter_log', 'detection_runs', 'gui_auto_label_audit'):
            self.add('INFO', f'Optional table {name}', 'present' if name in self.tables else 'absent')

    def path(self, raw):
        p = Path(str(raw))
        return p if p.is_absolute() else self.root / p

    def test_images(self):
        if not self.has('images', 'id','file_path','status','parent_id'): return
        problems=[]; unsupported=[]; statuses=collections.Counter()
        for r in self.query('SELECT id,file_path,status,known_label,parent_id FROM images'):
            id=int(r['id']); self.images[id]=dict(r)
            stat=(r['status'] or '').lower(); statuses[stat]+=1
            if stat not in VALID_STATUS: problems.append(f'{id}: invalid status {stat!r}')
            f=self.path(r['file_path']);
            if not f.is_file(): problems.append(f'{id}: missing file {f}'); continue
            try:
                with self.Image.open(f) as im:
                    im.verify()
                with self.Image.open(f) as im:
                    self.images[id]['size'] = im.size
                    self.images[id]['mode'] = im.mode
                    if im.mode not in ('RGB','RGBA','L','P','I;16','I'):
                        unsupported.append(f'{id}: {im.mode}')
            except Exception as e: problems.append(f'{id}: unreadable ({e})')
        self.stats['image_count']=len(self.images)
        self.stats['status_counts']=dict(statuses)
        self.add('FAIL' if problems else 'PASS', 'Stored image paths / readability / statuses',
                 f'{len(self.images)} images; {len(problems)} errors'+(' e.g. '+'; '.join(problems[:5]) if problems else ''))
        if unsupported: self.add('WARN','Unusual image modes','; '.join(unsupported[:8]))
        self.add('INFO','Image statuses',str(dict(statuses)))

    def test_relationships(self):
        if not self.images:return
        failures=[]; warnings=[]
        for id, data in self.images.items():
            parent=data['parent_id']; status=(data['status'] or '').lower()
            if parent is not None:
                if parent not in self.images: failures.append(f'{id}: missing parent {parent}');continue
                if int(parent)==id: failures.append(f'{id}: self-parent')
                if status=='clean': warnings.append(f'{id}: clean image has parent')
                if status=='restored' and (self.images[parent]['status'] or '').lower() not in {'poisoned','flagged'}:
                    warnings.append(f'{id}: restored parent {parent} not poisoned')
            elif status in {'poisoned','restored'}:
                failures.append(f'{id}: {status} missing parent')
            seen={id}; nxt=parent
            while nxt is not None and nxt in self.images:
                if nxt in seen: failures.append(f'{id}: lineage cycle'); break
                seen.add(nxt); nxt=self.images[nxt]['parent_id']
        self.add('FAIL' if failures else 'PASS','Lineage references / acyclicity',
                 f'{len(failures)} errors'+(' e.g. '+'; '.join(failures[:5]) if failures else ''))
        if warnings:self.add('WARN','Unusual lineage statuses','; '.join(warnings[:8]))

    def test_detections(self):
        if not self.has('detections','image_id','label','confidence','x1','y1','x2','y2'):return
        bad=[]; by=collections.defaultdict(list)
        for r in self.query('SELECT image_id,label,confidence,x1,y1,x2,y2 FROM detections'):
            id=r['image_id']; conf=r['confidence']; box=[r[x] for x in ('x1','y1','x2','y2')]
            if id not in self.images: bad.append(f'{id}: orphan detection'); continue
            if not isinstance(conf,(int,float)) or not math.isfinite(conf) or not (0 <= conf <= 1):
                bad.append(f'{id}: invalid confidence {conf}');continue
            if not all(isinstance(v,(int,float)) and math.isfinite(v) for v in box):
                bad.append(f'{id}: nonfinite bounding box');continue
            if box[2] < box[0] or box[3] < box[1]:bad.append(f'{id}: inverted box')
            if any(v < -1 for v in box):bad.append(f'{id}: negative box coordinate')
            sz=self.images[id].get('size')
            if sz and (box[2]>sz[0]+2 or box[3]>sz[1]+2):
                bad.append(f'{id}: bounding box exceeds image {sz}: {box}')
            by[id].append((r['label'],conf))
        self.top={k:max(v,key=lambda t:t[1]) for k,v in by.items()}
        self.stats['total_detections']=sum(map(len,by.values()))
        self.add('FAIL' if bad else 'PASS','Detection confidence / bbox geometry',
                 f'{self.stats["total_detections"]} boxes, {len(bad)} errors'+(' e.g. '+'; '.join(bad[:6]) if bad else ''))
        no=[id for id in self.images if id not in by]
        if no:self.add('WARN','Images with no stored YOLO detection',f'{len(no)} images, e.g. {no[:10]} (can be valid abstentions)')

    def test_descriptors(self):
        if not self.has('descriptors','image_id','bins','width','height'):return
        bad=[]; missing=[]; indexed=set()
        for r in self.query('SELECT image_id,bins,width,height FROM descriptors'):
            id=r['image_id'];indexed.add(id)
            b=r['bins']
            if not b or len(b)!=512*8: bad.append(f'{id}: expected 4096 bytes, got {len(b) if b else 0}');continue
            v=struct.unpack('>512d',b)
            if any(not math.isfinite(x) or x < -1e-10 or x > 1+1e-10 for x in v):bad.append(f'{id}: invalid histogram bins')
            if not math.isclose(sum(v),1,abs_tol=1e-4):bad.append(f'{id}: histogram sum {sum(v):.5f}')
            sz=self.images.get(id,{}).get('size')
            if sz and tuple(sz)!=(r['width'],r['height']):bad.append(f'{id}: stale dimensions')
        missing=sorted(set(self.images)-indexed)
        self.stats['descriptor_count']=len(indexed)
        self.add('FAIL' if bad or missing else 'PASS','CBIR descriptor contents / coverage',
                 f'{len(indexed)}/{len(self.images)} indexed; {len(bad)} invalid'+(' examples: '+str(bad[:4]) if bad else '')+
                 (f'; missing IDs: {missing[:10]}' if missing else ''))
        if 'source_sha256' not in self.schema.get('descriptors', set()):
            self.add('WARN', 'Descriptor staleness check',
                     'No source_sha256 column. Run python mdip_migrate_descriptors.py, then Java sync.')
        else:
            stale=[]; unhashed=[]; checked=0
            for r in self.query('SELECT image_id, source_sha256 FROM descriptors'):
                id=int(r['image_id']); expected=(r['source_sha256'] or '').lower()
                data=self.images.get(id)
                if not data: continue
                if not expected:
                    unhashed.append(id); continue
                file=self.path(data['file_path'])
                if not file.is_file(): continue # Already reported in test_images.
                digest=hashlib.sha256()
                with file.open('rb') as f:
                    for chunk in iter(lambda: f.read(65536), b''):
                        digest.update(chunk)
                hash_=digest.hexdigest()
                checked+=1
                if hash_ != expected: stale.append(id)
            self.add('FAIL' if stale or unhashed else 'PASS', 'Descriptor staleness check',
                     f'{checked} verified hashes; {len(stale)} stale; {len(unhashed)} unhashed' +
                     (f'; stale IDs: {stale[:10]}' if stale else '') +
                     (f'; unhashed IDs: {unhashed[:10]}' if unhashed else ''))

    def test_diagnosis(self):
        if not self.has('diagnoses', 'image_id', 'verdict'): return
        bad=[]; historical_mismatches=[]; latest_mismatches=[]
        count=0; latest={}
        cols=self.schema['diagnoses']; hasref='reference_image_id' in cols
        has_id='id' in cols
        sql='SELECT '+('id,' if has_id else '')+'image_id,verdict'+(
            ',reference_image_id' if hasref else '')+' FROM diagnoses'+(
            ' ORDER BY id' if has_id else '')
        for r in self.query(sql):
            count+=1; image_id=r['image_id']; verdict=str(r['verdict'] or '').upper()
            if verdict not in VALID_VERDICT: bad.append(f'{image_id}: unexpected verdict {verdict}')
            if image_id not in self.images: bad.append(f'{image_id}: diagnosis has no image')
            # Keep all records for audit, but separately assess the latest decision.
            latest[image_id]=r
            if hasref and image_id in self.images:
                parent=self.images[image_id]['parent_id']
                if parent is not None and self.images.get(parent,{}).get('status','').lower()=='clean':
                    if r['reference_image_id'] not in (None,parent):
                        historical_mismatches.append((image_id, r['reference_image_id'], parent,
                                                      r['id'] if has_id else None))
        self.add('FAIL' if bad else 'PASS','Diagnosis verdict vocabulary / linkage',
                 f'{count} records; {len(bad)} invalid'+(' '+str(bad[:5]) if bad else ''))
        for image_id,used,parent,diagnosis_id in historical_mismatches:
            if has_id and latest[image_id]['id'] != diagnosis_id: continue
            latest_mismatches.append(f'ID {image_id}: latest reference={used}, clean parent={parent}')
        if latest_mismatches:
            self.add('WARN','Latest diagnoses not using direct clean parent','; '.join(latest_mismatches[:6]))
        if historical_mismatches:
            self.add('INFO','Historical diagnosis reference mismatches retained',
                     f'{len(historical_mismatches)} historical rows; '
                     f'latest mismatches={len(latest_mismatches)}. Original rows are never deleted.')

    def test_filter_logs(self):
        present=[t for t in ('processing_events','filter_log') if t in self.tables]
        if not present:self.add('FAIL','Filter provenance table','Neither processing_events nor filter_log exists'); return
        total=sum(self.query('SELECT COUNT(*) FROM "'+name+'"')[0][0] for name in present)
        self.add('PASS' if total else 'WARN','Filter provenance records',f'{total} rows in {present}')

    def test_attack_metadata(self):
        if 'attacks' not in self.tables:return
        cols=self.schema['attacks']; rows=self.query('SELECT COUNT(*) FROM attacks')[0][0]
        needs={'target':('target_label','target_class','target'), 'epsilon':('epsilon','epsilon_pixels','epsilon_255','eps'),
               'reference':('reference_image_id','reference_id','target_reference_image_id'),
               'attack type':('attack_type','method','algorithm','type'),
               'timestamp':('created_at','timestamp','created_utc','attacked_at'),
               'seed':('seed','random_seed')}
        missing=[name for name,alts in needs.items() if not any(c in cols for c in alts)]
        self.add('WARN' if missing else 'PASS','Attack metadata schema',
                 f'{rows} attacks; missing possible fields: {missing}' if missing else f'{rows} attacks, all core fields found')
        self.add('INFO','Attack columns',', '.join(sorted(cols)))
        if 'seed' in cols:
            stamped = self.query('SELECT COUNT(*) FROM attacks WHERE seed IS NOT NULL')[0][0]
            missing_seeds = rows - stamped
            self.add('PASS' if stamped else 'WARN', 'Persisted attack seeds',
                     f'{stamped}/{rows} attacks contain an actual recorded seed; '
                     f'{missing_seeds} historical/legacy rows retain NULL')
            if self.has('attacks','seed','steps','alpha'):
                incomplete = self.query('SELECT COUNT(*) FROM attacks WHERE seed IS NOT NULL AND '
                                        '(steps IS NULL OR alpha IS NULL OR steps < 1 OR alpha <= 0)')[0][0]
                self.add('FAIL' if incomplete else 'PASS','Seeded attack parameter completeness',
                         f'{incomplete} seeded attacks missing valid steps or alpha')


    def test_label_audit(self):
        if not self.has('gui_auto_label_audit','image_id','human_confirmed'):return
        verified=self.query('SELECT COUNT(*) FROM gui_auto_label_audit WHERE human_confirmed=1')[0][0]
        auto=self.query('SELECT COUNT(*) FROM gui_auto_label_audit WHERE human_confirmed=0')[0][0]
        self.add('INFO','Visual label confirmation',f'{verified} confirmed, {auto} unverified')

    def test_accuracy(self):
        if not self.has('gui_auto_label_audit','image_id','human_confirmed'):return
        checked=[]; correct=0; confident=0
        for row in self.query('SELECT image_id FROM gui_auto_label_audit WHERE human_confirmed=1'):
            id=row['image_id']; im=self.images.get(id)
            if not im or (im['status'] or '').lower()!='clean':continue
            p=self.top.get(id); truth=(im['known_label'] or '').lower()
            checked.append(id)
            if p is not None:
                confident+=int(p[1]>=0.6)
                correct+=int(str(p[0]).lower()==truth)
        if checked:
            self.stats['verified_clean_accuracy']={'correct':correct,'count':len(checked),'threshold_60_coverage':confident}
            self.add('INFO','Accuracy on visually confirmed clean images',
                     f'{correct}/{len(checked)} ({correct/len(checked):.1%}) top-class matches; '
                     f'{confident}/{len(checked)} >=60% confidence; NOT a representative holdout estimate')
        else:self.add('WARN','Verified clean test sample','0 human-confirmed images; collect independent test cases')

    def test_pixel_pairs(self):
        try: import numpy as np
        except ImportError:
            self.add('WARN','Pixel-level perturbation check','NumPy unavailable; pip install numpy');return
        candidates=[(id,im['parent_id']) for id,im in self.images.items() if (im['status'] or '').lower()=='poisoned' and im['parent_id'] in self.images]
        if self.limit>0:candidates=candidates[:self.limit]
        examined=0; violations=[]; skipped=[]; metrics=[]
        for id,parent in candidates:
            a=self.path(self.images[parent]['file_path']);b=self.path(self.images[id]['file_path'])
            if not a.is_file() or not b.is_file():skipped.append(f'{id}: missing file');continue
            try:
                with self.Image.open(a) as clean,self.Image.open(b) as poisoned:
                    if clean.size!=poisoned.size:
                        skipped.append(f'{id}: mismatch size {clean.size} / {poisoned.size}');continue
                    # RGB conversion checks the values used by image metrics, not source file bit depth
                    x=np.asarray(clean.convert('RGB'),dtype=np.int16)
                    y=np.asarray(poisoned.convert('RGB'),dtype=np.int16)
                    d=np.abs(x-y); linf=int(d.max());mae=float(d.mean());mse=float(np.mean((x.astype('float64')-y)**2))
                    psnr=float('inf') if mse==0 else 10*math.log10((255**2)/mse)
                    examined+=1;metrics.append({'image_id':id,'clean_id':parent,'linf_255':linf,'mae_255':round(mae,4),'psnr_db':round(psnr,3)})
                    if linf>8:violations.append(f'{id}: L-inf {linf} > 8 (parent {parent})')
            except Exception as e:skipped.append(f'{id}: {e}')
        self.stats['paired_image_metrics']=metrics
        self.add('FAIL' if violations else 'PASS','Saved perturbation L∞ <= 8/255',
                 f'{examined} comparable pairs, {len(violations)} over bound'+(' '+str(violations[:6]) if violations else ''))
        if skipped:self.add('WARN','Pairs not comparable','; '.join(skipped[:8]))
        if not candidates:self.add('WARN','Paired attack test coverage','No poisoned-parent pairs found')

    def save(self, folder):
        folder.mkdir(parents=True,exist_ok=True)
        result={'audit_version':'1.0','date_utc':datetime.now(timezone.utc).isoformat(),
                'root':str(self.root),'database':str(self.dbpath),
                'summary':dict(collections.Counter(r['status'] for r in self.results)),
                'stats':self.stats,'checks':self.results}
        (folder/'mdip_qa_results.json').write_text(json.dumps(result,indent=2,ensure_ascii=False),encoding='utf-8')
        text=['# MDIP QA Audit','',f'Project: `{self.root}`','',
              '## Summary','',str(result['summary']),'','## Tests','',
              '| Status | Test | Notes |','|---|---|---|']
        for t in self.results:
            note=t['detail'].replace('|','\\|').replace('\n',' ')[:600]
            text.append(f'| {t["status"]} | {t["test"]} | {note} |')
        text+=['','## Interpretation','',
               '- PASS means the checked invariant held for the available stored records, not that YOLO recognizes every image.',
               '- WARN indicates a limitation or follow-up; some warnings are expected.',
               '- Train/test accuracy requires an independent labeled set; verified database cases are not necessarily independent.',
               '- Diagnosis and restoration need precision/recall, false-positive tests, and a confusion matrix on clean and attacked samples.',
               '- This audit is read-only toward java_code/database/mdip.sqlite; outputs only to python_code/results/qa.',
               '']
        (folder/'mdip_qa_report.md').write_text('\n'.join(text),encoding='utf-8')
        return result

def main(argv=None):
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--root',default=str(find_repo()),help='Repository root containing java_code/pom.xml and java_code/database/mdip.sqlite')
    parser.add_argument('--deep',action='store_true',help='Recalculate saved attack L-infinity, MAE and PSNR')
    parser.add_argument('--limit-pairs',type=int,default=0,help='Limit pixel pairs; 0 means all')
    parser.add_argument('--report-dir',default='python_code/results/qa')
    args=parser.parse_args(argv)
    root=Path(args.root).resolve()
    if not (root/'java_code'/'pom.xml').is_file():
        print('ERROR: --root must contain java_code/pom.xml',file=sys.stderr);return 2
    try:a=Audit(root,deep=args.deep,limit=args.limit_pairs).run()
    except ImportError as e:
        print(f'ERROR: missing Pillow: {e}; python -m pip install Pillow',file=sys.stderr);return 2
    out=Path(args.report_dir)
    if not out.is_absolute():out=root/out
    summary=a.save(out)
    print(f'\nSaved QA report: {out / "mdip_qa_report.md"}')
    print('Summary:',summary['summary'])
    return 1 if summary['summary'].get('FAIL',0)>0 else 0

if __name__=='__main__':sys.exit(main())
