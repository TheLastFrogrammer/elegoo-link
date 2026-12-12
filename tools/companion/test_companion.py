import unittest, http.client
from companion import *
import numpy as np
flir = thermal_module()
from unittest import mock
from contextlib import redirect_stderr

class Test(unittest.TestCase):
    def test_service(self):
        f=Frames(True)
        with server('127.0.0.1',0,'example-only-123456',f) as s:
            thread=threading.Thread(target=s.serve_forever,daemon=True)
            thread.start()
            def read(path,auth=True):
                c=http.client.HTTPConnection(*s.server_address,timeout=3)
                c.request('GET',path,headers={'Authorization':s.auth.decode()} if auth else {})
                r=c.getresponse()
                body=r.read(128) if path=='/stream.mjpg' else r.read()
                c.close()
                return r.status,body
            try:
                self.assertEqual(read('/snapshot.jpg',False)[0],401)
                self.assertEqual(read('/v1/status',False)[0],401)
                self.assertEqual(read('/v1/history')[0],404)
                starting=json.loads(read('/v1/status')[1])
                self.assertFalse(starting["history_enabled"])
                self.assertTrue(starting['simulated'])
                self.assertEqual(starting['version'],1)
                self.assertEqual(starting['thermal'],dict(state='waiting',frame=0,age_ms=None,center_c=None,maximum_c=None))
                self.assertEqual(starting['printer']['state'],'live')
                self.assertEqual(starting['printer']['status']['machine_status']['status'],2)
                self.assertEqual(read('/snapshot.jpg')[0],503)
                self.assertEqual(read('/')[0],404)
                raw=np.full((320,480),29815,dtype='uint16')
                f.put(raw,.01,time.monotonic()-10)
                stale=json.loads(read('/v1/status')[1])['thermal']
                self.assertEqual(stale['state'],'stale')
                self.assertGreaterEqual(stale['age_ms'],10000)
                self.assertIsNone(stale['center_c'])
                self.assertEqual(read('/snapshot.jpg')[0],503)
                f.put(raw,.01,time.monotonic())
                self.assertEqual(json.loads(read('/thermal.json')[1])['center_c'],25)
                self.assertTrue(read('/snapshot.jpg')[1].startswith(b'\xff\xd8'))
                self.assertTrue(read('/stream.mjpg')[1].startswith(b'--frame'))
                self.assertTrue(np.array_equal(np.array(flir.Image.open(io.BytesIO(read('/raw.png')[1]))),raw))
                snapshot=json.loads(read('/v1/status')[1])
                self.assertEqual(snapshot['thermal']['state'],'live')
                self.assertEqual(snapshot['thermal']['center_c'],25)
                self.assertEqual(snapshot['thermal']['maximum_c'],25)
                self.assertEqual(snapshot['thermal']['frame'],2)
                s.history=History()
                self.assertTrue(json.loads(read("/v1/status")[1])["history_enabled"])
                s.history.append(snapshot)
                self.assertEqual(read('/v1/history',False)[0],401)
                timeline=json.loads(read('/v1/history')[1])
                self.assertEqual(timeline['samples'][0]['center_c'],25)
                self.assertEqual(timeline['samples'][0]['nozzle_c'],219.6)
                self.assertIn('at_ms',timeline['samples'][0])
                self.assertTrue(timeline['simulated'])
                self.assertNotIn('filename',str(timeline))
                f.invalidate()
                after=json.loads(read('/v1/status')[1])
                self.assertEqual(after['thermal']['state'],'stale')
                self.assertIsNone(after['thermal']['maximum_c'])
                self.assertEqual(after['printer']['state'],'live')
                self.assertEqual(read('/thermal.json')[0],503)
            finally:
                s.shutdown()
    def test_disabled(self):
        f=Frames(False,False)
        state=status(f,None)
        self.assertFalse(state['simulated'])
        self.assertEqual(state['thermal'],dict(state='disabled',frame=0,age_ms=None,center_c=None,maximum_c=None))
        self.assertEqual(state['printer'],dict(state='disabled',age_ms=None,status={}))
        self.assertIsNone(f.get())

    def test_offline_printer_and_gaps(self):
        monitor=mock.Mock()
        monitor.snapshot.return_value=dict(state='live',age_ms=45000,secret='secret',status={'machine_status':{'progress':95}})
        snap=status(Frames(False),monitor)
        self.assertEqual(snap['printer']['state'],'stale')
        self.assertNotIn('secret',str(snap))
        history=History()
        for _ in range(722):
            history.append(snap)
        self.assertEqual(len(history.read()),720)
        self.assertIsNone(history.read()[0]['progress'])
        monitor.snapshot.side_effect=RuntimeError('error')
        failure=status(Frames(False),monitor)
        self.assertEqual(failure['printer']['state'],'disconnected')
        self.assertEqual(failure['thermal']['state'],'waiting')

    def test_cli(self):
        with redirect_stderr(io.StringIO()):
            for args in (['--demo','--printer','localhost'],['--serial','s'],['--printer','localhost']):
                with self.assertRaises(SystemExit):
                    main(args)
        with mock.patch.dict(os.environ,{'WORKSHOP_PREVIEW_PASSWORD':'example-only-123456'}), \
                mock.patch('companion.capture') as producer, \
                mock.patch('companion.ThreadingHTTPServer.serve_forever'):
            main(['--demo','--no-camera','--port','0','--history'])
            producer.assert_not_called()

    def test_demo(self):
        f=Frames(True)
        stop=threading.Event()
        t=threading.Thread(target=acquire,args=(f,stop),daemon=True)
        t.start()
        try:
            self.assertTrue(f.get(0)[3]['simulated'])
            self.assertGreater(f.get(1)[3]['frame'],1)
        finally:
            stop.set()
            t.join(2)
    def test_bind(self):
        for host in ('0.0.0.0','8.8.8.8'):
            with self.assertRaises(ValueError):server(host,0,'test-password-000',Frames(True))
if __name__=='__main__':unittest.main()
