# Extending Link Workshop 0.5

Choose the smallest integration that gives you reliable data.

| What the printer provides | Integration |
| --- | --- |
| Klipper through Moonraker, OctoPrint, Elegoo LAN or Elegoo cloud | Configure the existing driver in fleet.json |
| An exporter, desktop utility or script you control | Write a timestamped JSON file and use file-bridge |
| An HTTP API or SDK | Subclass Worker and implement fetch or poll |
| MQTT or a push SDK | Implement start, snapshot and stop around a private cache |
| A JPEG or PNG endpoint | Attach http-still to any printer |
| A vendor camera SDK or local image export | Register a camera source independently |
| A dashboard, automation or Android client | Read discovery, jobs and event cursors over HTTP |

## Run an external adapter

The examples/file_bridge directory is a complete Python package with two entry points. From the companion folder, use the same Python environment as the service.

```sh
python3 -m pip install ./examples/file_bridge
python3 companion.py --drivers
```

The listing separates built-in profiles from installed entry point names. Listing does not import third-party plugins. Names must be unique within their group. Only explicitly configured plugins load. Use trusted local packages. They run as the service user.

Save the following as bridge.json in the current working directory.

```json
{
  "version": 2,
  "primary": "bench",
  "printers": [
    {"id": "bench", "driver": "file-bridge", "options": {"path": "bench.json"}}
  ]
}
```

Write one test report, validate the configuration and run the server. The example is a simulated input connected through a real driver, so use a separate test fleet without production archives.

```sh
python3 -c "import time,json,pathlib; pathlib.Path('bench.json').write_text(json.dumps(dict(at_ms=time.time_ns()//1000000,phase='printing',percent=41,hotend=217,bed=59,fan_rpm=1250)))"
python3 companion.py --config bridge.json --check
python3 companion.py --config bridge.json --history --no-camera
```

Open /dashboard. The report becomes stale 45 seconds after its timestamp. For a real exporter use Unix milliseconds from the actual observation, the phase vocabulary in ADAPTERS.md, optional percent (0–100), hotend and bed (°C), and fan_rpm. Write a temporary file on the same filesystem and atomically replace the destination. Keep clocks synchronized. The reader polls every five seconds, accepts up to 64 KiB and discards unknown fields. No HTTP server or Python code is needed on the exporting side.

To add the example camera, attach `"camera":{"driver":"file-still","options":{"path":"bench.jpg"}}` beside the printer's options, install Pillow, and use --no-thermal instead of --no-camera. Replace the file at least every four seconds. The adapter checks modification time and rejects images five seconds old or older when captured.

## A new network adapter

Copy the example package, give it a new project name, change py-modules and rename the entry points. Keep the group names. Host modules workshop and contracts are available when the companion loads the package. Do not bundle your own versions. For a single nozzle and bed, a minimal polling driver looks like this.

```python
from workshop import Reading, Worker
from contracts import Profile
from adapters import get_json, http_options
import time

class Monitor(Worker):
    profile = Profile(('phase','bed_c','nozzle_c'), False, 'http',
                      ('url',), ('api_key_env',))

    def __init__(self, options):
        super().__init__()
        self.origin, self.headers = http_options(options, self.profile)

    def fetch(self):
        start = time.monotonic()
        data = get_json(self.origin + '/status', self.headers)
        phase = {0:'idle',1:'printing',2:'paused'}.get(data['mode'],'unknown')
        reading = Reading(phase, nozzle_c=data.get('head'), bed_c=data.get('bed'))
        return reading, int(1000*(time.monotonic()-start))
```

This hypothetical endpoint supplies current measurements. For cached data include the upstream age. http_options accepts an origin and optional X-Api-Key environment variable. get_json uses a five-second socket timeout, 1 MiB response limit and no redirects. For another authentication scheme implement the transport inside the plugin. Raise workshop.Refused on terminal rejection. Older adapters without a Profile continue working and advertise metrics as null.

Attach a Profile to the driver class for discovery, and to the registered factory if different. Metrics are possible Reading fields, even when the device is offline. Required and optional list configuration key names only. Use validate or http_options to enforce the options. Set exclusive_resource on an instance to a hashable tuple when two drivers must not own the same session. For example, use a namespace and a canonical session path. The value stays private.

### Additional sensors and multiple tools

Override Worker.poll to return a Sample directly when you need variable sensors. Keep the main tool in Reading for the Android compatibility view. Extra channels appear in v2 live snapshots and the dashboard. The fixed history and SQLite columns only store standard measurements.

```python
from workshop import Sample
from contracts import Channel

# Inside poll, after obtaining reading and source age
return Sample('live', age_ms, reading, (
    Channel('tool1','Tool 1','°C',actual,target),
    Channel('fan','Part fan','rpm',fan_speed),
))
```

Set channels=True in Profile. Supply up to 32 channels as a tuple. Stable keys start with a lowercase letter and contain up to 40 lowercase letters, digits or underscores. Units are °C, %, mm, mm/s, g, rpm, W, V, A, Pa, s, count and bool (0 or 1). Values and targets are finite numbers or None. Use fixed public labels. Never include vendor payloads or secrets. Invalid channel sets invalidate that sample. Stale samples expose no sensor values.

### Camera contract

A factory registered in link_workshop.cameras.v2 receives its own options and returns an object with capture() returning JPEG or PNG bytes, plus optional close(). Bound I/O and return a current image. The host calls capture on a separate thread, waits two seconds after success, retries errors up to a 60-second interval and stops after Refused. It accepts up to 4 MiB and 8.5 million pixels, creates a JPEG preview up to 1280 × 960 and expires the cache after ten seconds. Frames stay in RAM. A source returning an old image repeatedly must detect that itself. An HTTP response alone cannot prove the camera is still updating.

Configure one independent still camera per printer. The existing FLIR stream, thermal values and v1 endpoints remain attached to the primary printer. --no-thermal disables FLIR only. --no-camera disables all cameras and skips their configuration. HTTP stills support an optional bearer_env variable name. Use trusted HTTPS or a private network. Camera access shares the dashboard credentials.

## Integrate a client

Authenticate every GET using the dashboard credentials over a trusted encrypted network. Start at /v2/printers. Capabilities include metrics, channels, transport, events, jobs, camera, thermal, history, archive and commands. Check booleans before opening optional routes. The commands array remains empty. A null metric value means unavailable now. A null metrics declaration means capabilities are unspecified. Channel values and camera connection status are beside reading. Fetch snapshots only when the camera reports live.

| Relative to /v2/printers/{id} | Result |
| --- | --- |
| /snapshot.jpg | Current JPEG, 503 if configured but unavailable |
| /jobs | Up to 64 observed segments, newest first |
| /events | Last 512 state and job events plus cursor |
| /events/{cursor} | Changes since cursor, waiting up to 15 seconds if caught up |

For a subscription, read /events once, save the cursor, then request /events/{cursor} with a client timeout above 15 seconds. Process events in ascending seq order and use the returned cursor even after an empty reply. On connection failure retry with backoff using the last processed cursor. If reset is true, refresh printer and jobs, discard old state and resume from the new cursor. A restart or buffer overrun can trigger reset. Use one cursor per printer. Long polling uses one server thread per waiting request. Events signal state changes, not every temperature reading.

Jobs and events use five-second observations even with history disabled. They reset on restart. The seven-day archive retains its own measurements separately. A job segment begins on printing or paused. first_ms is the first observation, not the actual print start. Outcomes complete, cancelled and error require a matching phase. A missing live reading or a sampling gap over 45 seconds ends the segment as gap. Simultaneous drops in elapsed time over ten seconds and progress over two percentage points mark reset. Other exits are unknown. Devices going straight to idle cannot establish success. Pauses count observed entries into paused. Peaks are sampled values. No filenames or device job IDs are used. Fast transitions can be missed.

## Before deploying

Run python3 -m unittest -v with the dependencies in ADAPTERS.md. Test recorded idle, running, paused, cancelled, missing fields, zero values, unavailable camera, stale data and rejected credentials. Compare readings with the machine. Check that one disconnected device does not suppress others. Confirm the dashboard and v1 primary mapping, then enable archival. Run --check against the intended configuration first. It constructs selected adapters and checks options without starting workers. It cannot verify reachability, optional runtime imports or credentials.
