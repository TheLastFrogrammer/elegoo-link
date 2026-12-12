"""Opt-in fleet journal. One writer, short independent reads, no vendor payloads."""
import csv
import io
import sqlite3
import time
from contextlib import closing
from pathlib import Path

DAY = 86_400_000
COLUMNS = ('at_ms','connection','phase','progress','layer','nozzle_c','nozzle_target_c',
           'bed_c','bed_target_c','chamber_c','maximum_c','center_c','printer_age_ms','thermal_age_ms')
FIELDS = ','.join(COLUMNS)


class Archive:
    def __init__(self, path, simulated):
        self.path = Path(path).expanduser().resolve()
        self.mode = 'demo' if simulated else 'real'
        self.failed = False
        self.previous = {}
        if not self.path.exists():
            self.path.touch(mode=0o600,exist_ok=False)
        with closing(self.connect()) as db, db:
            db.execute("BEGIN IMMEDIATE")
            tables = {r[0] for r in db.execute("SELECT name FROM sqlite_master WHERE type='table'")}
            if tables and tables != {'workshop_mode','workshop_samples'}:
                raise ValueError('Use a dedicated Workshop archive')
            db.execute('CREATE TABLE IF NOT EXISTS workshop_mode(mode TEXT PRIMARY KEY)')
            mode = db.execute('SELECT mode FROM workshop_mode').fetchone()
            if mode and mode[0] != self.mode:
                raise ValueError('Choose separate archives for simulation and real printers')
            db.execute('INSERT OR IGNORE INTO workshop_mode VALUES (?)',(self.mode,))
            db.execute(f'''CREATE TABLE IF NOT EXISTS workshop_samples(
                printer TEXT, driver TEXT, {FIELDS}, PRIMARY KEY(printer,driver,at_ms)
                ) WITHOUT ROWID''')
            db.execute('CREATE INDEX IF NOT EXISTS workshop_time ON workshop_samples(at_ms)')
            db.execute('DELETE FROM workshop_samples WHERE at_ms < ?', (self.now()-7*DAY,))

    @staticmethod
    def now():
        return time.time_ns()//1_000_000

    def connect(self):
        return sqlite3.connect(self.path.as_uri()+'?mode=rw', uri=True, timeout=1)

    def record(self, batch):
        # Sample per minute, plus phase or connectivity changes at the five-second cadence.
        pending = {}
        rows = []
        for key, driver, row in batch:
            at = row['at_ms']
            state = (row['connection'], row['phase'])
            old = self.previous.get((key, driver))
            if old and old[1] == state and 0 <= at-old[0] < 60_000:
                continue
            pending[key,driver] = (at,state)
            rows.append((key,driver,*(row[name] for name in COLUMNS)))
        if not rows:
            return
        try:
            with closing(self.connect()) as db, db:
                marks = ','.join('?' for _ in rows[0])
                db.executemany(f'INSERT OR REPLACE INTO workshop_samples VALUES ({marks})',rows)
                db.execute('DELETE FROM workshop_samples WHERE at_ms < ?', (self.now()-7*DAY,))
        except sqlite3.Error:
            if not self.failed:
                print('Archive write failed. Live monitoring continues. Check disk space and permissions.',flush=True)
            self.failed = True
            return
        self.previous.update(pending)
        self.failed = False

    def read(self, key, driver, day):
        end = self.now()-day*DAY
        with closing(self.connect()) as db:
            result = db.execute(f'''SELECT {FIELDS} FROM workshop_samples
               WHERE printer=? AND driver=? AND at_ms>? AND at_ms<=? ORDER BY at_ms''',
               (key,driver,end-DAY,end))
            return [dict(zip(COLUMNS,r)) for r in result]


def export(rows):
    output = io.StringIO(newline='')
    writer = csv.DictWriter(output,fieldnames=COLUMNS)
    writer.writeheader()
    writer.writerows(rows)
    return output.getvalue().encode()
