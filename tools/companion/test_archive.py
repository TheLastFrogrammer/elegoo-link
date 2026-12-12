import base64
import csv
import http.client
import json
from pathlib import Path
import sqlite3
import tempfile
import threading
import unittest
from unittest.mock import patch

from archive import Archive, DAY
from companion import Frames, server
from fleet import History
from workshop import Reading, Sample


class ArchiveTests(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.path = Path(tmp.name)/'test db.sqlite'
        self.db = Archive(self.path,True)
        self.now = self.db.now()

    def batch(self, offset=0, phase='printing', key='main'):
        row = History().append(Sample('live',0,Reading(phase,layer=3,nozzle_target_c=211)))
        row['at_ms'] = self.now+offset
        return [(key,'demo',row)]

    def test_restart_and_changes(self):
        for t, phase in [(-80000,'printing'),(-75000,'printing'),(-70000,'paused'),(-10000,'paused')]:
            self.db.record(self.batch(t,phase))
        self.db.record(self.batch(key='second'))
        reopened = Archive(self.path,True)
        rows = reopened.read('main','demo',0)
        self.assertEqual([r['phase'] for r in rows],['printing','paused','paused'])
        self.assertEqual(rows[0]['nozzle_target_c'],211)
        self.assertEqual(len(reopened.read('second','demo',0)),1)
        self.assertFalse(reopened.read('main','moonraker',0))
        with self.assertRaises(ValueError):
            Archive(self.path,False)

    def test_retention(self):
        for day in (8,6,1,0):
            self.db.record(self.batch(-day*DAY-200))
        for i in (0,1,6):
            self.assertEqual(len(self.db.read('main','demo',i)),1)
        self.assertFalse(self.db.read('main','demo',8))

    def test_disk_error_retries(self):
        with patch.object(self.db,'connect',side_effect=sqlite3.OperationalError()):
            self.db.record(self.batch())
        self.assertTrue(self.db.failed)
        self.db.record(self.batch())
        self.assertFalse(self.db.failed)
        self.assertEqual(len(self.db.read('main','demo',0)),1)

    def test_unrelated_database(self):
        path = self.path.with_suffix('.other')
        conn = sqlite3.connect(path)
        conn.execute('CREATE TABLE unrelated(x)')
        conn.close()
        with self.assertRaises(ValueError):
            Archive(path,True)

    def test_routes(self):
        password = 'local-test-password'
        with server('127.0.0.1',0,password,Frames(True,False)) as srv:
            srv.fleet.archive = self.db
            self.db.record(self.batch())
            thread = threading.Thread(target=srv.serve_forever)
            thread.start()
            def get(path,auth=True):
                client = http.client.HTTPConnection(*srv.server_address)
                token = base64.b64encode(('workshop:'+password).encode()).decode()
                client.request('GET',path,headers={'Authorization':'Basic '+token} if auth else {})
                resp = client.getresponse()
                result = resp.status,resp.read().decode()
                client.close()
                return result
            try:
                prefix = '/v2/printers/main/archive/'
                for path in ('/archive',prefix+'0',prefix+'0.csv'):
                    self.assertEqual(get(path,False)[0],401)
                for suffix in ('7','-1','00','0.csv.csv','0?x',''):
                    self.assertEqual(get(prefix+suffix)[0],404)
                self.assertEqual(get('/v2/printers/other/archive/0')[0],404)
                self.assertEqual(json.loads(get(prefix+'0')[1])['samples'][0]['layer'],3)
                self.assertEqual(next(csv.DictReader(get(prefix+'0.csv')[1].splitlines()))['layer'],'3')
            finally:
                srv.shutdown()
                thread.join()
