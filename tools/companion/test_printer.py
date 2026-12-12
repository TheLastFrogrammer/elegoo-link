"""Local protocol fixtures. No real printer, credentials or remote broker."""
import json
import socket
import threading
import time
import unittest
from types import SimpleNamespace
from unittest.mock import patch
import printer
from printer import PrinterMonitor, _Session, _Rejected

try:
    import paho.mqtt.client as mqtt
except ImportError:
    mqtt = None


def monitor():
    return PrinterMonitor("192.168.1.20","ABC123","test-only")


class TestMonitor(unittest.TestCase):
    def test_validate(self):
        for args in [('8.8.8.8','SN','code'), ('10.0.0.2','SN/#','code'), ('10.0.0.2','SN','')]:
            with self.assertRaises(ValueError):
                PrinterMonitor(*args)

    def test_status(self):
        owner=monitor()
        a=_Session(owner)
        def msg(topic,body,retain=False):
            a.on_message(None,None,SimpleNamespace(topic=topic,payload=json.dumps(body).encode(),retain=retain))
        a.phase='registering'
        ack=dict(error='ok',client_id=a.cid)
        msg(a.registered,ack,True)
        self.assertEqual(a.phase,'registering')
        msg(a.registered,ack)
        self.assertEqual(a.phase,'ready')
        a.pending=1
        full=dict(id=1,method=1002,result=dict(error_code=0,machine_status=dict(status=2,progress=1),
                  print_status=dict(filename='print.gcode',current_layer=2),password='secret'))
        msg(a.response,dict(full,id=0))
        self.assertIsNone(owner.snapshot()['age_ms'])
        msg(a.response,full)
        self.assertNotIn('secret',str(owner.snapshot()))
        msg(a.delta,dict(id=4,method=6000,result=dict(machine_status=dict(progress=50))))
        snap=owner.snapshot()
        self.assertEqual(snap['status']['machine_status'],{'status':2,'progress':50})
        snap['status'].clear()
        self.assertIn('machine_status',owner.snapshot()['status'])
        with patch('printer.time.monotonic',return_value=owner._seen+45):
            self.assertEqual(owner.snapshot()['state'],'stale')
        msg(a.delta,dict(id=6,method=6000,result=dict(machine_status=dict(progress=75))))
        self.assertEqual(owner.snapshot()['state'],'stale')
        self.assertEqual(owner.snapshot()['status']['machine_status']['progress'],50)
        a.pending=2
        msg(a.response,dict(full,id=2))
        self.assertEqual(owner.snapshot()['state'],'live')
        self.assertEqual(owner.snapshot()['status']['machine_status']['progress'],1)
        a.pending=3
        msg(a.response,dict(id=3,method=1002,result=dict(error_code=1000)))
        self.assertEqual(a.phase,'rejected')

    def test_rejected_subscription(self):
        a=_Session(monitor())
        a.phase,a.mid='subscribing',1
        with self.assertRaises(_Rejected):
            a.on_subscribe(None,None,1,[1,128,1])


def packet(sock,kind,payload):
    length=len(payload)
    header=bytes([kind])
    while length>=128:
        header+=bytes([128+length%128])
        length//=128
    sock.sendall(header+bytes([length])+payload)


def receive(sock):
    def read(n):
        data=sock.recv(n,socket.MSG_WAITALL)
        if len(data)!=n:
            raise EOFError()
        return data
    kind=read(1)[0]
    length=0
    for i in range(4):
        n=read(1)[0]
        length+=(n&127)<<(7*i)
        if n<128:
            break
    return kind,read(length)


def string(value):
    return len(value).to_bytes(2,'big')+value


def publish(sock,topic,data):
    packet(sock,48,string(topic)+json.dumps(data).encode())


@unittest.skipUnless(mqtt, 'Install paho-mqtt to exercise the loopback MQTT broker')
class BrokerTest(unittest.TestCase):
    def run_session(self,broker,refuse=False):
        sock,_=broker.accept()
        with sock:
            sock.settimeout(3)
            kind,payload=receive(sock)
            self.assertEqual(kind,16)
            self.assertTrue(payload.endswith(string(b'elegoo')+string(b'test-only')))
            packet(sock,32,b'\x00\x05' if refuse else b'\x00\x00')
            if refuse:
                return
            kind,sub=receive(sock)
            self.assertEqual(kind,130)
            packet(sock,144,sub[:2]+bytes([1]*3))
            kind,registration=receive(sock)
            self.assertEqual(kind,50)
            prefix=b'elegoo/ABC123/'
            topic=string(prefix+b'api_register')
            self.assertTrue(registration.startswith(topic))
            packet(sock,64,registration[len(topic):len(topic)+2])
            reg=json.loads(registration[len(topic)+2:])
            cid=reg['client_id'].encode()
            response=prefix+cid+b'/api_response'
            registered=prefix+reg['request_id'].encode()+b'/register_response'
            for topic in [response,registered,prefix+b'api_status']:
                self.assertIn(string(topic)+b'\x01',sub)
            publish(sock,registered,dict(error='ok',client_id=cid.decode()))
            kind,body=receive(sock)
            self.assertEqual(kind,48)
            request=string(prefix+cid+b'/api_request')
            self.assertTrue(body.startswith(request))
            self.assertEqual(json.loads(body[len(request):]),dict(method=1002,id=1,params={}))
            publish(sock,response,dict(id=1,method=1002,result=dict(error_code=0,machine_status=dict(status=2,progress=66))))
            self.wait_state('live')
            self.assertEqual(self.owner.snapshot()['status']['machine_status']['progress'],66)

    def wait_state(self,state):
        for _ in range(150):
            if self.owner.snapshot()['state']==state:
                return
            time.sleep(.01)
        self.fail(str(self.owner.snapshot()))

    def test_round_trip_and_refusal(self):
        self.owner=monitor()
        with socket.socket() as broker:
            broker.bind(('127.0.0.1',0))
            broker.listen()
            broker.settimeout(6)
            original=mqtt.Client.connect
            def local(client,host,port,keepalive):
                return original(client,'127.0.0.1',broker.getsockname()[1],keepalive)
            with patch.object(mqtt.Client,'connect',local):
                try:
                    self.owner.start()
                    self.run_session(broker)
                    self.wait_state('disconnected')
                    self.run_session(broker,True)
                    self.wait_state('rejected')
                    self.owner._thread.join(1)
                    self.assertFalse(self.owner._thread.is_alive())
                finally:
                    self.owner.stop()


if __name__=='__main__':
    unittest.main()
