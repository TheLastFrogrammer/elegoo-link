See [Extending Link Workshop](INTERFACES.md) for the 0.5 interface additions and installable examples.

# Writing a printer driver

A driver implements a cached, read-only source. Its contract lives in workshop.py. The registry accepts a factory taking the options object and returning a driver. New drivers do not depend on the Elegoo protocol. Adapters are trusted Python code running with the service account's access. Install only reviewed packages. No API accepts module paths, commands or plugin uploads.

## A minimal polling driver

Create a Python package with this module named `example_monitor.py`. Replace the fixture in fetch with a bounded request to your machine's supported API. Return a Reading and the age of the source data in milliseconds. A cached report should include its actual age. Use None for missing metrics and preserve zeros.

```python
from workshop import Reading, Worker, validate

class Example(Worker):
    interval = 10

    def __init__(self, options):
        validate(options, required=[], optional=[])
        super().__init__()

    def fetch(self):
        return Reading(phase="idle", bed_c=24.5), 0
```

Declare the factory in the installed package's pyproject.toml.

```toml
[project.entry-points."link_workshop.printers.v2"]
example = "example_monitor:Example"
```

Install into the interpreter that runs companion.py. Add a fleet row such as `{"id":"bench","driver":"example","options":{}}`. This example publishes fixed test data. Run it only on an isolated test host. A source checkout can also call `registry.register("example", Example)` on a Registry instance before Fleet.load. Built-ins have priority. Ambiguous external names are rejected.

## Contract

- start() launches the worker. snapshot() returns a Sample immediately using cached data. stop() cancels outstanding work, closes resources and joins the worker. An event-based implementation can implement all three directly. Worker handles retries for polling with delays of 2–60 seconds. Raise Refused for a terminal credential rejection.
- Sample has connection, age_ms and reading. A driver should advance age using a monotonic clock even during loss of transport. Only live samples younger than 45 seconds expose readings. Use connecting, stale, disconnected, disabled or rejected for other conditions.
- Reading has phase, progress (0–100), layer, layers, elapsed_s, remaining_s, nozzle_c, nozzle_target_c, bed_c, bed_target_c and chamber_c. Null means unavailable. The phase vocabulary is initializing, idle, preparing, printing, paused, complete, cancelled, error, busy and unknown. Use unknown when there is no reliable mapping.
- Each driver owns its network and auth state. Bound timeouts and response sizes. Skip unsupported fields. With change-only updates, expire stale sensor values independently. Never return credentials, arbitrary device payloads or file paths. Client logic must check capabilities before offering actions. The commands list is empty by design.
- Configuration errors stop startup. Runtime faults and stale reports are isolated by printer. Plugins run in-process. A plugin that blocks snapshot or crashes the interpreter can disrupt other printers. A process boundary is appropriate for untrusted or unstable integrations.

## Client API

Every route requires the same HTTP Basic authentication as the dashboard. All routes are GET only. No query parameters are needed. Treat additional fields as optional and key entries by id. The primary setting controls v1 compatibility and camera association only.

| Endpoint | Result |
| --- | --- |
| /v2/printers | version 2, printers array and the host's thermal state |
| /v2/printers/{id} | version 2 and one printer |
| /v2/printers/{id}/history | version 2, id, simulated, interval_s and up to 720 samples, oldest first. Returns 404 when disabled |
| /v1/status and /v1/history | Compatibility view for the Android companion screen |

Each printer includes id, name, driver, primary, simulated, capabilities, connection, age_ms and reading. Capabilities include history, thermal and commands. The reading is null when unavailable. History includes at_ms (Unix time), printer_age_ms, thermal_age_ms, connection, phase, progress, layer, nozzle_c, bed_c, chamber_c, center_c and maximum_c. Unavailable values remain null. Do not infer a continuous job across restarts or phase changes.

## Validation

Run `python -m pip install numpy pillow "paho-mqtt>=2,<3"` then `python -m unittest -v` from this directory. For a driver, test unknown values, paused and finished jobs, stale cache, credential rejection, recovery, shutdown and two printers active together. The loopback fixtures never require live printer credentials.

### Optional recorded history in 0.4

When `capabilities.archive` is true, GET `/v2/printers/{id}/archive/{day}` returns a rolling 24-hour window of samples in ascending order. Day 0 ends now and 6 ends six days ago. Append `.csv` for CSV with the same columns. Timestamps are Unix milliseconds from the host. The JSON includes driver, simulated, day and archive_error. A true archive_error means the latest attempted write failed. Unavailable fields are null or empty in CSV. All routes use dashboard authentication. No adapter changes are needed.
