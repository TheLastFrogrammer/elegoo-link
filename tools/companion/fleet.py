"""Lifecycle and bounded, per-printer sampling independent of transport or hardware."""
from collections import deque
from dataclasses import fields
import json
from pathlib import Path
import threading
import time
from workshop import ID, Sample, Reading, checked, validate
from adapters import registry
from timeline import Timeline
from contracts import channels, profile, Profile, ELEGOO_FIELDS
import cameras


class Demo:
    profile = Profile(ELEGOO_FIELDS,False,'demo')
    def __init__(self):
        self.start_time = time.monotonic()

    def start(self):
        pass

    def stop(self):
        pass

    def snapshot(self):
        elapsed = int(time.monotonic()-self.start_time)
        layer = 87 + (elapsed//10) % 125
        return Sample('live', 0, Reading('printing', round(100*layer/212), layer, 212,
            elapsed%1250, (212-layer)*10 - elapsed%10, 219.6, 220, 59.8, 60, 31.0))


class History:
    def __init__(self):
        self.samples = deque(maxlen=720)
        self.lock = threading.Lock()

    def append(self, sample, thermal=None):
        thermal = thermal or {}
        r = sample.reading or Reading()
        row = dict(at_ms=time.time_ns()//1_000_000, printer_age_ms=sample.age_ms,
                   thermal_age_ms=thermal.get('age_ms'), progress=r.progress, layer=r.layer,
                   nozzle_c=r.nozzle_c, bed_c=r.bed_c, maximum_c=thermal.get('maximum_c'),
                   center_c=thermal.get('center_c'), phase=r.phase, connection=sample.connection,
                   chamber_c=r.chamber_c, nozzle_target_c=r.nozzle_target_c, bed_target_c=r.bed_target_c)
        with self.lock:
            self.samples.append(row)
        return row

    def read(self):
        with self.lock:
            return list(self.samples)


class Fleet:
    def __init__(self, entries, primary, history=False):
        if primary not in entries:
            raise ValueError('Select a configured primary printer')
        self.entries = entries
        self.primary = primary
        self.histories = {key: History() for key in entries} if history else {}
        self.started = []
        self.cameras = {}
        self.timelines = {k:Timeline() for k,(_,_,d) in entries.items() if d is not None}
        self.archive = None

    @classmethod
    def load(cls, path, history=False, drivers=None, camera_drivers=None, enable_cameras=True):
        config = json.loads(Path(path).read_text(encoding='utf8'))
        validate(config, ['version','primary','printers'])
        rows = config['printers']
        if config['version'] != 2 or not isinstance(rows,list) or not 1 <= len(rows) <= 32:
            raise ValueError('Expected version 2 and 1 to 32 printers')
        entries = {}
        drivers = drivers or registry()
        claimed = set()
        camera_drivers = camera_drivers or cameras.registry()
        feeds = {}
        for row in rows:
            validate(row, ['id','driver','options'], ['name','camera'])
            key, driver, options = row['id'],row['driver'],row['options']
            name = row.get('name',key)
            if (not ID.fullmatch(key) or key in entries or not ID.fullmatch(driver)
                    or not name.isprintable() or not 1 <= len(name.strip()) <= 64):
                raise ValueError('Invalid or duplicate printer identity')
            if 'camera' in row and enable_cameras:
                camera = row['camera']
                validate(camera,['driver','options'])
                feeds[key] = cameras.Camera(camera_drivers.create(camera['driver'],camera['options']))
            source = drivers.create(driver,options)
            resource = getattr(source,'exclusive_resource',None)
            if resource is not None:
                if resource in claimed:
                    raise ValueError('An exclusive adapter resource has multiple owners')
                claimed.add(resource)
            entries[key] = (name,driver,source)
        fleet = cls(entries,config['primary'],history)
        fleet.cameras = feeds
        return fleet

    def start(self):
        for key, (_,_,driver) in self.entries.items():
            if driver is not None:
                self.started.append(driver)
                driver.start()
        for camera in self.cameras.values():
            self.started.append(camera)
            camera.start()

    def stop(self):
        for driver in reversed(self.started):
            try:
                driver.stop()
            except Exception:
                print('A monitor did not stop cleanly')
        self.started.clear()

    def sample(self, key):
        driver = self.entries[key][2]
        return checked(driver) if driver is not None else Sample('disabled')

    def run(self, frames, stop):
        while not stop.is_set():
            batch = []
            for key in self.entries:
                sample = self.sample(key)
                if key in self.timelines:
                    self.timelines[key].observe(sample)
                if key not in self.histories:
                    continue
                row = self.histories[key].append(sample, frames.snapshot() if key == self.primary else None)
                batch.append((key,self.entries[key][1],row))
            if self.archive:
                self.archive.record(batch)
            stop.wait(5)

    def describe(self, key, frames):
        name, driver, source = self.entries[key]
        spec = profile(source)
        camera = self.cameras[key].read()[0] if key in self.cameras else None
        primary = key == self.primary
        s = self.sample(key)
        # Explicit allowlist, even if a plugin uses a subclass with private extra fields.
        public = {f.name:getattr(s.reading,f.name) for f in fields(Reading)} if s.reading else None
        return dict(id=key, name=name, driver=driver, primary=primary, simulated=frames.demo,
                    channels=channels(s.channels), camera=camera,
                    capabilities=dict(metrics=spec.metrics, channels=spec.channels, transport=spec.transport,
                                      camera=camera is not None, jobs=key in self.timelines, events=key in self.timelines,
                                      archive=self.archive is not None, history=key in self.histories, thermal=primary and frames.enabled,
                                      commands=[]), connection=s.connection, age_ms=s.age_ms, reading=public)
