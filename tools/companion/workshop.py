"""Version 2 read-only printer adapter SPI. Drivers own I/O, callers only read cached data."""
from dataclasses import dataclass, fields
from importlib import metadata
from contracts import Channel, channels, profile
from typing import Optional, Protocol
import os
import re
import threading
import time

STATES = ('idle','initializing','preparing','printing','paused','complete','cancelled',
          'error','busy','unknown')
LINKS = ('disabled','connecting','live','stale','rejected','disconnected')
ID = re.compile(r'[a-z0-9][a-z0-9_-]{0,47}')
STALE_MS = 45000


@dataclass(frozen=True)
class Reading:
    phase: str = 'unknown'
    progress: Optional[float] = None
    layer: Optional[int] = None
    layers: Optional[int] = None
    elapsed_s: Optional[int] = None
    remaining_s: Optional[int] = None
    nozzle_c: Optional[float] = None
    nozzle_target_c: Optional[float] = None
    bed_c: Optional[float] = None
    bed_target_c: Optional[float] = None
    chamber_c: Optional[float] = None

    def __post_init__(self):
        if self.phase not in STATES:
            raise ValueError('Unknown print phase')
        for f in fields(self):
            n = getattr(self, f.name)
            if n is None or f.name == 'phase':
                continue
            if f.name.endswith('_c'):
                valid = type(n) in (int,float) and -273.15 <= n <= 5000
            elif f.name == 'progress':
                valid = type(n) in (int,float) and 0 <= n <= 100
            else:
                valid = type(n) is int and 0 <= n <= 2**31-1
            if not valid:
                raise ValueError('Invalid ' + f.name)


@dataclass(frozen=True)
class Sample:
    connection: str
    age_ms: Optional[int] = None
    reading: Optional[Reading] = None
    channels: tuple[Channel, ...] = ()


class Driver(Protocol):
    def start(self) -> None: ...
    def snapshot(self) -> Sample: ...
    def stop(self) -> None: ...


def checked(driver):
    """Boundary for every consumer. Fail closed and never expose exception details."""
    try:
        sample = driver.snapshot()
        age = sample.age_ms
        if sample.connection not in LINKS or (age is not None and (type(age) is not int or age < 0)):
            raise ValueError()
        if sample.connection != 'live':
            return Sample(sample.connection, age)
        if age is None or age >= STALE_MS:
            return Sample('stale', age)
        if isinstance(sample.reading, Reading):
            Reading.__post_init__(sample.reading)
            channels(sample.channels)
            return Sample('live', age, sample.reading, sample.channels)
    except Exception:
        pass
    return Sample('disconnected')


class Refused(Exception):
    """Explicit credential rejection. Restart after correcting the account."""


class Worker:
    """Reusable polling driver. Subclasses implement fetch() returning (Reading, age_ms)."""
    interval = 5

    def __init__(self):
        self.halt = threading.Event()
        self.lock = threading.Lock()
        self.thread = threading.Thread(target=self.run, daemon=True)
        self.latest = (Sample('connecting'), time.monotonic())

    def start(self):
        self.thread.start()

    def stop(self):
        self.halt.set()
        if self.thread.ident:
            self.thread.join(7)

    def publish(self, sample):
        with self.lock:
            self.latest = sample, time.monotonic()

    def snapshot(self):
        with self.lock:
            sample, at = self.latest
        age = sample.age_ms
        if age is not None:
            age += int((time.monotonic() - at)*1000)
        return Sample(sample.connection, age, sample.reading, sample.channels)

    def poll(self):
        reading, age = self.fetch()
        return Sample('live', age, reading)

    def run(self):
        delay = 2
        while not self.halt.is_set():
            try:
                self.publish(self.poll())
                wait, delay = self.interval, 2
            except Refused:
                self.publish(Sample('rejected'))
                return
            except Exception:
                self.publish(Sample('disconnected'))
                wait, delay = delay, min(60, delay*2)
            self.halt.wait(wait)


def secret(options, key, default=None):
    name = options.get(key, default)
    if name is None:
        return None
    if not re.fullmatch('[A-Za-z_][A-Za-z_0-9]*', name) or not os.getenv(name):
        raise ValueError('Missing environment variable for ' + key)
    return os.environ[name]


def validate(options, required, optional=()):
    if not isinstance(options,dict) or set(required)-options.keys() or options.keys()-set(required)-set(optional):
        raise ValueError('Missing or unknown driver options')


class Registry:
    """Only explicitly selected, locally installed third-party entry points are loaded."""
    def __init__(self, group='link_workshop.printers.v2', methods=('start','stop','snapshot')):
        self.group = group
        self.methods = methods
        self.factories = {}

    def catalog(self):
        from dataclasses import asdict
        return {name:asdict(profile(factory)) for name,factory in self.factories.items()}

    def installed(self):
        points = metadata.entry_points()
        return points.select(group=self.group) if hasattr(points,'select') else points.get(self.group,())

    def register(self, name, factory):
        if not ID.fullmatch(name) or name in self.factories or not callable(factory):
            raise ValueError('Invalid or duplicate driver')
        self.factories[name] = factory

    def create(self, name, options):
        if not ID.fullmatch(name) or not isinstance(options,dict):
            raise ValueError('Invalid adapter configuration')
        if name not in self.factories:
            matches = [p for p in self.installed() if p.name == name]
            if len(matches) != 1:
                raise ValueError('Unknown or ambiguous driver')
            self.register(name, matches[0].load())
        driver = self.factories[name](options)
        if not all(callable(getattr(driver, f, None)) for f in self.methods):
            raise ValueError('Driver lacks lifecycle methods')
        return driver
