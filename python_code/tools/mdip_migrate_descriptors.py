#!/usr/bin/env python3
"""Backup-first, idempotent SQLite migration for MDIP descriptor content hashes.

Run from projectmultimedia while the GUI is closed:
    python mdip_migrate_descriptors.py

Uses SQLite's backup API (safe for WAL databases) and transactional ALTER TABLE.
Never overwrites an existing backup. No image metadata is deleted.
"""
from __future__ import annotations
import sys as _sys
from pathlib import Path as _P
_sys.path.insert(0, str(_P(__file__).resolve().parents[1]))
from mdip_paths import find_repo  # noqa: E402
import sqlite3
from contextlib import closing
from datetime import datetime
from pathlib import Path


def migrate(root: Path) -> str:
    db_path = root / 'java_code' / 'database' / 'mdip.sqlite'
    if not db_path.is_file():
        raise FileNotFoundError(f'Missing SQLite database: {db_path}')

    with closing(sqlite3.connect(db_path, timeout=30)) as db:
        check = db.execute('PRAGMA quick_check').fetchone()
        if check != ('ok',):
            raise RuntimeError(f'Original database integrity check failed: {check}')
        found = db.execute("SELECT 1 FROM sqlite_master WHERE type='table' AND name='descriptors'").fetchone()
        if not found:
            raise RuntimeError('Missing descriptors table; initialize the project before migration.')
        columns = {r[1] for r in db.execute('PRAGMA table_info(descriptors)')}
        missing = [c for c in ('source_sha256', 'source_mtime_ms') if c not in columns]
        if not missing:
            return 'Already migrated: content-hash columns present; no database changes.'

        folder = db_path.parent
        backup_path = folder / 'mdip.backup.sqlite'
        if backup_path.exists():
            backup_path = folder / ('mdip.backup_' + datetime.now().strftime('%Y%m%d_%H%M%S_%f') + '.sqlite')
        with closing(sqlite3.connect(backup_path)) as backup:
            db.backup(backup)
            if backup.execute('PRAGMA quick_check').fetchone() != ('ok',):
                raise RuntimeError('Backup integrity check failed; migration cancelled.')
        print(f'Backup created: {backup_path}')

        try:
            db.execute('BEGIN IMMEDIATE')
            if 'source_sha256' in missing:
                db.execute('ALTER TABLE descriptors ADD COLUMN source_sha256 TEXT')
            if 'source_mtime_ms' in missing:
                db.execute('ALTER TABLE descriptors ADD COLUMN source_mtime_ms INTEGER')
            db.commit()
        except BaseException:
            db.rollback()
            raise
        if db.execute('PRAGMA quick_check').fetchone() != ('ok',):
            raise RuntimeError('Post-migration integrity check failed; restore from backup.')
    return 'Migration complete. Now run MDIPDescriptorStore sync to hash all image files.'


if __name__ == '__main__':
    print(migrate(find_repo()))
