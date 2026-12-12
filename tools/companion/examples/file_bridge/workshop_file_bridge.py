"""A local exporter can atomically replace JSON and/or image files in a private directory."""
import json
from pathlib import Path
import time
from contracts import Profile, Channel
from workshop import Worker, Sample, Reading, validate


def path(options):
    validate(options,['path'])
    return Path(options['path']).expanduser().resolve()


class Bridge(Worker):
    profile = Profile(('phase','progress','bed_c','nozzle_c'),True,required=('path',))

    def __init__(self, options):
        super().__init__()
        self.path = path(options)

    def poll(self):
        with self.path.open('rb') as f:
            raw = f.read(65537)
        if len(raw)>65536:
            raise ValueError()
        data = json.loads(raw)
        stamp = data['at_ms']
        if type(stamp) is not int or stamp<0 or stamp>time.time_ns()//1_000_000:
            raise ValueError()
        reading = Reading(data['phase'],progress=data.get('percent'),bed_c=data.get('bed'),
                          nozzle_c=data.get('hotend'))
        extras = (Channel('fan','Fan speed','rpm',data.get('fan_rpm')),)
        return Sample('live',time.time_ns()//1_000_000-stamp,reading,extras)


class Still:
    profile = Profile((),required=('path',))

    def __init__(self, options):
        self.path = path(options)

    def capture(self):
        if not 0 <= time.time()-self.path.stat().st_mtime < 5:
            raise OSError()
        with self.path.open('rb') as f:
            return f.read(4*1024*1024+1)
