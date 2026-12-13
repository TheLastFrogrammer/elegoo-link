"""Link Workshop companion. Read-only printer monitoring and optional FLIR preview."""
import re
import argparse, base64, getpass, hmac, io, json, os, threading, time
from fleet import Fleet, Demo, History
from workshop import checked, Sample
from adapters import legacy, Local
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

def status(frames, printer):
    sample = checked(printer) if printer is not None else Sample('disabled')
    return dict(version=1, simulated=frames.demo, thermal=frames.snapshot(), printer=legacy(sample))


class Handler(BaseHTTPRequestHandler):
    timeout = 6  # include initial header read, not just the response

    def send_bytes(self, body, mime, frame=None):
        self.send_response(200)
        self.send_header('Cache-Control','no-store')
        self.send_header('X-Content-Type-Options','nosniff')
        self.send_header('Content-Security-Policy', "default-src 'none'; script-src 'unsafe-inline'; style-src 'unsafe-inline'; connect-src 'self'; img-src 'self'; frame-ancestors 'none'")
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
        fleet = self.server.fleet
        if route == '/archive' and fleet.archive:
            return self.send_bytes(Path(__file__).with_name('archive.html').read_bytes(), 'text/html; charset=utf-8')
        if route == '/dashboard':
            self.send_bytes(Path(__file__).with_name('dashboard.html').read_bytes(), 'text/html; charset=utf-8')
            return
        if route == '/v2/printers':
            payload = dict(version=2, archive_error=bool(fleet.archive and fleet.archive.failed), printers=[fleet.describe(k,self.server.frames) for k in fleet.entries],
                           thermal=self.server.frames.snapshot())
            self.send_bytes(json.dumps(payload,allow_nan=False).encode(),'application/json')
            return
        if route.startswith('/v2/printers/'):
            parts = route.split('/')
            key = parts[3]
            if len(parts)==5 and parts[4]=='snapshot.jpg' and key in fleet.cameras:
                _, data = fleet.cameras[key].read()
                if data is None:
                    return self.send_error(503,'Camera unavailable')
                return self.send_bytes(data,'image/jpeg')
            if len(parts)==5 and parts[4]=='jobs' and key in fleet.timelines:
                payload = dict(version=2,id=key,simulated=self.server.frames.demo,
                               jobs=fleet.timelines[key].recent())
            elif len(parts) in (5,6) and parts[4]=='events' and key in fleet.timelines:
                args = {}
                if len(parts)==6:
                    match = re.fullmatch(r'([0-9a-f]{16})-([0-9]{1,16})',parts[5])
                    if not match:
                        return self.send_error(404)
                    args = dict(epoch=match[1],after=int(match[2]),timeout=15)
                payload = dict(version=2,id=key,simulated=self.server.frames.demo,
                               **fleet.timelines[key].changes(**args))
            elif (len(parts)==6 and key in fleet.entries and fleet.archive
                    and parts[4]=='archive' and parts[5].removesuffix('.csv') in tuple('0123456')):
                import sqlite3
                from archive import export
                day = int(parts[5][0])
                driver = fleet.entries[key][1]
                try:
                    rows = fleet.archive.read(key,driver,day)
                except sqlite3.Error:
                    return self.send_error(503,'Archive unavailable')
                if parts[5].endswith('.csv'):
                    return self.send_bytes(export(rows),'text/csv; charset=utf-8')
                payload = dict(version=2,id=key,driver=driver,simulated=self.server.frames.demo,
                               day=day,samples=rows,archive_error=fleet.archive.failed)
            elif key in fleet.entries and len(parts)==4:
                payload = dict(version=2,printer=fleet.describe(key,self.server.frames))
            elif len(parts)==5 and parts[4]=='history' and key in fleet.histories:
                payload = dict(version=2,id=key,simulated=self.server.frames.demo,
                               interval_s=5,samples=fleet.histories[key].read())
            else:
                self.send_error(404)
                return
            self.send_bytes(json.dumps(payload,allow_nan=False).encode(),'application/json')
            return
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
        self.send_header('X-Content-Type-Options','nosniff')
        self.send_header('Content-Security-Policy', "default-src 'none'; script-src 'unsafe-inline'; style-src 'unsafe-inline'; connect-src 'self'; img-src 'self'; frame-ancestors 'none'")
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

def server(host, port, password, frames, printer=None, history=None, fleet=None):
    addr = IPv4Address(host)
    if not (addr.is_loopback or addr.is_private or str(addr).startswith('100.') and 64 <= addr.packed[1] <= 127) or addr.is_unspecified or addr.is_multicast:
        raise ValueError('Use a specific private or VPN IPv4 address')
    if not password.isascii() or not password.isprintable() or not 16 <= len(password) <= 256:
        raise ValueError('Use a unique printable ASCII password of 16 to 256 characters')
    if frames.demo and (printer is not None or fleet is not None):
        raise ValueError("Do not mix simulation and real printer telemetry")
    httpd = ThreadingHTTPServer((host,port),Handler)
    httpd.auth = b'Basic '+base64.b64encode(('workshop:'+password).encode())
    if fleet is None:
        name = 'demo' if frames.demo else 'elegoo-lan' if printer else 'camera'
        fleet = Fleet({'main':('Workshop',name,Demo() if frames.demo else printer)},'main')
        if history is not None:
            fleet.histories['main'] = history
    httpd.fleet = fleet
    httpd.frames = frames
    httpd.history = fleet.histories.get(fleet.primary)
    httpd.printer = fleet.entries[fleet.primary][2]
    return httpd

def main(argv=None):
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument('--bind', default='127.0.0.1', help='Private IPv4 address, defaults to local only')
    p.add_argument('--port', type=int, help='8765 by default, 8766 with --phone-session')
    mode = p.add_mutually_exclusive_group()
    mode.add_argument('--drivers',action='store_true',help='List built-in adapters and their option names')
    mode.add_argument('--demo', action='store_true', help='Simulated printer and camera, no device connections')
    mode.add_argument('--config', help='Version 2 printer fleet JSON')
    mode.add_argument('--phone-session',help='Read a paired Link Workshop Android host')
    mode.add_argument('--printer', metavar='HOST', help='Optional LAN printer address')
    p.add_argument('--serial', help='Serial number of the LAN printer')
    p.add_argument('--no-camera', action='store_true', help='Disable all image capture')
    p.add_argument('--no-thermal', action='store_true', help='Disable FLIR while keeping per-printer cameras')
    p.add_argument('--history', action='store_true', help='Enable /v1/history, the last 720 five-second samples in RAM')
    p.add_argument('--archive', metavar='FILE', help='Persist seven days of samples in SQLite. Enables history.')
    p.add_argument('--check',action='store_true',help='Validate --config without starting monitors')
    args = p.parse_args(argv)
    if args.port is None:
        args.port = 8766 if args.phone_session else 8765
    if not 0 <= args.port <= 65535:
        p.error('Port must be between 0 and 65535')
    if args.drivers:
        import adapters, cameras
        def catalog(reg):
            return dict(builtin=reg.catalog(),installed=sorted(ep.name for ep in reg.installed()))
        print(json.dumps(dict(printers=catalog(adapters.registry()),cameras=catalog(cameras.registry())),indent=2))
        return
    if args.check and not args.config:
        p.error('--check needs --config')
    if args.archive:
        args.history = True
    if bool(args.printer) != bool(args.serial):
        p.error('Provide --printer and --serial together')
    frames = Frames(args.demo, enabled=not (args.no_camera or args.no_thermal))
    monitor = None
    fleet = None
    try:
        if args.config:
            fleet = Fleet.load(args.config,args.history,enable_cameras=not args.no_camera)
        elif args.phone_session:
            from phone import Phone
            driver = Phone(dict(session=args.phone_session))
            fleet = Fleet({'phone':('Phone host','workshop-phone',driver)},'phone',args.history)
        elif args.printer:
            monitor = Local(dict(host=args.printer,serial=args.serial))
        if args.check:
            print('Validated',len(fleet.entries),'printer(s) and',len(fleet.cameras),'camera(s). No live checks performed.')
            return
    except (KeyError,TypeError,ValueError,OSError,AttributeError,ImportError) as exc:
        p.error("Check printer configuration, environment and session permissions (" + type(exc).__name__ + ")")
    stop = threading.Event()
    password = os.getenv('WORKSHOP_PREVIEW_PASSWORD') or getpass.getpass('Companion preview password: ')
    history = History() if args.history else None
    try:
        listener = server(args.bind, args.port, password, frames, monitor, history, fleet)
    except OSError:
        p.error('Cannot listen here. Check the bind address and choose a free port. Android hosting usually uses 8765.')
    with listener as httpd:
        if args.archive:
            import sqlite3
            from archive import Archive
            try:
                httpd.fleet.archive = Archive(args.archive, frames.demo)
            except (sqlite3.Error, OSError, ValueError):
                p.error('Check archive path and permissions. Use separate databases for demo and real data.')
        sampler = None
        thread = threading.Thread(target=capture, args=(frames,stop), daemon=True)
        try:
            httpd.fleet.start()
            if frames.enabled:
                thread.start()
            if httpd.fleet.timelines or history is not None:
                sampler = threading.Thread(target=httpd.fleet.run, args=(frames, stop), daemon=True)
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
            httpd.fleet.stop()
            if thread.is_alive():
                thread.join(timeout=6)


if __name__=='__main__':
    main()
