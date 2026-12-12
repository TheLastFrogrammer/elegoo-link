"""Optional CC2 LAN Only monitor. Mirrors Cc2Session/Cc2Codec's registration and status reads.

The only application messages produced here are registration, PING and GetStatus.
There is deliberately no caller-supplied topic, operation or payload.
"""
from copy import deepcopy
import ipaddress
import json
import math
import re
import secrets
import threading
import time


_FIELDS = {
    "machine_status": ("status", "sub_status", "progress"),
    "print_status": ("current_layer", "total_layer", "remaining_time_sec",
                     "elapsed_time_sec", "filename"),
    "extruder": ("temperature", "target"),
    "heater_bed": ("temperature", "target"),
    "ztemperature_sensor": ("temperature", "target"),
}


def _readings(result):
    # Do not proxy arbitrary fields from the printer (for example network info).
    groups = {}
    for group, names in _FIELDS.items():
        row = result.get(group)
        if not isinstance(row, dict):
            continue
        values = {}
        for name in names:
            value = row.get(name)
            if name == "filename":
                if isinstance(value, str) and value.isprintable():
                    values[name] = value[:256]
            elif group == "machine_status" and name == "status":
                if type(value) is int and 0 <= value < 1000000:
                    values[name] = value
            elif type(value) in (float, int) and -1e9 < value < 1e9 and math.isfinite(value):
                values[name] = value
        if values:
            groups[group] = values
    return groups


class _Rejected(Exception):
    """An explicit refusal is terminal. Never ask the printer to evict another client."""


def _client(mqtt, cid):
    args = dict(client_id=cid, clean_session=True, protocol=mqtt.MQTTv311)
    if hasattr(mqtt, 'CallbackAPIVersion'):
        args['callback_api_version'] = mqtt.CallbackAPIVersion.VERSION2
    return mqtt.Client(**args)


class PrinterMonitor:
    def __init__(self, host, serial, password):
        address = ipaddress.IPv4Address(host)
        if not any(address in ipaddress.ip_network(net) for net in
                   ('10.0.0.0/8', '172.16.0.0/12', '192.168.0.0/16')):
            raise ValueError("Use the printer's private LAN IPv4 address")
        if not re.fullmatch(r'[A-Za-z0-9_-]{1,64}', serial):
            raise ValueError("Use the serial number on the printer")
        if not password or not password.strip() or len(password) > 256 or not password.isprintable():
            raise ValueError("Supply the LAN access code")
        self._host, self._serial, self._password = str(address), serial, password
        self._lock = threading.Lock()
        self._stop = threading.Event()
        self._thread = None
        self._state, self._seen, self._status = 'disconnected', None, {}

    def snapshot(self):
        with self._lock:
            age = None if self._seen is None else max(0, int(1000*(time.monotonic()-self._seen)))
            state = self._state
            if state == 'live' and (age is None or age >= 45000):
                state = 'stale'
            return dict(state=state, age_ms=age, status=deepcopy(self._status))

    def _set(self, state, readings=None):
        with self._lock:
            self._state = state
            if readings is not None:
                self._status = deepcopy(readings)
                self._seen = time.monotonic()

    def start(self):
        if self._thread is not None or self._stop.is_set():
            return
        try:
            import paho.mqtt.client as mqtt
        except ImportError:
            raise RuntimeError('Install python3-paho-mqtt to enable printer monitoring') from None
        self._thread = threading.Thread(target=self._run, args=(mqtt,), name='cc2-status', daemon=True)
        self._thread.start()

    def stop(self):
        self._stop.set()
        if self._thread:
            self._thread.join(timeout=7)
        self._set('disconnected')

    def _run(self, mqtt):
        delay = 2
        while not self._stop.is_set():
            self._set('connecting')
            before = self._seen
            try:
                session = _Session(self)
                client = _client(mqtt, session.cid)
                try:
                    session.run(client)
                finally:
                    try:
                        client.disconnect()
                    except OSError:
                        pass
            except _Rejected:
                self._set('rejected')
                return
            except (OSError, RuntimeError, ValueError):
                # Neither topics, credentials, raw replies nor exception strings go to logs.
                pass
            self._set('disconnected')
            if before != self._seen:
                delay = 2
            self._stop.wait(delay)
            delay = min(60, 2*delay)


class _Session:
    """One loop owns MQTT callbacks, timers and the full/partial status baseline."""
    def __init__(self, owner):
        self.owner = owner
        base = 'elegoo/' + owner._serial + '/'
        self.cid = '1_PC_' + str(1000 + secrets.randbelow(9000))
        self.request = self.cid + '_req'
        self.registration = base + 'api_register'
        self.registered = base + self.request + '/register_response'
        self.api = base + self.cid + '/api_request'
        self.response = base + self.cid + '/api_response'
        self.delta = base + 'api_status'
        self.phase = 'connecting'
        self.baseline = None
        self.sequence = self.pending = None
        self.number = 0

    def run(self, client):
        client.username_pw_set('elegoo', self.owner._password)
        client.on_connect = self.on_connect
        client.on_subscribe = self.on_subscribe
        client.on_message = self.on_message
        if hasattr(client, 'connect_timeout'):
            client.connect_timeout = 5
        if client.connect(self.owner._host, 1883, 20):
            raise ConnectionError()
        self.deadline = time.monotonic() + 8
        while not self.owner._stop.is_set():
            if client.loop(timeout=.5):
                raise ConnectionError()
            if self.phase == 'rejected':
                raise _Rejected()
            now = time.monotonic()
            if now >= self.deadline:
                raise TimeoutError()
            if self.phase == 'ready':
                if now >= self.ping:
                    self._publish(client, self.api, {'type': 'PING'})
                    self.ping = now + 10
                if now >= self.poll:
                    self.number += 1
                    self.pending = self.number
                    self._publish(client, self.api, {'id': self.pending, 'method': 1002, 'params': {}})
                    self.poll = now + 15

    @staticmethod
    def _publish(client, topic, data, qos=0):
        if client.publish(topic, json.dumps(data), qos=qos, retain=False).rc:
            raise ConnectionError()

    def on_connect(self, client, userdata, flags, code, properties=None):
        if code != 0:
            if code in (3, 136, 137) or getattr(code,'value',None) in (136,137):
                raise ConnectionError()
            # Paho may return a failure rc from loop() immediately after this callback.
            raise _Rejected()
        self.phase = 'subscribing'
        rc, self.mid = client.subscribe([(self.response,1),(self.delta,1),(self.registered,1)])
        if rc:
            raise ConnectionError()

    def on_subscribe(self, client, userdata, mid, qos, properties=None):
        if self.phase != 'subscribing' or self.mid != mid:
            return
        if len(qos) != 3 or any(grant not in (0,1) for grant in qos):
            raise _Rejected()
        self.phase = 'registering'
        self.deadline = time.monotonic() + 8
        self._publish(client, self.registration, dict(client_id=self.cid,request_id=self.request), 1)

    def on_message(self, client, userdata, msg):
        if msg.retain or len(msg.payload) > 2*1024*1024:
            return
        try:
            body = json.loads(msg.payload)
        except (ValueError, RecursionError):
            return
        if not isinstance(body,dict):
            return
        now = time.monotonic()
        if self.phase == 'registering' and msg.topic == self.registered:
            if body.get('error') != 'ok' or body.get('client_id') != self.cid:
                self.phase = 'rejected'
                return
            self.phase = 'ready'
            self.poll, self.ping, self.deadline = now, now+10, now+30
            return
        result = body.get('result')
        if self.phase != 'ready' or not isinstance(result,dict):
            return
        if msg.topic == self.response and body.get('method') == 1002:
            if self.pending is None or body.get('id') != self.pending:
                return
            self.pending = None
            if result.get('error_code') == 1000:
                self.phase = 'rejected'
                return
            if result.get('error_code') != 0:
                return
            status = _readings(result)
            if 'status' not in status.get('machine_status',{}):
                return
            self.baseline, self.sequence = status, None
            self.deadline = now + 60
        elif msg.topic == self.delta and body.get('method') == 6000 and self.baseline is not None:
            seq = body.get('id')
            if type(seq) is int and seq >= 0:
                if self.sequence is not None and seq not in (0, self.sequence+1):
                    # Keep the last known sample, but require a complete refresh before merging.
                    self.owner._set('stale')
                    self.baseline = None
                    return
                self.sequence = seq
            changes = _readings(result)
            if not changes:
                return
            for group, fields in changes.items():
                self.baseline.setdefault(group,{}).update(fields)
        else:
            return
        self.owner._set('live', self.baseline)
