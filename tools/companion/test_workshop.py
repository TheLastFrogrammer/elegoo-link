"""Offline driver contracts. No external account, printer or camera needed."""
import base64
import http.client
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
from pathlib import Path
import tempfile
import threading
import time
import types
import unittest
from unittest.mock import patch, Mock

from workshop import Reading, Sample, Worker, Registry, Refused, checked
from adapters import legacy, Moonraker, registry
from fleet import Fleet, History
from companion import server, Frames
from elegoo_cloud import ROOT, Account, Cloud, Reports, save

MOON = dict(webhooks=dict(state='ready'),print_stats=dict(state='paused',print_duration=11.8,
    info=dict(current_layer=5,total_layer=50),filename='private.gcode'),virtual_sdcard=dict(progress=0.123),
    extruder=dict(temperature=210,target=220),heater_bed=dict(temperature=59,target=60))


def report(stamp):
    def field(key,value):
        return dict(reportLinkKey=key,reportValue=str(value),updateTime=stamp)
    return {'machine_status':[field('status',2),field('sub_status',2075),field('progress',40)],
            'extruder':[field('temperature',205)],'print_status':[field('filename','secret.gcode')]}


class Fixture(Worker):
    def fetch(self):
        return Reading('printing',0,0,12,bed_c=0), 0


class Tests(unittest.TestCase):
    def setUp(self):
        d = tempfile.TemporaryDirectory()
        self.addCleanup(d.cleanup)
        self.path = Path(d.name)/'account.json'
        save(self.path,dict(userId='123',region='global',accessToken='old',refreshToken='renew'))

    def test_validation(self):
        for attr,n in [('layer',1.2),('nozzle_c',float('nan')),('progress',True),
                       ('progress',101),('bed_c',float('inf')),('phase','made-up')]:
            with self.assertRaises(ValueError):
                Reading(**{attr:n})
        driver = Mock()
        for sample in (Sample('live',45000,Reading()),Sample('live',-1,Reading()),
                       Sample('disconnected',10,Reading()),Sample('live',None,Reading())):
            driver.snapshot.return_value = sample
            self.assertIsNone(checked(driver).reading)
        driver.snapshot.side_effect = RuntimeError('secret')
        self.assertEqual(checked(driver),Sample('disconnected'))

    def test_registry(self):
        reg = Registry()
        reg.register('example',lambda options: Fixture())
        with self.assertRaises(ValueError):
            reg.register('example',Fixture)
        with self.assertRaises(ValueError):
            reg.create('missing',{})
        reg.register('incomplete',lambda o: object())
        with self.assertRaises(ValueError):
            reg.create('incomplete',{})
        points = Mock()
        ep = Mock()
        ep.name='external'
        ep.load.return_value = lambda opts: Fixture()
        points.select.return_value = [ep]
        with patch('workshop.metadata.entry_points',return_value=points):
            self.assertIsInstance(reg.create('external',{}),Fixture)
            points.select.assert_called_once_with(group='link_workshop.printers.v2')

    def test_config(self):
        row = dict(id='abc',driver='moonraker',options=dict(url='http://127.0.0.1'))
        for rows,primary in [([row,row],'abc'),([row],'bad'),([dict(row,id='../')],'../'),
                            ([dict(row,options={'api_key':'private'})],'abc')]:
            self.path.write_text(json.dumps(dict(version=2,primary=primary,printers=rows)))
            with self.assertRaises(ValueError):
                Fleet.load(self.path)

    def test_moonraker(self):
        r = Moonraker.decode(MOON)
        self.assertEqual((r.phase,r.progress,r.layer,r.elapsed_s),('paused',12.3,5,11))
        self.assertEqual(legacy(Sample('live',0,r))['status']['machine_status']['sub_status'],2502)
        self.assertEqual(Moonraker.decode({'webhooks':{'state':'shutdown'}}).phase,'error')
        self.assertIsNone(Moonraker.decode(dict(MOON,print_stats={'state':'standby'})).progress)
        with self.assertRaises(ValueError):
            Moonraker({'url':'http://user@localhost'})

    def test_two_printers(self):
        seen = []
        class Fake(BaseHTTPRequestHandler):
            def log_message(self,*a):
                pass
            def do_GET(self):
                seen.append((self.path,self.headers.get('X-Api-Key')))
                self.send_response(200)
                self.end_headers()
                self.wfile.write(json.dumps(dict(result=dict(status=MOON))).encode())
        origin = ThreadingHTTPServer(('127.0.0.1',0),Fake)
        self.addCleanup(origin.server_close)
        self.addCleanup(origin.shutdown)
        threading.Thread(target=origin.serve_forever,daemon=True).start()
        url = 'http://127.0.0.1:%d'%origin.server_port
        self.path.write_text(json.dumps(dict(version=2,primary='other',printers=[
            dict(id='first',driver='moonraker',options=dict(url=url,api_key_env='FIXTURE_KEY')),
            dict(id='other',driver='custom',options={})])))
        reg = registry()
        reg.register('custom',lambda _:Fixture())
        with patch.dict('os.environ',FIXTURE_KEY='private-key'):
            fleet = Fleet.load(self.path,True,reg)
        self.addCleanup(fleet.stop)
        fleet.start()
        for _ in range(100):
            if fleet.sample('first').reading:
                break
            time.sleep(.02)
        self.assertEqual(seen,[(Moonraker.query,'private-key')])
        with server('127.0.0.1',0,'test-password-000',Frames(False,False),fleet=fleet) as s:
            threading.Thread(target=s.serve_forever,daemon=True).start()
            self.addCleanup(s.shutdown)
            def read(path,auth=True,code=200):
                c = http.client.HTTPConnection(*s.server_address,timeout=3)
                headers = {'Authorization':'Basic '+base64.b64encode(b'workshop:test-password-000').decode()}
                c.request('GET',path,headers=headers if auth else {})
                response = c.getresponse()
                self.assertEqual(response.status,code)
                body = response.read()
                c.close()
                self.assertNotIn(b'private',body)
                return json.loads(body) if code==200 else None
            for route in ['/dashboard','/v2/printers','/v2/printers/first/history']:
                read(route,False,401)
            read('/v2/printers/unknown',True,404)
            data = read('/v2/printers')['printers']
            self.assertEqual([p['reading']['phase'] for p in data],['paused','printing'])
            self.assertEqual(read('/v1/status')['printer']['status']['machine_status']['progress'],0)
            stop = threading.Event()
            thread = threading.Thread(target=fleet.run,args=(s.frames,stop))
            thread.start()
            time.sleep(.05)
            stop.set()
            thread.join()
            self.assertEqual(read('/v2/printers/first/history')['samples'][0]['layer'],5)
            self.assertEqual(read('/v1/history')['samples'][0]['layer'],0)
            self.assertTrue(read('/v2/printers/other')['printer']['primary'])

    def test_cloud_delta(self):
        r = Reports()
        now = time.time()
        r.full(report(int((now-60)*1000)))
        self.assertEqual(r.sample().connection,'stale')
        msg = types.SimpleNamespace(retain=False,topic='a/device/data',
            payload=json.dumps(dict(deviceCode='X',reportValue=json.dumps(dict(machine_status=dict(progress=53))))).encode())
        r.push(msg,'Y')
        self.assertEqual(r.sample().connection,'stale')
        r.push(msg,'X')
        r.full(report(int(now-55)))
        self.assertEqual(r.sample().reading.progress,53)
        self.assertIsNone(r.sample().reading.nozzle_c)
        self.assertNotIn('filename',str(r.values))
        msg.topic='a/device/onoffline'
        msg.payload=b'{"deviceCode":"X","onlineStatus":0}'
        r.push(msg,'X')
        self.assertEqual(r.sample().connection,'disconnected')

    def test_session_refresh(self):
        responses = [Refused(),dict(code=0,data=dict(token='new',refreshToken='rotated')),
                     dict(code=0,data=[dict(serialNo='abc')])]
        with patch('adapters.http.client.HTTPSConnection') as ctor:
            conn = ctor.return_value
            def reply():
                value = responses.pop(0)
                if isinstance(value,Exception):
                    raise value
                return Mock(status=200,read=lambda n:json.dumps(value).encode())
            conn.getresponse.side_effect = reply
            self.assertEqual(Account(self.path).devices()[0]['serialNo'],'abc')
            calls = conn.request.call_args_list
            self.assertNotIn('Authorization',calls[1].args[3])
            self.assertEqual(calls[2].args[3]['Authorization'],'Bearer new')
        self.assertEqual(Account(self.path).data['refreshToken'],'rotated')

    def test_cloud_fallback_and_stop(self):
        worker = Cloud(dict(session=str(self.path),serial='X'))
        worker.account.devices = Mock(return_value=[dict(serialNo='X')])
        worker.account.request = Mock(return_value=report(time.time()))
        worker.connect = Mock(side_effect=OSError())
        worker.start()
        self.addCleanup(worker.stop)
        for _ in range(100):
            if checked(worker).reading:
                break
            time.sleep(.02)
        self.assertEqual(checked(worker).reading.nozzle_c,205)
        worker.stop()
        self.assertFalse(worker.thread.is_alive())

    def test_rejected(self):
        worker = Cloud(dict(session=str(self.path),serial='X'))
        worker.account.devices = Mock(return_value=[dict(serialNo='Y')])
        worker.run()
        self.assertEqual(worker.snapshot().connection,'rejected')

    def test_redirect_refused(self):
        with patch('adapters.http.client.HTTPConnection') as ctor:
            ctor.return_value.getresponse.return_value.status=302
            with self.assertRaises(OSError):
                Moonraker({'url':'http://127.0.0.1'}).fetch()
            self.assertEqual(ctor.call_count,1)

    def test_preserve_codes_without_exposing_them(self):
        from adapters import elegoo
        d = Mock()
        d.snapshot.return_value = Sample('live',0,elegoo({'machine_status':{'status':5,'sub_status':2902}}))
        fleet = Fleet({'desk':('Desk','local',d)},'desk')
        self.assertNotIn('codes',fleet.describe('desk',Frames(False,False))['reading'])
        self.assertEqual(legacy(fleet.sample('desk'))['status']['machine_status']['sub_status'],2902)

    def test_secure_broker(self):
        from elegoo_cloud import broker
        info = dict(host='ws://example.com',mqttClientId='fixture',mqttUserName='u',mqttPassword='p')
        with patch('paho.mqtt.client.Client') as client:
            with self.assertRaises(ValueError):
                broker(info)
            client.assert_not_called()
            c = broker(dict(info,host='wss://example.com'))
            c.tls_set.assert_called_once()
            c.connect.assert_called_once_with('example.com',443,60)
            c.subscribe.return_value=(0,1)
            c.on_connect(c,None,{},0)
            c.subscribe.assert_called_once_with([('app/v1/fixture/device/data',0),('app/v1/fixture/device/onoffline',0)])
            c.publish.assert_not_called()
