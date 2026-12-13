"""Client for Link Workshop Android's paired, read-only local API."""
import argparse
import http.client
import ipaddress
import json
import os
from pathlib import Path
import re
import time
from urllib.parse import urlsplit

from contracts import Channel, Profile, ELEGOO_FIELDS
from workshop import Reading, Sample, Worker, Refused, validate

DEFAULT = '~/.workshop/phone.json'
SCHEMA = 'linkworkshop.status/1'


def origin(address):
    if not isinstance(address,str) or not address.isprintable():
        raise ValueError('Invalid address')
    u = urlsplit(address if '://' in address else 'http://'+address)
    if (u.scheme not in ('http','https') or u.username is not None or u.path not in ('','/')
            or u.query or u.fragment or u.port==0 or not u.hostname):
        raise ValueError('Expected phone address and optional port')
    ip = ipaddress.IPv4Address(u.hostname)
    if not any(ip in ipaddress.ip_network(net) for net in
               ('127.0.0.0/8','10.0.0.0/8','172.16.0.0/12','192.168.0.0/16','100.64.0.0/10')):
        raise ValueError('Expected a private phone address')
    return f'{u.scheme}://{ip}:{u.port or 8765}'


def request(base, path, token=None, pairing=None):
    u = urlsplit(origin(base))
    cls = http.client.HTTPSConnection if u.scheme=='https' else http.client.HTTPConnection
    conn = cls(u.hostname,u.port,timeout=4)
    headers = {'Accept':'application/json'}
    if token:
        headers['Authorization'] = 'Bearer '+token
    body = None
    if pairing is not None:
        headers['Content-Type'] = 'application/json'
        body = json.dumps({'name':pairing}).encode()
    try:
        conn.request('POST' if body else 'GET','/api/v1/'+path,body,headers)
        response = conn.getresponse()
        if response.status in (401,403):
            raise Refused()
        if response.status != (202 if body else 200):
            raise OSError('Unexpected phone response')
        data = response.read(131073)
        if len(data)>131072:
            raise ValueError()
        return json.loads(data)
    finally:
        conn.close()


def check_token(token):
    if not isinstance(token,str) or not re.fullmatch(r'lw1_[a-zA-Z0-9_-]{32}',token):
        raise ValueError('Invalid device token')
    return token


def pair(address,path,name):
    base = origin(address)
    path = Path(path).expanduser()
    if path.exists():
        raise FileExistsError()
    if not name.strip() or not name.isprintable() or len(name)>40:
        raise ValueError()
    path.parent.mkdir(mode=0o700,parents=True,exist_ok=True)
    result = request(base,'pair',pairing=name)
    key,code = result['id'],result['code']
    if not re.fullmatch('[a-zA-Z0-9_-]{24}',key) or not re.fullmatch('[0-9]{4}',code):
        raise ValueError()
    print('Approve only the matching code',code,'in Other apps on the phone.',flush=True)
    deadline = time.monotonic()+300
    while time.monotonic()<deadline:
        time.sleep(2)
        state = request(base,'pair/'+key)
        if state['state']=='pending':
            continue
        if state['state']!='approved':
            raise Refused()
        record = dict(url=base,token=check_token(state['token']))
        with os.fdopen(os.open(path,os.O_WRONLY|os.O_CREAT|os.O_EXCL,0o600),'w') as f:
            json.dump(record,f)
        print('Paired. The device token is stored in the session file.')
        return
    raise TimeoutError()


def decode(data, transit_ms):
    if data['schema']!=SCHEMA:
        raise ValueError()
    link = data['connection']
    seconds = link.get('age_s')
    phase = data['state']['phase']
    if phase=='offline' or link.get('fresh') is not True:
        return Sample('disconnected')
    if type(seconds) is not int or not 0<=seconds<2**31:
        return Sample('stale')
    age = seconds*1000+transit_ms
    if age>=45000:
        return Sample('stale',age)
    phase = {'pausing':'paused','resuming':'printing','stopping':'busy','stopped':'cancelled',
             'preparing':'preparing','idle':'idle','printing':'printing','paused':'paused',
             'complete':'complete','busy':'busy'}.get(phase,'unknown')
    job = data.get('print',{}) if phase in ('printing','paused','complete','cancelled','preparing') else {}
    temps = data.get('temperatures',{})
    nozzle,bed = temps.get('nozzle',{}),temps.get('bed',{})
    r = Reading(phase,job.get('progress'),job.get('layer'),job.get('total_layers'),
                job.get('elapsed_s'),job.get('remaining_s'),nozzle.get('now'),nozzle.get('target'),
                bed.get('now'),bed.get('target'),temps.get('chamber',{}).get('now'))
    fans = data.get('fans',{})
    extra = tuple(Channel(k+'_fan',k.title()+' fan','%',fans[k]) for k in ('part','aux','chamber')
                  if type(fans.get(k)) in (int,float) and 0<=fans[k]<=100)
    return Sample('live',age,r,extra)


class Phone(Worker):
    profile = Profile(ELEGOO_FIELDS,True,'http',('session',))

    def __init__(self,options):
        super().__init__()
        validate(options,['session'])
        path = Path(options['session']).expanduser()
        if os.name=='posix' and path.stat().st_mode & 0o077:
            raise ValueError('Keep session private')
        data = json.loads(path.read_text())
        self.base = origin(data['url'])
        self.token = check_token(data['token'])

    def poll(self):
        start = time.monotonic()
        data = request(self.base,'status',self.token)
        return decode(data,int((time.monotonic()-start)*1000))


def main(argv=None):
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument('action',choices=('pair','status','serve'))
    p.add_argument('address',nargs='?',help='Phone IPv4[:port] for pairing only')
    p.add_argument('--session',default=DEFAULT)
    p.add_argument('--name',default='Workshop companion')
    p.add_argument('--bind',default='127.0.0.1')
    p.add_argument('--port',type=int,default=8766)
    p.add_argument('--archive')
    args = p.parse_args(argv)
    if bool(args.address)!=(args.action=='pair'):
        p.error('Supply the host phone address only when pairing')
    if args.action!='serve' and (args.archive or args.bind!='127.0.0.1' or args.port!=8766):
        p.error('Only serve accepts dashboard or archive options')
    try:
        if args.action=='pair':
            return pair(args.address,args.session,args.name)
        if args.action=='status':
            from dataclasses import asdict
            print(json.dumps(asdict(Phone(dict(session=args.session)).poll()),indent=2))
            return
        import companion
        cmd = ['--phone-session',args.session,'--bind',args.bind,'--port',str(args.port),
               '--no-camera','--history']
        if args.archive:
            cmd.extend(['--archive',args.archive])
        companion.main(cmd)
    except FileExistsError:
        p.error('Session already exists. Choose another --session file or reuse this one.')
    except Refused:
        p.error('Access refused. Check the paired device on the phone.')
    except (OSError,KeyError,AttributeError,TypeError,ValueError):
        p.error('Check the phone host, network address, port and private session file.')


if __name__=='__main__':
    main()
