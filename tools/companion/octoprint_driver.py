"""OctoPrint telemetry. Two bounded REST reads. No files or user identities leave this module."""
import re
import time
from contracts import Profile, COMMON, Channel
from workshop import Sample, Reading, Worker
from adapters import get_json, http_options


class OctoPrint(Worker):
    profile = Profile(COMMON + ('remaining_s','chamber_c'), True, 'http',
                      ('url','api_key_env'),('tool',))

    def __init__(self, options):
        super().__init__()
        self.base, self.headers = http_options(options, self.profile)
        self.tool = options.get('tool',0)
        if type(self.tool) is not int or not 0 <= self.tool <= 31:
            raise ValueError('Expected a tool index from 0 to 31')

    def poll(self):
        start = time.monotonic()
        printer = get_json(self.base+'/api/printer',self.headers)
        if self.halt.is_set():
            raise InterruptedError()
        job = get_json(self.base+'/api/job',self.headers)
        return self.decode(printer,job,int((time.monotonic()-start)*1000))

    def decode(self, printer, job, age=0):
        flags = printer['state']['flags']
        if not isinstance(flags,dict):
            raise ValueError('Missing state flags')
        if flags.get('error') or flags.get('closedOrError'):
            phase = 'error'
        elif flags.get('cancelling') or flags.get('finishing'):
            phase = 'busy'
        elif flags.get('paused') or flags.get('pausing'):
            phase = 'paused'
        elif flags.get('printing') or flags.get('resuming'):
            phase = 'printing'
        elif flags.get('ready') or flags.get('operational'):
            phase = 'idle'
        else:
            phase = 'unknown'
        # Separate HTTP reads can straddle a job boundary.
        progress = (job.get('progress') or {}) if phase in ('paused','printing') and (
            str(job.get('state','')).lower() in ('printing','paused','pausing','resuming')) else {}
        def seconds(k):
            v = progress.get(k)
            return int(v) if type(v) in (int,float) and 0<=v<2**31 else None
        temps = printer.get('temperature') or {}
        primary = 'tool'+str(self.tool)
        def pair(k):
            row = temps.get(k) or {}
            return row.get('actual'),row.get('target')
        extra = tuple(Channel(k,'Tool '+k[4:],'°C',*pair(k)) for k in sorted(temps)
                      if re.fullmatch(r'tool(?:[0-9]|[12][0-9]|3[01])',k) and k!=primary)
        nozzle, target = pair(primary)
        bed, bed_target = pair('bed')
        reading = Reading(phase, progress=progress.get('completion'),elapsed_s=seconds('printTime'),
                          remaining_s=seconds('printTimeLeft'),nozzle_c=nozzle,nozzle_target_c=target,
                          bed_c=bed,bed_target_c=bed_target,chamber_c=pair('chamber')[0])
        return Sample('live',age,reading,extra)
