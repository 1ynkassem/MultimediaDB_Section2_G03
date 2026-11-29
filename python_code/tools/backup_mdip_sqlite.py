"""Create a consistent SQLite backup; keeps connections closed (Windows-safe)."""
from contextlib import closing
from datetime import datetime, timezone
from pathlib import Path
import sqlite3
import sys
src=Path(__file__).resolve().parents[2]/'java_code'/'database'/'mdip.sqlite'
if not src.is_file():
    print(f'Missing {src}; initialise the database first.');sys.exit(2)
dst=src.with_name('mdip.before_final_validation_'+datetime.now(timezone.utc).strftime('%Y%m%dT%H%M%S%fZ')+'.sqlite')
with closing(sqlite3.connect(src.resolve().as_uri() + '?mode=ro', uri=True)) as origin:
    with closing(sqlite3.connect(dst)) as target:
        origin.backup(target)
        result=target.execute('PRAGMA quick_check').fetchone()[0]
        if result!='ok':
            print('Backup quick_check FAILED:',result);sys.exit(1)
print('SQLite backup:',dst)
