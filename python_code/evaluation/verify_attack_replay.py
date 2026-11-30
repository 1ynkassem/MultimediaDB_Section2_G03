#!/usr/bin/env python3
"""Independently replay one locally saved targeted attack, without touching SQLite.
Requires the project's YOLO/PyTorch virtual environment and its local model weights.
"""
import argparse
import hashlib
import json
import sqlite3
import os
import subprocess
import sys
import tempfile
from pathlib import Path


def digest(path):
    d=hashlib.sha256()
    with path.open('rb') as f:
        for chunk in iter(lambda: f.read(1<<20),b''):d.update(chunk)
    return d.hexdigest()


def main():
    ap=argparse.ArgumentParser()
    ap.add_argument('--root',type=Path,default=Path('.'))
    ap.add_argument('--image-id',type=int,required=True,help='Poisoned image ID from guided_attack_runs')
    args=ap.parse_args()
    root=args.root.resolve()
    db=root/'java_code/database/mdip.sqlite'
    if not db.exists():raise FileNotFoundError(db)
    con=sqlite3.connect(db.as_uri()+'?mode=ro',uri=True)
    con.row_factory=sqlite3.Row
    try:
        row=con.execute('''SELECT * FROM guided_attack_runs WHERE poisoned_image_id=?
                           ORDER BY id DESC LIMIT 1''',(args.image_id,)).fetchone()
        if row is None:raise ValueError('No guided attack run found for that image ID')
        def source_path(image_id):
            item=con.execute('SELECT file_path FROM images WHERE id=?',(image_id,)).fetchone()
            if item is None:raise ValueError('Unknown image ID: '+str(image_id))
            path=Path(item['file_path']);return path if path.is_absolute() else root/path
        source=source_path(row['source_image_id'])
        reference=source_path(row['target_reference_id'])
        clean=con.execute('SELECT known_label FROM images WHERE id=?',(row['source_image_id'],)).fetchone()[0]
    finally:con.close()
    report=Path(row['report_path'])
    if not report.is_absolute():report=root/report
    metadata=json.loads(report.read_text(encoding='utf-8'))
    for name,value in (('seed',row['seed']),('steps',row['steps']),('epsilon_pixels',row['epsilon_pixels'])):
        if value is not None and int(value)!=int(metadata[name]):
            raise RuntimeError(f'Corrupt/inconsistent DB and JSON {name}: {value} != {metadata[name]}')
    seed=int(metadata['seed']); steps=int(metadata['steps']); epsilon=int(metadata['epsilon_pixels'])
    method=metadata.get('method','ifgsm')
    if method not in ('ifgsm','targeted-noise'):
        raise ValueError('Unknown recorded attack method: '+str(method))
    model=Path(row['model_path']); model=model if model.is_absolute() else root/model
    for name,p in [('source',source),('reference',reference),('model',model)]:
        if not p.is_file():raise FileNotFoundError(f'{name}: {p}')
        recorded=metadata.get(name+'_sha256')
        if recorded and digest(p)!=recorded:
            raise RuntimeError(f'{name} SHA-256 mismatch; replay inputs have changed.')
    original=report.parent/'poisoned.png'
    if not original.is_file():raise FileNotFoundError(original)
    if metadata.get('poisoned_sha256') and metadata['poisoned_sha256']!=digest(original):
        raise RuntimeError('Saved attacked image does not match recorded digest')
    script=root/'python_code/bridge/guided_attack.py'
    with tempfile.TemporaryDirectory(prefix='mdip_replay_') as temp:
        output=Path(temp)
        command=[sys.executable,str(script),'--model',str(model),
                 '--source',str(source),'--reference',str(reference),
                 '--source-label',str(clean),'--target-label',str(row['target_label']),
                 '--epsilon',str(epsilon),'--steps',str(steps),'--seed',str(seed),'--method',method,
                 *(['--alpha-factor',str(float(metadata.get('alpha_factor') or 1.0))] if method=='ifgsm' else []),
                 '--output',str(output)]
        print('Replaying attack in a temporary directory. Live SQLite is read-only.')
        proc=subprocess.run(command,cwd=root,text=True,stdout=subprocess.PIPE,stderr=subprocess.STDOUT,encoding="utf-8",errors="replace",
                            env=dict(os.environ,PYTHONIOENCODING="utf-8",PYTHONUTF8="1"))
        print(proc.stdout[-2400:])
        if proc.returncode:
            raise RuntimeError(f'Replay subprocess failed: exit {proc.returncode}')
        result=output/'poisoned.png'
        if digest(original)!=digest(result):
            print('[FAIL] Replayed PNG SHA256 differs from the saved original.')
            print('Original:',digest(original),'Replay:',digest(result))
            sys.exit(1)
        print('[PASS] Byte-identical poisoned PNG for identical inputs/seed/parameters/model.')
        print('SHA256:',digest(result))
    return 0

if __name__=='__main__':sys.exit(main())
