"""Built-in adapters and the legacy Android projection. No vendor IDs in workshop.Reading."""
import http.client
from contracts import Profile, COMMON, ELEGOO_FIELDS
import json
import time
from urllib.parse import urlsplit
from workshop import Reading, Sample, Worker, Refused, Registry, secret, validate


def get_json(url, headers, body=None):
    """No redirects or ambient proxies. Never pass authorization on to a new origin."""
    u = urlsplit(url)
    if u.scheme not in ('http','https') or u.username is not None or not u.hostname:
        raise ValueError('Invalid HTTP endpoint')
    cls = http.client.HTTPSConnection if u.scheme == 'https' else http.client.HTTPConnection
    conn = cls(u.hostname, u.port, timeout=5)
    try:
        path = (u.path or '/') + ('?' + u.query if u.query else '')
        conn.request('GET' if body is None else 'POST', path, body, headers)
        response = conn.getresponse()
        if response.status in (401,403):
            raise Refused()
        if response.status != 200:
            raise OSError('Request failed')
        raw = response.read(1048577)
        if len(raw) > 1048576:
            raise ValueError('Response too large')
        return json.loads(raw)
    finally:
        conn.close()


def http_options(options, spec):
    validate(options,spec.required,spec.optional)
    u = urlsplit(options['url'])
    if (u.scheme not in ('http','https') or not u.hostname or u.username is not None
            or u.query or u.fragment or u.path not in ('','/') or u.port==0):
        raise ValueError('Use an HTTP origin without a path or user info')
    key = secret(options,'api_key_env')
    if 'api_key_env' in spec.required and not key:
        raise ValueError('API key required')
    return options['url'].rstrip('/'), {'X-Api-Key':key} if key else {}


class Moonraker(Worker):
    profile = Profile(COMMON+('layer','layers'),False,'http',('url',),('api_key_env',))
    query = '/printer/objects/query?webhooks=state&print_stats=state,info,print_duration&virtual_sdcard=progress&extruder=temperature,target&heater_bed=temperature,target'

    def __init__(self, options):
        super().__init__()
        base, self.headers = http_options(options,self.profile)
        self.url = base + self.query

    def fetch(self):
        start = time.monotonic()
        data = get_json(self.url, self.headers)['result']['status']
        return self.decode(data), int((time.monotonic()-start)*1000)

    @staticmethod
    def decode(data):
        state = data['webhooks']['state']
        if state in ('shutdown','error'):
            return Reading('error')
        if state != 'ready':
            return Reading('initializing')
        stats = data['print_stats']
        phase = {'standby':'idle','printing':'printing','paused':'paused','complete':'complete',
                 'cancelled':'cancelled','error':'error'}.get(stats['state'],'unknown')
        info = stats.get('info') or {}
        frac = data.get('virtual_sdcard',{}).get('progress')
        elapsed = stats.get('print_duration')
        nozzle, bed = data.get('extruder',{}), data.get('heater_bed',{})
        return Reading(phase, progress=round(100*frac,3) if type(frac) in (float,int) and phase != 'idle' else None,
                       layer=info.get('current_layer'), layers=info.get('total_layer'),
                       elapsed_s=int(elapsed) if type(elapsed) in (float,int) else None,
                       nozzle_c=nozzle.get('temperature'), nozzle_target_c=nozzle.get('target'),
                       bed_c=bed.get('temperature'), bed_target_c=bed.get('target'))


SUB = {2075:'printing',2501:'paused',2502:'paused',2505:'paused',2401:'printing',
       2402:'printing',2503:'busy',2504:'cancelled',2077:'complete'}


class ElegooReading(Reading):
    """Keep exact machine codes for v1 without exposing vendor fields on v2."""
    def __init__(self, machine, *args, **kwargs):
        super().__init__(*args, **kwargs)
        self.codes = (machine['status'],machine.get('sub_status',0))


def elegoo(data):
    machine = data['machine_status']
    mode = machine['status']
    phase = {0:'initializing',1:'idle',2:SUB.get(machine.get('sub_status'),'preparing'),14:'error'}.get(mode,'busy')
    job = data.get('print_status',{})
    nozzle, bed = data.get('extruder',{}), data.get('heater_bed',{})
    def count(key):
        n = job.get(key)
        return int(n) if type(n) in (int,float) and 0 <= n < 2**31 else None
    pct = machine.get('progress')
    return ElegooReading(machine,phase, progress=pct if mode==2 and type(pct) in (int,float) and 0<=pct<=100 else None,
                   layer=count('current_layer'), layers=count('total_layer'),
                   elapsed_s=count('elapsed_time_sec'), remaining_s=count('remaining_time_sec'),
                   nozzle_c=nozzle.get('temperature'), nozzle_target_c=nozzle.get('target'),
                   bed_c=bed.get('temperature'), bed_target_c=bed.get('target'),
                   chamber_c=data.get('ztemperature_sensor',{}).get('temperature'))


def legacy(sample):
    result = dict(state=sample.connection, age_ms=sample.age_ms, status={})
    r = sample.reading
    if r is None:
        return result
    state, sub = {'idle':(1,0),'initializing':(0,0),'printing':(2,2075),'paused':(2,2502),
                  'complete':(2,2077),'cancelled':(2,2504),'preparing':(2,0)}.get(r.phase,(99,0))
    if isinstance(r, ElegooReading):
        state, sub = r.codes
    def present(**kw):
        return {k:v for k,v in kw.items() if v is not None}
    result['status'] = dict(machine_status=present(status=state,sub_status=sub,progress=r.progress),
        print_status=present(current_layer=r.layer,total_layer=r.layers,
                             elapsed_time_sec=r.elapsed_s,remaining_time_sec=r.remaining_s),
        extruder=present(temperature=r.nozzle_c,target=r.nozzle_target_c),
        heater_bed=present(temperature=r.bed_c,target=r.bed_target_c),
        ztemperature_sensor=present(temperature=r.chamber_c))
    return result


class Local:
    profile = Profile(ELEGOO_FIELDS,False,'mqtt',('host','serial'),('password_env',))
    def __init__(self, options):
        from printer import PrinterMonitor
        validate(options,['host','serial'],['password_env'])
        self.monitor = PrinterMonitor(options['host'], options['serial'],
                                      secret(options,'password_env','WORKSHOP_LAN_PASSWORD'))

    def start(self):
        self.monitor.start()

    def stop(self):
        self.monitor.stop()

    def snapshot(self):
        raw = self.monitor.snapshot()
        return Sample(raw['state'], raw['age_ms'], elegoo(raw['status']) if raw['state']=='live' else None)


def cloud(options):
    from elegoo_cloud import Cloud
    return Cloud(options)


cloud.profile = Profile(ELEGOO_FIELDS,False,'cloud',('session','serial'),('push',))


def registry():
    from octoprint_driver import OctoPrint
    from phone import Phone
    reg = Registry()
    reg.register('workshop-phone',Phone)
    reg.register('elegoo-lan',Local)
    reg.register('elegoo-cloud',cloud)
    reg.register('moonraker',Moonraker)
    reg.register('octoprint',OctoPrint)
    return reg
