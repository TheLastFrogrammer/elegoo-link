"""Link Workshop companion. Read-only printer monitoring and optional FLIR preview."""
import argparse, base64, getpass, hmac, io, json, os, threading, time
from collections import deque
from functools import lru_cache
from importlib.util import module_from_spec, spec_from_file_location
from pathlib import Path
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from ipaddress import IPv4Address

MAX_AGE = 5

@lru_cache(maxsize=1)
def thermal_module():
    """Load the bundled or repository camera helper only when imaging is enabled."""
    folder = Path(__file__).resolve().parent
    helper = folder / "flir_snapshot.py"
    if not helper.is_file():
        helper = folder.parent / "thermal" / "flir_snapshot.py"
    spec = spec_from_file_location("flir_snapshot", helper)
    module = module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


class Frames:
    def __init__(self, demo, enabled=True):
        self.enabled = enabled
        self.demo = demo
        self.captured = None
        self.cv = threading.Condition()
        self.seq = 0
        self.latest = None

    def snapshot(self):
        """Keep the age but never supply old temperatures as current measurements."""
        with self.cv:
            age = None if self.captured is None else max(0, int((time.monotonic()-self.captured)*1000))
            state = ('disabled' if not self.enabled else 'waiting' if age is None
                     else 'stale' if self.latest is None or age >= MAX_AGE*1000 else 'live')
            meta = self.latest[3] if state == 'live' else {}
            return dict(state=state, frame=self.seq, age_ms=age,
                        center_c=meta.get('center_c'), maximum_c=meta.get('maximum_c'))

    def put(self, raw, scale, captured):
        import numpy as np
        from PIL import ImageDraw
        flir = thermal_module()
        if not self.enabled:
            raise RuntimeError('Camera disabled')
        c = flir.to_celsius(raw, scale)
        if not np.isfinite(c).all() or c.min() < -60 or c.max() > 2000:
            raise ValueError('Invalid scale or frame')
        image = flir.render(c, 1)
        if self.demo:
            ImageDraw.Draw(image).text((8, 8), 'SIMULATED', fill='white', stroke_width=2, stroke_fill='black')
        output = io.BytesIO()
        image.save(output, 'JPEG', quality=85)
        raw_png = io.BytesIO()
        flir.Image.fromarray(raw).save(raw_png, 'PNG')
        h, w = raw.shape
        with self.cv:
            self.captured = captured
            self.seq += 1
            meta = dict(frame=self.seq, simulated=self.demo, kelvin_per_count=scale,
                        center_c=round(float(c[h//2, w//2]), 2), maximum_c=round(float(c.max()), 2))
            self.latest = captured, output.getvalue(), raw_png.getvalue(), meta
            self.cv.notify_all()

    def get(self, previous=None):
        with self.cv:
            if previous is not None:
                self.cv.wait_for(lambda: self.seq != previous or (previous != 0 and self.latest is None), MAX_AGE)
            if self.latest and self.seq != previous and time.monotonic()-self.latest[0] < MAX_AGE:
                return self.latest
        return None

    def invalidate(self):
        with self.cv:
            self.latest = None
            self.cv.notify_all()

def acquire(frames, stop):
    import numpy as np
    flir = thermal_module()
    if frames.demo:
        y,x = np.ogrid[:320,:480]
        while not stop.is_set():
            start = time.monotonic()
            raw = 29515 + 4200*np.exp(-((x-240-95*np.sin(start))**2+(y-140)**2)/4900)
            frames.put(raw.astype('uint16'), .01, start)
            stop.wait(.5)
        return
    arv, cam = flir.open_camera()
    if arv.get_n_devices() != 1 or cam.get_model_name().upper().removeprefix('FLIR ').strip() not in ('A35','A65','A15','A5'):
        raise RuntimeError('Use a single supported FLIR Ax5 on the camera interface')
    flir.set_up(cam)
    dev = cam.get_device()
    fmt = dev.get_string_feature_value('IRFormat').lower()
    resolution = (dev.get_string_feature_value('TemperatureLinearResolution') or '').lower() if flir.has(dev,'TemperatureLinearResolution') else ''
    if not fmt.startswith('temperaturelinear') or dev.get_string_feature_value('PixelFormat') != 'Mono16':
        raise RuntimeError('Need a confirmed temperature-linear Mono16 feed')
    if fmt not in ('temperaturelinear10mk','temperaturelinear100mk') and resolution not in ('low','high'):
        raise RuntimeError('Unrecognized temperature scale')
    scale = flir.scale_for(fmt, resolution)
    while not stop.is_set():
        start = time.monotonic()
        raw = flir.grab(arv, cam)
        frames.put(raw, scale, time.monotonic())
        stop.wait(max(0, .5-(time.monotonic()-start)))

def capture(frames, stop):
    delay = 2
    while not stop.is_set():
        before = frames.seq
        try:
            acquire(frames, stop)
        except (Exception, SystemExit) as exc:
            frames.invalidate()
            if frames.seq != before:
                delay = 2
            print('Camera unavailable:',str(exc),'Retry in',delay,'seconds',flush=True)
            stop.wait(delay)
            delay = min(delay*2,60)

class DemoPrinter:
    """Use the Android test fixture on a simulated run, even without imaging libraries."""
    def __init__(self):
        self.start_time = time.monotonic()

    def snapshot(self):
        elapsed = max(0, int(time.monotonic()-self.start_time))
        layer = 87 + (elapsed//10) % 125
        status = {
            'machine_status': {'status': 2, 'sub_status': 2075, 'progress': round(100*layer/212)},
            'print_status': {'filename': 'Simulated_Benchy.gcode', 'current_layer': layer,
                             'total_layer': 212, 'remaining_time_sec': (212-layer)*10 - elapsed%10},
            'extruder': {'temperature': 219.6, 'target': 220},
            'heater_bed': {'temperature': 59.8, 'target': 60},
            'ztemperature_sensor': {'temperature': 31.0}
        }
        return dict(state='live', age_ms=0, status=status)


def status(frames, printer):
    device = dict(state='disabled', age_ms=None, status={})
    if printer is not None:
        try:
            info = printer.snapshot()
            # Return only public state, never monitor internals such as host or credentials.
            device = {k: info[k] for k in ('state', 'age_ms', 'status')}
            if not isinstance(device['status'], dict) or device['state'] not in (
                    'disabled','connecting','live','stale','disconnected','rejected'):
                raise ValueError('Invalid printer snapshot')
            age = device['age_ms']
            if device['state'] == 'live' and (age is None or age >= 45000):
                device['state'] = 'stale'
            json.dumps(device, allow_nan=False)
        except Exception:
            device = dict(state='disconnected', age_ms=None, status={})
    return dict(version=1, simulated=frames.demo, thermal=frames.snapshot(), printer=device)


class History:
    """Optional, in-memory, identifier-free telemetry, max one hour at five-second intervals."""
    def __init__(self):
        self.samples = deque(maxlen=720)
        self.lock = threading.Lock()

    def append(self, snapshot):
        printer, thermal = snapshot['printer'], snapshot['thermal']
        data = printer['status'] if printer['state']=='live' else {}
        def number(group, key):
            section = data.get(group)
            value = section.get(key) if isinstance(section,dict) else None
            return value if type(value) in (int,float) else None
        row = dict(at_ms=time.time_ns()//1_000_000,
                   printer_age_ms=printer['age_ms'], thermal_age_ms=thermal['age_ms'],
                   progress=number('machine_status','progress'), layer=number('print_status','current_layer'),
                   nozzle_c=number('extruder','temperature'), bed_c=number('heater_bed','temperature'),
                   maximum_c=thermal['maximum_c'], center_c=thermal['center_c'])
        with self.lock:
            self.samples.append(row)

    def run(self, frames, printer, stop):
        while not stop.is_set():
            self.append(status(frames, printer))
            stop.wait(5)

    def read(self):
        with self.lock:
            return list(self.samples)


class Handler(BaseHTTPRequestHandler):
    timeout = 6  # include initial header read, not just the response

    def send_bytes(self, body, mime, frame=None):
        self.send_response(200)
        self.send_header('Cache-Control','no-store')
        if frame is not None:
            self.send_header('X-Frame', str(frame))
        self.send_header('Content-Type',mime)
        self.send_header('Content-Length',str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def log_message(self,*args):
        pass

    def do_GET(self):
        auth = self.headers.get('Authorization','').encode('latin1')
        if not hmac.compare_digest(auth,self.server.auth):
            self.send_response(401)
            self.send_header('WWW-Authenticate','Basic realm="Link Workshop"')
            self.end_headers()
            return
        route = self.path
        if route == '/v1/history' and self.server.history is not None:
            timeline = dict(version=1, simulated=self.server.frames.demo,
                            interval_s=5, samples=self.server.history.read())
            self.send_bytes(json.dumps(timeline, allow_nan=False).encode(), 'application/json')
            return
        if route == '/v1/status':
            snapshot = status(self.server.frames, self.server.printer)
            snapshot['history_enabled'] = self.server.history is not None
            self.send_bytes(json.dumps(snapshot, allow_nan=False).encode(), 'application/json')
            return
        if route not in ('/snapshot.jpg','/stream.mjpg','/raw.png','/thermal.json'):
            self.send_error(404)
            return
        frame = self.server.frames.get()
        if frame is None:
            self.send_error(503,'No fresh camera data')
            return
        _, jpeg, raw, meta = frame
        if route == '/snapshot.jpg':
            return self.send_bytes(jpeg, 'image/jpeg', meta['frame'])
        if route == '/raw.png':
            return self.send_bytes(raw, 'image/png', meta['frame'])
        if route == '/thermal.json':
            return self.send_bytes(json.dumps(meta).encode(), 'application/json', meta['frame'])
        self.send_response(200)
        self.send_header('Cache-Control','no-store')
        self.send_header('X-Frame',str(meta['frame']))
        self.send_header('Content-Type','multipart/x-mixed-replace; boundary=frame')
        self.end_headers()
        try:
            while frame:
                _, jpeg, _, meta = frame
                self.wfile.write(b'--frame\r\nContent-Type: image/jpeg\r\nContent-Length: %d\r\n\r\n'%len(jpeg)+jpeg+b'\r\n')
                frame = self.server.frames.get(meta['frame'])
        except (ConnectionError,TimeoutError):
            pass

def server(host, port, password, frames, printer=None, history=None):
    addr = IPv4Address(host)
    if not (addr.is_loopback or addr.is_private or str(addr).startswith('100.') and 64 <= addr.packed[1] <= 127) or addr.is_unspecified or addr.is_multicast:
        raise ValueError('Use a specific private or VPN IPv4 address')
    if not password.isascii() or not password.isprintable() or not 16 <= len(password) <= 256:
        raise ValueError('Use a unique printable ASCII password of 16 to 256 characters')
    if frames.demo and printer is not None:
        raise ValueError("Do not mix simulation and real printer telemetry")
    httpd = ThreadingHTTPServer((host,port),Handler)
    httpd.auth = b'Basic '+base64.b64encode(('workshop:'+password).encode())
    httpd.history = history
    httpd.frames = frames
    httpd.printer = DemoPrinter() if frames.demo else printer
    return httpd

def main(argv=None):
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument('--bind', default='127.0.0.1', help='Private IPv4 address, defaults to local only')
    p.add_argument('--port', type=int, default=8765)
    mode = p.add_mutually_exclusive_group()
    mode.add_argument('--demo', action='store_true', help='Simulated printer and camera, no device connections')
    mode.add_argument('--printer', metavar='HOST', help='Optional LAN printer address')
    p.add_argument('--serial', help='Serial number of the LAN printer')
    p.add_argument('--no-camera', action='store_true', help='Run without a camera or imaging libraries')
    p.add_argument('--history', action='store_true', help='Enable /v1/history, the last 720 five-second samples in RAM')
    args = p.parse_args(argv)
    if bool(args.printer) != bool(args.serial):
        p.error('Provide --printer and --serial together')
    frames = Frames(args.demo, enabled=not args.no_camera)
    monitor = None
    if args.printer:
        lan_password = os.getenv('WORKSHOP_LAN_PASSWORD')
        if not lan_password:
            p.error('Set WORKSHOP_LAN_PASSWORD for the printer')
        from printer import PrinterMonitor
        monitor = PrinterMonitor(args.printer, args.serial, lan_password)
    stop = threading.Event()
    password = os.getenv('WORKSHOP_PREVIEW_PASSWORD') or getpass.getpass('Companion preview password: ')
    history = History() if args.history else None
    with server(args.bind, args.port, password, frames, monitor, history) as httpd:
        sampler = None
        thread = threading.Thread(target=capture, args=(frames,stop), daemon=True)
        try:
            if monitor is not None:
                monitor.start()
            if frames.enabled:
                thread.start()
            if history is not None:
                sampler = threading.Thread(target=history.run, args=(frames, httpd.printer, stop), daemon=True)
                sampler.start()
            print('Serving', *httpd.server_address, 'simulated' if args.demo else 'live mode',
                  'camera enabled' if frames.enabled else 'camera disabled', flush=True)
            httpd.serve_forever()
        except KeyboardInterrupt:
            pass
        finally:
            stop.set()
            if sampler is not None and sampler.is_alive():
                sampler.join(timeout=1)
            if monitor is not None:
                monitor.stop()
            if thread.is_alive():
                thread.join(timeout=6)


if __name__=='__main__':
    main()
