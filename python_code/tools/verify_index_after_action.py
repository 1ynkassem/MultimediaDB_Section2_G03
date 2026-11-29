"""Read-only regression gate for automatic descriptors after GUI actions.

Before using GUI: python verify_index_after_action.py --capture
After a NEW guided attack: python verify_index_after_action.py --after attack
After a NEW committed restoration: python verify_index_after_action.py --after restore

Each successful --after renews the snapshot. It never changes SQLite.
"""
import sys as _sys
from pathlib import Path as _P
_sys.path.insert(0, str(_P(__file__).resolve().parents[1]))
from mdip_paths import find_repo  # noqa: E402
import argparse
from contextlib import closing
from datetime import datetime, timezone
import json
from pathlib import Path
import sqlite3
import sys

DEFAULT_DB = (Path(__file__).resolve().parents[2]/'java_code/database/mdip.sqlite')
DEFAULT_STATE = (Path(__file__).resolve().parents[2]/'python_code/results/qa/gui_index_baseline.json')


def load_images(database: Path):
    if not database.is_file():
        raise FileNotFoundError(f'Missing database: {database}')
    # The SQLite URI is read-only; using contextlib.closing releases Windows handles.
    with closing(sqlite3.connect(database.resolve().as_uri() + '?mode=ro', uri=True)) as db:
        db.row_factory = sqlite3.Row
        tables = {row[0] for row in db.execute('SELECT name FROM sqlite_master WHERE type="table"')}
        required = {'images', 'descriptors', 'detections'}
        if not required.issubset(tables):
            raise ValueError(f'Missing required tables: {sorted(required - tables)}')
        columns = {col[1] for col in db.execute('PRAGMA table_info(images)')}
        required_cols = {'id', 'status', 'parent_id', 'file_path'}
        if not required_cols.issubset(columns):
            raise ValueError(f'Missing image fields: {sorted(required_cols - columns)}')
        rows = db.execute('''
            SELECT i.id,i.status,i.parent_id,i.file_path,
              (SELECT COUNT(*) FROM descriptors d WHERE d.image_id=i.id) AS n_desc,
              (SELECT COUNT(*) FROM detections d WHERE d.image_id=i.id) AS n_det
            FROM images i ORDER BY i.id
        ''').fetchall()
        return [dict(row) for row in rows]


def snapshot(rows):
    return {'captured_at': datetime.now(timezone.utc).isoformat(),
            'max_image_id': max((int(r['id']) for r in rows), default=0),
            'total_images': len(rows),
            'statuses': {s: sum(str(r['status']).lower() == s for r in rows)
                         for s in ('clean', 'poisoned', 'restored')}}


def verify_new(rows, previous, action, project_root):
    status = {'attack': 'poisoned', 'restore': 'restored'}[action]
    added = [r for r in rows if int(r['id']) > int(previous['max_image_id'])]
    relevant = [r for r in added if str(r['status']).lower() == status]
    print(f'New images since snapshot: {len(added)}; new {status}: {len(relevant)}')
    if not relevant:
        return False, f'NO NEW {status.upper()} RECORD: perform the GUI action, then rerun.'
    failures = []
    for r in relevant:
        file_path = Path(r['file_path']) if r['file_path'] else Path('')
        file_ok = bool(r['file_path']) and (file_path if file_path.is_absolute() else project_root / file_path).is_file()
        conditions = {
            'descriptor': r['n_desc'] == 1,
            'parent_link': r['parent_id'] is not None,
            'image_file': file_ok,
            'YOLO_detections': r['n_det'] >= 1,
        }
        print(f"Image {r['id']} ({status}): " + ', '.join(f'{k}={"PASS" if v else "FAIL"}' for k,v in conditions.items()))
        failures.extend(f"image {r['id']} lacks {key}" for key,val in conditions.items() if not val)
    return not failures, '; '.join(failures) if failures else f'New {status} files, lineage, descriptors and detections verified.'


def main(argv=None):
    p = argparse.ArgumentParser(description=__doc__)
    mode = p.add_mutually_exclusive_group(required=True)
    mode.add_argument('--capture', action='store_true')
    mode.add_argument('--after', choices=['attack','restore'])
    p.add_argument('--database', type=Path, default=DEFAULT_DB)
    p.add_argument('--state', type=Path, default=DEFAULT_STATE)
    args = p.parse_args(argv)
    try:
        rows = load_images(args.database)
        new = snapshot(rows)
        if args.capture:
            args.state.parent.mkdir(parents=True, exist_ok=True)
            args.state.write_text(json.dumps(new, indent=2) + '\n', encoding='utf-8')
            print(f"[BASELINE] {new['total_images']} images, max ID {new['max_image_id']}; snapshot {args.state}")
            return 0
        if not args.state.is_file():
            print(f'[NOT TESTED] Missing baseline {args.state}. Run --capture before creating a new image.')
            return 2
        old = json.loads(args.state.read_text(encoding='utf-8'))
        ok, reason = verify_new(rows, old, args.after, find_repo())
        if not ok:
            print('[FAIL] ' + reason)
            print('NOTE: do NOT manually sync descriptors before this immediate-index test; diagnose the GUI first.')
            return 1
        # Only move the baseline after a verified action. All SQLite access is read-only.
        args.state.write_text(json.dumps(new, indent=2) + '\n', encoding='utf-8')
        print('[PASS] Automatic CBIR indexing after ' + args.after + '. ' + reason)
        return 0
    except (OSError, ValueError, sqlite3.Error, KeyError, TypeError) as e:
        print('[ERROR] ' + str(e))
        return 2

if __name__ == '__main__':
    sys.exit(main())
