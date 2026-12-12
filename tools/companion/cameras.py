"""Independent camera sources. Adapters yield encoded stills to a common bounded cache."""
import http.client
import io
import threading
import time
from urllib.parse import urlsplit
from contracts import Profile
from workshop import Registry, Refused, secret, validate


class HttpStill:
    profile = Profile((),False,'http',('url',),('bearer_env',))

    def __init__(self, options):
        validate(options,self.profile.required,self.profile.optional)
        u = self.url = urlsplit(options['url'])
        if (u.scheme not in ('http','https') or not u.hostname or u.username is not None
                or u.fragment or u.port==0):
            raise ValueError('Expected a snapshot URL')
        token = secret(options,'bearer_env')
        self.headers = {'Authorization':'Bearer '+token} if token else {}

    def capture(self):
        u = self.url
        cls = http.client.HTTPSConnection if u.scheme=='https' else http.client.HTTPConnection
        conn = cls(u.hostname,u.port,timeout=4)
        try:
            conn.request('GET',(u.path or '/')+('?'+u.query if u.query else ''),headers=self.headers)
            response = conn.getresponse()
            if response.status in (401,403):
                raise Refused()
            if response.status!=200:
                raise OSError()
            return response.read(4*1024*1024+1)
        finally:
            conn.close()


def registry():
    reg = Registry('link_workshop.cameras.v2',('capture',))
    reg.register('http-still',HttpStill)
    return reg


class Camera:
    def __init__(self, source):
        from PIL import Image
        self.image = Image
        self.source = source
        self.lock = threading.Lock()
        self.halt = threading.Event()
        self.thread = threading.Thread(target=self.run,daemon=True)
        self.latest = ('connecting',None,None)

    def start(self):
        self.thread.start()

    def stop(self):
        self.halt.set()
        if self.thread.ident:
            self.thread.join(5)

    def refresh(self):
        at = time.monotonic()
        try:
            raw = self.source.capture()
            if type(raw)!=bytes or len(raw)>4*1024*1024:
                raise ValueError()
            with self.image.open(io.BytesIO(raw),formats=('JPEG','PNG')) as img:
                if img.width*img.height>8_500_000:
                    raise ValueError()
                img.thumbnail((1280,960))
                out = io.BytesIO()
                img.convert('RGB').save(out,'JPEG',quality=84)
            result = ('live',at,out.getvalue())
        except Refused:
            result = ('rejected',None,None)
        except Exception:
            result = ('disconnected',None,None)
        with self.lock:
            self.latest = result
        return result[0]

    def run(self):
        try:
            delay = 2
            while not self.halt.is_set():
                state = self.refresh()
                if state=='rejected':
                    break
                delay = 2 if state=='live' else min(60,delay*2)
                self.halt.wait(delay)
        finally:
            close = getattr(self.source,'close',None)
            if close:
                close()

    def read(self):
        with self.lock:
            state,at,data = self.latest
        age = int(1000*(time.monotonic()-at)) if at is not None else None
        if age is not None and age>=10000:
            state,data = 'stale',None
        return dict(connection=state,age_ms=age),data
