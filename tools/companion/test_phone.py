"""Android local host adapter tests, no device credentials."""
import io
import json
import os
from contextlib import redirect_stdout
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import patch

from adapters import registry
import phone
from workshop import Refused

DATA = dict(schema=phone.SCHEMA,connection=dict(fresh=True,age_s=3),
            state=dict(phase='printing'),print=dict(file='private',progress=0,layer=1,total_layers=100),
            temperatures=dict(nozzle=dict(now=214,target=215),bed=dict(now=0)),fans=dict(part=0))
PAIR = dict(id='p'*24,code='0123',poll='http://elsewhere.example')
TOKEN = 'lw1_'+'a'*32


class PhoneTests(unittest.TestCase):
    def test_address(self):
        for bad in ['0.0.0.0','8.8.8.8','192.168.1.2:0','localhost','10.0.0.1/foo',
                    'https://user@10.0.0.1','127.0.0.1?token=abc','100.128.1.1']:
            with self.assertRaises(ValueError):
                phone.origin(bad)
        self.assertEqual(phone.origin('127.0.0.1'),'http://127.0.0.1:8765')
        self.assertEqual(phone.origin('100.64.0.1:9090'),'http://100.64.0.1:9090')

    def test_data(self):
        sample = phone.decode(DATA,15)
        self.assertEqual(sample.age_ms,3015)
        self.assertEqual((sample.reading.progress,sample.reading.bed_c,sample.channels[0].value),(0,0,0))
        self.assertNotIn('private',repr(sample))
        for phase,want in [('pausing','paused'),('stopped','cancelled'),('stopping','busy'),('new','unknown')]:
            self.assertEqual(phone.decode(dict(DATA,state=dict(phase=phase)),0).reading.phase,want)
        for c in [dict(fresh=True,age_s=45),dict(fresh=False),dict(fresh=True),dict(fresh=True,age_s=-2)]:
            self.assertIsNone(phone.decode(dict(DATA,connection=c),0).reading)
        with self.assertRaises(ValueError):
            phone.decode(dict(DATA,schema='other'),0)

    @patch('phone.time.sleep')
    @patch('phone.request')
    def test_pair(self,request,sleep):
        with TemporaryDirectory() as tmp, redirect_stdout(io.StringIO()) as out:
            path = Path(tmp)/'session.json'
            request.side_effect=[PAIR,dict(state='pending'),dict(state='approved',token=TOKEN),DATA]
            phone.pair('127.0.0.1',path,'Desktop')
            self.assertEqual(request.call_args.args,('http://127.0.0.1:8765','pair/'+PAIR['id']))
            self.assertIn('0123',out.getvalue())
            self.assertNotIn(TOKEN,out.getvalue())
            if os.name=='posix':
                self.assertEqual(path.stat().st_mode & 0o077,0)
            driver=registry().create('workshop-phone',{'session':str(path)})
            self.assertEqual(driver.poll().reading.layer,1)
            self.assertEqual(request.call_args.args,('http://127.0.0.1:8765','status',TOKEN))
            with self.assertRaises(FileExistsError):
                phone.pair('127.0.0.1',path,'Desktop')
            self.assertEqual(json.loads(path.read_text())['token'],TOKEN)

    @patch('phone.time.sleep')
    @patch('phone.request')
    def test_denied(self,request,sleep):
        with TemporaryDirectory() as tmp, redirect_stdout(io.StringIO()):
            path = Path(tmp)/'session.json'
            request.side_effect=[PAIR,dict(state='denied')]
            with self.assertRaises(Refused):
                phone.pair('127.0.0.1',path,'Desktop')
            self.assertFalse(path.exists())

    @patch('phone.http.client.HTTPConnection')
    def test_redirect_and_revocation(self,ctor):
        conn = ctor.return_value
        for code,error in [(302,OSError),(401,Refused),(403,Refused)]:
            conn.getresponse.return_value.status=code
            with self.assertRaises(error):
                phone.request('127.0.0.1','status',TOKEN)
        self.assertEqual(ctor.call_count,3)
        self.assertEqual(conn.close.call_count,3)

    @patch('companion.main')
    def test_roles(self,main):
        phone.main(['serve'])
        args=main.call_args.args[0]
        self.assertEqual(args[args.index('--port')+1],'8766')
        self.assertEqual(args[args.index('--bind')+1],'127.0.0.1')
        self.assertIn('--phone-session',args)
        self.assertNotIn('--printer',args)
