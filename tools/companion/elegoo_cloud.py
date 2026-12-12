"""Read-only cloud adapter based on the Android CloudApi and CloudLive contracts."""
import argparse
import json
import os
from pathlib import Path
import re
import tempfile
import time
from urllib.parse import urlencode, urlsplit
import uuid

from adapters import elegoo, get_json, cloud
from printer import _readings
from workshop import Sample, Worker, Refused, validate

ROOT = '/api/v1/device-management-server/'
REGIONS = {'global':'elegoo.com','china':'elegoo.com.cn'}


def seconds(value):
    n = int(value or 0)
    return n/1000 if n > 100_000_000_000 else n


def save(path, account):
    """Store a dedicated session outside the checkout. Replace only after a complete write."""
    path.parent.mkdir(mode=0o700, parents=True, exist_ok=True)
    fd, tmp = tempfile.mkstemp(dir=path.parent)
    try:
        with os.fdopen(fd,'w',encoding='utf8') as f:
            json.dump(account,f)
            f.flush()
            os.fsync(f.fileno())
        os.replace(tmp,path)
    finally:
        Path(tmp).unlink(missing_ok=True)


class Account:
    def __init__(self, path):
        self.path = Path(path).expanduser()
        if self.path.is_symlink() or (os.name=='posix' and self.path.stat().st_mode & 0o077):
            raise ValueError('Session must be private')
        self.data = json.loads(self.path.read_text(encoding='utf8'))
        self.base = 'https://matrix.' + REGIONS[self.data['region']]
        if not self.data.get('accessToken') or not self.data.get('userId'):
            raise ValueError('Incomplete session')

    def request(self, path, body=None):
        headers = {'Accept':'application/json','User-Agent':'LinkWorkshop/0.3',
                   'User-Lang':'en','X-Client-Request-Id':str(uuid.uuid4())}
        if body is None:
            headers['Authorization'] = 'Bearer ' + self.data['accessToken']
        else:
            headers['Content-Type'] = 'application/json'
            body = json.dumps(body).encode()
        result = get_json(self.base + path,headers,body)
        code = int(result['code'])
        if code in (401,403) or (body is not None and 400 <= code < 500 and code != 429):
            raise Refused()
        if code:
            raise OSError('Cloud service unavailable')
        return result['data']

    def renew(self):
        token = self.data.get('refreshToken')
        if not token:
            raise Refused()
        fresh = self.request('/api/v1/account-center-server/account-auth/token/refresh',
                             {'refreshToken':token,'clientId':'account'})
        access = fresh.get('token') or fresh.get('accessToken')
        if not access or str(fresh.get('accountId') or self.data['userId']) != str(self.data['userId']):
            raise Refused()
        updated = dict(self.data, accessToken=access, refreshToken=fresh.get('refreshToken') or token,
                       accessTokenExpireTime=fresh.get('accessTokenExpireTime',fresh.get('expiresTime',0)))
        try:
            save(self.path,updated)
        except OSError:
            raise Refused() from None
        self.data = updated

    def devices(self):
        expiry = seconds(self.data.get('accessTokenExpireTime'))
        if expiry and expiry < time.time()+60:
            self.renew()
            return self.request(ROOT+'device/list')
        try:
            return self.request(ROOT+'device/list')
        except Refused:
            self.renew()
            return self.request(ROOT+'device/list')


class Reports:
    """Merge timestamped REST fields and MQTT deltas, never renew freshness on HTTP success."""
    def __init__(self):
        self.values = {}
        self.times = {}
        self.offline = False

    def merge(self, group, key, value, stamp):
        if not isinstance(key,str):
            return
        if not 0 < stamp <= time.time()+30 or stamp < self.times.get((group,key),0):
            return
        if isinstance(value,str):
            try:
                value = json.loads(value)
            except ValueError:
                return
        if type(value) not in (int,float):
            return
        clean = _readings({group:{key:value}})
        if key=='filename' or group not in clean or key not in clean[group]:
            return
        self.values.setdefault(group,{})[key] = value
        self.times[group,key] = stamp

    def full(self, data):
        for group, items in data.items():
            if not isinstance(items,list):
                continue
            for item in items:
                if isinstance(item,dict):
                    self.merge(group,item.get('reportLinkKey'),item.get('reportValue'),
                               seconds(item.get('updateTime')))

    def push(self, msg, serial):
        if msg.retain or len(msg.payload)>1048576:
            return
        packet = json.loads(msg.payload)
        if packet.get('deviceCode') != serial:
            return
        if msg.topic.endswith('/device/onoffline'):
            self.offline = int(packet['onlineStatus']) != 1
            if self.offline:
                self.values.clear()
                self.times.clear()
            return
        if not msg.topic.endswith('/device/data'):
            return
        data = packet['reportValue']
        if isinstance(data,str):
            data = json.loads(data)
        stamp = time.time()
        for group, fields in data.items():
            if isinstance(fields,dict):
                for key,value in fields.items():
                    self.merge(group,key,value,stamp)

    def sample(self):
        if self.offline:
            return Sample('disconnected')
        if 'status' not in self.values.get('machine_status',{}):
            return Sample('connecting')
        now = time.time()
        newest = max(self.times.values())
        age = max(0,int((now-newest)*1000))
        if age >= 45000 or newest > now+30:
            return Sample('stale',age)
        # Status, setpoints and layer are change-only. Actual temperatures must expire separately.
        data = {group:dict(items) for group,items in self.values.items()}
        for group,items in data.items():
            if now-self.times.get((group,'temperature'),0)>=45:
                items.pop('temperature',None)
        return Sample('live',age,elegoo(data))


def broker(info):
    import paho.mqtt.client as mqtt
    uri = urlsplit(info['host'])
    if uri.scheme not in ('wss','mqtts','ssl') or not uri.hostname or uri.username is not None:
        raise ValueError('Only encrypted cloud brokers are supported')
    cid = info['mqttClientId']
    if not re.fullmatch('[A-Za-z0-9_-]{1,128}',cid):
        raise ValueError('Invalid client ID')
    ws = uri.scheme=='wss'
    kwargs = {'client_id':cid, 'transport':'websockets' if ws else 'tcp'}
    if hasattr(mqtt,'CallbackAPIVersion'):
        kwargs['callback_api_version'] = mqtt.CallbackAPIVersion.VERSION2
    c = mqtt.Client(**kwargs)
    c.username_pw_set(info['mqttUserName'],info['mqttPassword'])
    c.tls_set()
    if ws:
        c.ws_set_options(path=(uri.path or '/mqtt') + ('?'+uri.query if uri.query else ''))
    def connected(client, userdata, flags, reason, properties=None):
        if reason != 0:
            raise OSError('Broker refused connection')
        base = 'app/v1/'+cid+'/device/'
        if client.subscribe([(base+'data',0),(base+'onoffline',0)])[0]:
            raise OSError('Subscription failed')
    c.on_connect = connected
    c.connect(uri.hostname,uri.port or (443 if ws else 8883),60)
    return c


class Cloud(Worker):
    profile = cloud.profile
    def __init__(self, options):
        validate(options,['session','serial'],['push'])
        super().__init__()
        self.exclusive_resource = ('session',Path(options['session']).expanduser().resolve())
        self.account = Account(options['session'])
        self.serial = options['serial']
        self.push = options.get('push',True)
        if not re.fullmatch('[a-zA-Z0-9_-]{1,64}',self.serial) or type(self.push) is not bool:
            raise ValueError('Invalid cloud configuration')
        self.reports = Reports()

    def connect(self):
        cid = 'elegooslicer_workshop_' + str(self.account.data['userId'])
        info = self.account.request(ROOT+'mqtt-link/mqtt-client?'+urlencode({'mqttClientId':cid}))
        if info.get('mqttClientId',cid) != cid:
            raise ValueError('Unexpected MQTT identity')
        client = broker(dict(info,mqttClientId=cid))
        def receive(client, userdata, msg):
            try:
                self.reports.push(msg,self.serial)
            except (ValueError,KeyError,AttributeError,TypeError,RecursionError):
                return
        client.on_message = receive
        return client

    def run(self):
        client = None
        retry, push_at, poll_at, verify_at = 2,0,0,0
        try:
            while not self.halt.is_set():
                now = time.monotonic()
                if now>=poll_at:
                    try:
                        verified_now = now>=verify_at
                        if verified_now:
                            devices = self.account.devices()
                            if not any(d.get('serialNo')==self.serial for d in devices):
                                raise Refused()
                            verify_at = now+300
                        try:
                            data = self.account.request(ROOT+'device/report-data/list?'+urlencode({'deviceCode':self.serial}))
                        except Refused:
                            # A scoped refusal is not evidence of an expired account.
                            if not verified_now:
                                verify_at = 0
                            raise OSError('Report unavailable') from None
                        self.reports.full(data)
                        poll_at, retry = now+(35 if client else 20), 2
                    except Refused:
                        self.publish(Sample('rejected'))
                        return
                    except Exception:
                        poll_at, retry = now+retry, min(120,retry*2)
                if self.push and client is None and now>=push_at and verify_at>now:
                    try:
                        client = self.connect()
                    except Exception:
                        push_at = now+120
                if client is not None:
                    try:
                        if client.loop(timeout=1):
                            raise OSError()
                    except Exception:
                        try:
                            client.disconnect()
                        except Exception:
                            pass
                        client, push_at, poll_at = None, now+60, 0
                        self.reports.offline = False
                else:
                    self.halt.wait(1)
                try:
                    sample = self.reports.sample()
                except (ValueError,TypeError,OverflowError):
                    sample = Sample('disconnected')
                if retry>2 and sample.connection=='connecting':
                    sample = Sample('disconnected')
                self.publish(sample)
        finally:
            if client is not None:
                client.disconnect()


def signin(path,region):
    """Interactive account page. No password handling or import from another application."""
    from playwright.sync_api import sync_playwright
    origin = 'https://account.'+REGIONS[region]
    device = str(uuid.uuid4())
    with sync_playwright() as pw:
        browser = pw.chromium.launch(headless=False)
        context = browser.new_context(accept_downloads=False)
        page = context.new_page()
        def report(source, params):
            if (source['frame'] != page.main_frame or source['page'] != page
                    or not page.url.startswith(origin+'/') or not isinstance(params,dict)):
                return
            if not params.get('userId') or not params.get('accessToken'):
                return
            account.update({k:params.get(k) for k in
                            ('accessToken','refreshToken','userId','accessTokenExpireTime')})
        account = {}
        page.expose_binding('workshopReport',report)
        # Same account-page IPC contract as CloudLogin.Bridge in Android.
        page.add_init_script("""(() => {
          if (window !== window.top || location.origin !== ORIGIN) return;
          window.wx = {postMessage(raw) {
            const m = typeof raw === 'string' ? JSON.parse(raw) : raw;
            if (m.type && m.type !== 'request') return;
            if (m.method === 'report.userInfo') window.workshopReport(m.params);
            queueMicrotask(() => {
              if (typeof window.HandleStudio !== 'function') return;
              window.HandleStudio({type:'response', method:m.method, id:m.id, code:0, message:'success',data:{}});
              if(m.method === 'report.ready') window.HandleStudio({type:'event',method:'client.setDeviceId',
                id:'workshop-1',data:{deviceId:DEVICE}});
            });
          }};
        })()""".replace('ORIGIN',json.dumps(origin)).replace('DEVICE',json.dumps(device)))
        cdp = context.new_cdp_session(page)
        ua = page.evaluate('navigator.userAgent')
        cdp.send('Network.setUserAgentOverride',{'userAgent':ua+' ElegooSlicer/1.5.3.5 (light) LinkWorkshop/0.3'})
        page.goto(origin+'/account/slicer-login?'+urlencode(dict(language='en',region='CN' if region=='china' else 'US',
                                                                 theme='light',deviceId=device)))
        limit = time.monotonic()+300
        while not account and time.monotonic()<limit and not page.is_closed():
            page.wait_for_timeout(200)
        browser.close()
        if not account:
            raise Refused()
        save(path,dict(account,region=region))


def main():
    parser = argparse.ArgumentParser(description='Use a dedicated Elegoo companion session')
    parser.add_argument('action',choices=['login','devices'])
    parser.add_argument('--session',required=True,type=Path)
    parser.add_argument('--region',choices=REGIONS,default='global')
    args = parser.parse_args()
    path = args.session.expanduser()
    try:
        if args.action=='login':
            signin(path,args.region)
        for device in Account(path).devices():
            print(ascii(device.get('deviceName')),ascii(device.get('serialNo')))
    except ImportError:
        parser.error('Install Playwright and Chromium for interactive sign-in')
    except Exception:
        parser.error('Could not verify the session. Check sign-in, region, file permissions and network.')


if __name__=='__main__':
    main()
