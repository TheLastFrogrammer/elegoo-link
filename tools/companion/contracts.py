"""Public, immutable adapter metadata and optional measurements."""
from dataclasses import dataclass, asdict, fields
import re

UNITS = ('°C', '%', 'mm', 'mm/s', 'g', 'rpm', 'W', 'V', 'A', 'Pa', 's', 'count', 'bool')


@dataclass(frozen=True)
class Channel:
    key: str
    label: str
    unit: str
    value: float | None
    target: float | None = None

    def __post_init__(self):
        if (not re.fullmatch('[a-z][a-z0-9_]{0,39}', self.key) or self.unit not in UNITS
                or not 1 <= len(self.label.strip()) <= 48 or not self.label.isprintable()):
            raise ValueError('Invalid measurement description')
        for v in (self.value, self.target):
            if v is not None and (type(v) not in (int,float) or not -1e12 <= v <= 1e12
                                  or (self.unit=='bool' and v not in (0,1))):
                raise ValueError('Invalid measurement')


def channels(items):
    if type(items) is not tuple or len(items)>32:
        raise ValueError('Expected up to 32 measurements')
    seen = set()
    for item in items:
        if type(item) is not Channel or item.key in seen:
            raise ValueError('Invalid or duplicate measurement')
        item.__post_init__()
        seen.add(item.key)
    return [asdict(item) for item in items]


@dataclass(frozen=True)
class Profile:
    """Static possibilities. None means an older driver has no declaration."""
    metrics: tuple | None = None
    channels: bool = False
    transport: str = 'custom'
    required: tuple = ()
    optional: tuple = ()

    def __post_init__(self):
        from workshop import Reading
        names = {f.name for f in fields(Reading)}
        if self.metrics is not None and (not isinstance(self.metrics,tuple)
                or not set(self.metrics)<=names or len(set(self.metrics))!=len(self.metrics)):
            raise ValueError('Invalid metric declaration')
        if self.transport not in ('custom','http','mqtt','cloud','demo') or type(self.channels)!=bool:
            raise ValueError('Invalid transport or channel declaration')
        keys = self.required + self.optional
        if len(set(keys)) != len(keys) or any(not re.fullmatch('[a-z][a-z0-9_]{0,47}',k) for k in keys):
            raise ValueError('Invalid option declaration')


def profile(factory):
    spec = getattr(factory,'profile',None)
    return spec if type(spec) is Profile else Profile()


COMMON = ('phase','progress','elapsed_s','nozzle_c','nozzle_target_c','bed_c','bed_target_c')
ELEGOO_FIELDS = COMMON + ('layer','layers','remaining_s','chamber_c')
