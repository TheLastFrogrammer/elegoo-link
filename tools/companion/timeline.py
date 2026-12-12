"""Observed job segments and replayable changes. No inferred successes."""
from collections import deque
import secrets
import threading
import time

ACTIVE = ('printing','paused')
TERMINAL = ('complete','cancelled','error')


class Timeline:
    def __init__(self):
        self.lock = threading.Condition()
        self.epoch = secrets.token_hex(8)
        self.sequence = 0
        self.events = deque(maxlen=512)
        self.jobs = deque(maxlen=64)
        self.previous = None
        self.current = None

    def observe(self,sample,at=None):
        at = time.time_ns()//1_000_000 if at is None else at
        r = sample.reading
        phase = r.phase if r else None
        state = (sample.connection,phase)
        with self.lock:
            def emit(kind):
                self.sequence += 1
                self.events.append(dict(seq=self.sequence,at_ms=at,kind=kind,connection=state[0],
                    phase=phase,job=self.current['id'] if self.current else None))
                self.lock.notify_all()
            def end(outcome):
                self.current.update(outcome=outcome,ended_ms=at)
                emit('job_'+outcome)
                self.current = None
            if state != self.previous:
                emit('state')
                self.previous = state
            if self.current:
                old = self.current
                if at-old['last_ms']>45000 or at<old['last_ms']:
                    end('gap')
                elif phase not in ACTIVE+TERMINAL:
                    end('gap' if not r else 'unknown')
                elif (phase in ACTIVE and r.elapsed_s is not None and old['elapsed_s'] is not None
                      and r.elapsed_s+10 < old['elapsed_s'] and r.progress is not None
                      and old['progress'] is not None and r.progress+2<old['progress']):
                    end('reset')
            if not self.current and phase in ACTIVE:
                self.current = dict(id=self.epoch+'-'+str(self.sequence+1),first_ms=at,last_ms=at,
                    ended_ms=None,outcome=None,progress=None,layer=None,elapsed_s=None,
                    peak_nozzle_c=None,peak_bed_c=None,pauses=0,phase=None)
                self.jobs.appendleft(self.current)
                emit('job_observed')
            if self.current:
                job = self.current
                if phase=='paused' and job['phase']!='paused':
                    job['pauses']+=1
                job.update(last_ms=at,phase=phase)
                for name in ('progress','layer','elapsed_s'):
                    v = getattr(r,name)
                    if v is not None:
                        job[name] = v
                for name in ('nozzle_c','bed_c'):
                    v = getattr(r,name)
                    k = 'peak_'+name
                    if v is not None and (job[k] is None or job[k]<v):
                        job[k] = v
                if phase in TERMINAL:
                    end(phase)

    def recent(self):
        with self.lock:
            return [j.copy() for j in self.jobs]

    def changes(self,epoch=None,after=0,timeout=0):
        with self.lock:
            reset = epoch is not None and (epoch!=self.epoch or after>self.sequence
                    or bool(self.events and after<self.events[0]['seq']-1))
            if epoch and not reset and after==self.sequence:
                self.lock.wait_for(lambda:self.sequence!=after,timeout)
            if self.events and after<self.events[0]['seq']-1 and epoch:
                reset = True
            return dict(cursor=self.epoch+'-'+str(self.sequence),reset=reset,
                        events=[e for e in self.events if reset or e['seq']>after])
