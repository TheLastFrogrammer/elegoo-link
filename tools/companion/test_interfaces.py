import base64
import http.client
from http.server import BaseHTTPRequestHandler,ThreadingHTTPServer
import io
import json
from pathlib import Path
import tempfile
import threading
import time
import unittest
from unittest.mock import Mock,patch
from PIL import Image

import adapters
import cameras
from companion import Frames, server
from contracts import Channel, Profile
from fleet import Fleet
from timeline import Timeline
from workshop import Reading, Sample, checked, Refused

PRINTER = dict(state=dict(flags=dict(printing=True,operational=True)),temperature=dict(
    tool0=dict(actual=201,target=210),tool1=dict(actual=0,target=0),bed=dict(actual=54),private='hidden'))
JOB = dict(progress=dict(completion=12.5,printTime=122,printTimeLeft=900),
           state='Printing',job={'file':{'path':'hidden.gcode'}})


def live(phase='printing',**kwargs):
    return Sample('live',0,Reading(phase,**kwargs))


class Interfaces(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.path = Path(temp.name)/'config.json'
        self.env = patch.dict('os.environ',OCTO_KEY='hidden-token')
        self.env.start()
        self.addCleanup(self.env.stop)
        self.options = dict(url='http://127.0.0.1',api_key_env='OCTO_KEY')
        self.octo = adapters.registry().create('octoprint',self.options)

    def test_octoprint(self):
        s = self.octo.decode(PRINTER,JOB)
        self.assertEqual((s.reading.progress,s.reading.elapsed_s,s.channels[0].value),(12.5,122,0))
        self.assertNotIn('hidden',repr(s))
        for flags,phase in [({'paused':True},'paused'),({'ready':True},'idle'),
                            ({'error':True},'error'),({},'unknown')]:
            p = dict(state=dict(flags=flags))
            r = self.octo.decode(p,dict(JOB,state='Operational')).reading
            self.assertEqual(r.phase,phase)
            self.assertIsNone(r.progress)
        with self.assertRaises(ValueError):
            adapters.registry().create('octoprint',dict(self.options,tool=True))
        with self.assertRaises(ValueError):
            adapters.registry().create('octoprint',dict(self.options,api_key_env=None))

    def test_profiles(self):
        with self.assertRaises(ValueError):
            Profile(('unrecognized',))
        with self.assertRaises(ValueError):
            Channel('fan','Fan','rpm',float('nan'))
        d = Mock()
        c = Channel('fan','Fan','rpm',0)
        d.snapshot.return_value = Sample('live',0,Reading(),(c,c))
        self.assertEqual(checked(d).connection,'disconnected')
        d.snapshot.return_value = Sample('live',45000,Reading(),(c,))
        self.assertFalse(checked(d).channels)
        f = Fleet({'test':('Test','custom',d)},'test')
        self.assertIsNone(f.describe('test',Frames(False,False))['capabilities']['metrics'])

    def test_lifecycle(self):
        t = Timeline()
        for i,p in enumerate(('printing','paused','paused','printing','complete','complete')):
            t.observe(live(p,layer=i,nozzle_c=210-i),i*5000)
        job, = t.recent()
        self.assertEqual((job['outcome'],job['pauses'],job['peak_nozzle_c'],job['layer']),('complete',1,210,4))
        t.observe(live(progress=99,elapsed_s=400),30000)
        t.observe(live(progress=0,elapsed_s=2),35000)
        t.observe(Sample('disconnected'),40000)
        t.observe(live(),45000)
        t.observe(live('idle'),50000)
        self.assertEqual([j['outcome'] for j in t.recent()],['unknown','gap','reset','complete'])

    def test_event_resume(self):
        t = Timeline()
        t.observe(live())
        epoch,seq = t.changes()['cursor'].split('-')
        self.assertFalse(t.changes(epoch,int(seq))['events'])
        timer = threading.Timer(.03,lambda:t.observe(live('paused')))
        timer.start()
        self.assertEqual(t.changes(epoch,int(seq),1)['events'][0]['phase'],'paused')
        timer.join()
        for i in range(600):
            t.observe(live('paused' if i%2 else 'printing'))
        self.assertTrue(t.changes(epoch,int(seq))['reset'])
        self.assertTrue(t.changes('new-host',1)['reset'])
        self.assertEqual(len(t.changes()['events']),512)

    def test_camera(self):
        s = Mock()
        cam = cameras.Camera(s)
        s.capture.return_value = b'invalid'
        self.assertEqual(cam.refresh(),'disconnected')
        s.capture.side_effect = Refused()
        self.assertEqual(cam.refresh(),'rejected')
        cam.latest = ('live',time.monotonic()-11,b'old')
        self.assertEqual(cam.read()[0]['connection'],'stale')
        self.assertIsNone(cam.read()[1])

    def test_integration(self):
        seen = []
        image = io.BytesIO()
        Image.new('RGB',(1400,700),'red').save(image,'PNG')
        class Origin(BaseHTTPRequestHandler):
            def log_message(self,*args):
                pass
            def do_GET(self):
                seen.append((self.path,self.headers.get('X-Api-Key')))
                self.send_response(200)
                self.end_headers()
                self.wfile.write({'/api/job':json.dumps(JOB).encode(),'/api/printer':json.dumps(PRINTER).encode(),
                                  '/still':image.getvalue()}[self.path])
        def serve(s):
            self.addCleanup(s.server_close)
            self.addCleanup(s.shutdown)
            threading.Thread(target=s.serve_forever,daemon=True).start()
        origin = ThreadingHTTPServer(('127.0.0.1',0),Origin)
        serve(origin)
        base = 'http://127.0.0.1:%d'%origin.server_port
        self.path.write_text(json.dumps(dict(version=2,primary='a',printers=[
            dict(id='a',driver='octoprint',options=dict(self.options,url=base),
                 camera=dict(driver='http-still',options=dict(url=base+'/still')))])))
        self.assertFalse(Fleet.load(self.path,enable_cameras=False).cameras)
        f = Fleet.load(self.path)
        self.addCleanup(f.stop)
        f.start()
        for i in range(150):
            if f.sample('a').reading and f.cameras['a'].read()[1]:
                break
            time.sleep(.01)
        self.assertCountEqual(seen,[('/api/printer','hidden-token'),('/api/job','hidden-token'),('/still',None)])
        f.timelines['a'].observe(f.sample('a'))
        srv = server('127.0.0.1',0,'integration-test',Frames(False,False),fleet=f)
        serve(srv)
        def get(route,auth=True,code=200):
            c = http.client.HTTPConnection(*srv.server_address,timeout=2)
            h = {'Authorization':'Basic '+base64.b64encode(b'workshop:integration-test').decode()}
            c.request('GET','/v2/printers/a'+route,headers=h if auth else {})
            r = c.getresponse()
            data = r.read()
            c.close()
            self.assertEqual(code,r.status)
            self.assertNotIn(b'hidden',data)
            return data
        for route in ('/jobs','/events','/snapshot.jpg'):
            get(route,False,401)
        self.assertEqual(json.loads(get('/jobs'))['jobs'][0]['progress'],12.5)
        self.assertEqual(json.loads(get('/events'))['events'][1]['kind'],'job_observed')
        get('/events/bad',True,404)
        p = json.loads(get(''))['printer']
        self.assertEqual(p['channels'][0]['value'],0)
        self.assertNotIn('layer',p['capabilities']['metrics'])
        with Image.open(io.BytesIO(get('/snapshot.jpg'))) as jpg:
            self.assertEqual((jpg.format,jpg.width),('JPEG',1280))
