# Link Workshop Companion 0.6 · Multi-printer preview

Run the monitor on a desktop, home server or Raspberry Pi. The service can show several printers on one authenticated browser dashboard. Link Workshop Preview 0.105.13 continues to see the selected primary printer through Settings → Pi companion. Only that printer is associated with the optional FLIR stream. Monitoring is read-only. The phone still handles commands, uploads and the native printer camera.

## Choose where to host

[Phone, client and hybrid setup](ROLES.md) covers the Android host, Termux, PC and Raspberry Pi options. If Link Workshop already follows the printer on your phone, enable **Other apps** there. Open the displayed address in a second browser or use the paired workshop-phone adapter. This keeps one printer connection. An independent companion can also run directly against a printer while Android acts as its client.

## Version 0.5

Open **Recent prints** to review observed jobs and **Adapter details** to inspect supported fields. A disconnected printer ends the observed segment with a gap. Jobs and event cursors are held in memory. The optional SQLite archive retains measurements separately.

See [Extending Link Workshop](INTERFACES.md) for the plugin package, local JSON bridge, sensor channels, per-printer cameras and event subscriptions.

## First run on Windows, macOS or Linux

Use Python 3.10 or newer. From a terminal in the extracted folder, run the following. Windows users can replace `python3` with `py -3`.

```sh
python3 companion.py --demo --no-camera --history
```

Choose a new 16–256 character printable ASCII password when prompted. Open http://127.0.0.1:8765/dashboard on the host and enter username `workshop` and that password. Expand Temperature history after a few samples. Stop with Ctrl+C. This demo needs no dependencies.

For access from your phone, add `--bind` followed by the host's own Tailscale IPv4 address. Open the dashboard on that address or pair in the Android app using the address and port 8765. Keep the service on the private VPN and restrict access to your devices. HTTP Basic provides no encryption. Do not expose the service directly to the internet. The same password grants read access to all configured printers and the camera.

## Review overnight prints

Add `--archive` with a dedicated SQLite filename to enable persistent monitoring. This also enables the original one-hour history. Without the archive flag the existing RAM-only behavior is unchanged.

```sh
python3 companion.py --demo --no-camera --archive demo.sqlite
python3 companion.py --config fleet.json --no-camera --archive workshop.sqlite
```

Run one command at a time. Open **Review last 7 days** on a printer card. Select a rolling 24-hour window, tap or drag across the chart to inspect the nearest reading, or save that window as CSV. Refresh to include newer data. The activity list shows the first observed state and later changes. A gap over 90 seconds breaks the line. A gap alone cannot tell you whether a print stopped. Changes between five-second checks may be missed.

The companion records one sample per minute plus changes in print phase or connectivity. Each database belongs to one running companion. Keep the file in a private writable folder. Demo and real fleets require different files. History follows the printer ID and driver, so assign a new ID when replacing a physical printer. The database stores measurements and state in plaintext, without account tokens, filenames, serial fields or images. Rows older than seven days expire on startup and during writes. While stopped, the file remains on disk. A failed write displays a dashboard warning and the sampler retries. Missing readings cannot be backfilled.

## Elegoo cloud on stock firmware · experimental

Keep the printer in cloud mode. Create a separate companion session through the Elegoo account page on a desktop with a graphical browser. Use a private OS account and a Python virtual environment. These instructions use the same Python interpreter for installation and launch.

```sh
python3 -m pip install playwright "paho-mqtt>=2,<3"
python3 -m playwright install chromium
python3 elegoo_cloud.py login --session ~/.workshop/elegoo.json
```

Use `--region china` for a China-region login. Sign in directly on Elegoo's page. The helper implements the account page messages used by Link Workshop, then lists account printers and their serial numbers. It never needs your account password in a config file. Use `python3 elegoo_cloud.py devices --session ~/.workshop/elegoo.json` to list devices again. No live account was used during development. The sign-in page and its message format may change.

**Protect the session.** The JSON contains usable account tokens in plaintext, even though this application sends no printer commands. Use a private, non-synced folder outside the application. On Unix use mode 600. On Windows restrict the folder to your account. For a headless host you can transfer this dedicated session over an encrypted connection, restrict its permissions and remove the staging copy. The destination must be writable for token rotation. Never share a session file with Android, a second service or another printer entry. Stop the service before renewing manually.

Create `fleet.json` in the extracted folder. Replace the example serial with the one printed by the login command.

```json
{
  "version": 2,
  "primary": "bedroom",
  "printers": [
    {
      "id": "bedroom",
      "name": "Bedroom",
      "driver": "elegoo-cloud",
      "options": {"session": "~/.workshop/elegoo.json", "serial": "YOUR_SERIAL"}
    }
  ]
}
```

```sh
python3 companion.py --config fleet.json --history --no-camera
```

Once paired, compare temperatures, progress and layer with the official app while idle and printing. The host requests a distinct MQTT client identity and subscribes only over TLS. If the cloud offers only an insecure broker, rejects that identity or drops the connection, HTTPS report polling remains available. Set `"push": false` in the cloud options to use polling alone. A report older than 45 seconds becomes stale. A successful fetch alone cannot make old reports current. Cloud account rejection requires another sign-in and restart. Cloud data may be sparse and change-only, so check the printer directly before acting. This adapter does not log in to Agora RTM and cannot fix command disconnects.

## OctoPrint with an optional independent camera

Set OCTO_KEY in the service environment. Use a key with read access to printer and job status. Choose a trusted origin without a path. The adapter requests [printer state](https://docs.octoprint.org/en/main/api/printer.html) and [job status](https://docs.octoprint.org/en/main/api/job.html). It maps tool 0 to the primary nozzle by default. Set tool to a different integer index for your machine. Other tools appear as live channels. An idle report alone cannot confirm completion.

```json
{
  "version": 2,
  "primary": "bench",
  "printers": [{
    "id": "bench",
    "driver": "octoprint",
    "options": {"url": "https://octoprint.example", "api_key_env": "OCTO_KEY", "tool": 0},
    "camera": {"driver": "http-still", "options": {"url": "https://camera.example/snapshot.jpg"}}
  }]
}
```

Replace the URLs and save as fleet.json. Remove the camera property if unused. Install Pillow for still cameras. Use --no-thermal to disable FLIR while leaving still cameras enabled.

```sh
python3 companion.py --drivers
python3 companion.py --config fleet.json --check
python3 companion.py --config fleet.json --history --no-thermal
```

## Klipper / Moonraker and other adapters

The included `fleet.example.json` combines two printers. Keep only the entries you use. Set `primary` to one of their IDs. Restart to apply changes. Use 1–32 entries. Choose stable lowercase IDs with letters, digits, hyphens or underscores. Options named with an `_env` suffix contain the **name** of an environment variable. Set its value in the host's service environment. Do not put secrets in fleet.json.

| Driver | Required options | Optional options |
| --- | --- | --- |
| elegoo-cloud | session, serial | push (defaults to true) |
| elegoo-lan | host, serial | password_env (defaults to WORKSHOP_LAN_PASSWORD) |
| octoprint | url, api_key_env | tool (default 0) |
| moonraker | url (origin only, including port) | api_key_env (omit for a trusted local client) |

For a Moonraker-only installation no third-party Python packages are required. Prefer a trusted HTTPS endpoint when sending API keys. The monitor queries webhooks, print_stats, virtual_sdcard, extruder and heater_bed every five seconds. Layer values depend on the slicer's SET_PRINT_STATS_INFO support. Unsupported metrics stay blank. See [Moonraker queries](https://moonraker.readthedocs.io/en/latest/external_api/printer/) and [Klipper status fields](https://www.klipper3d.org/Status_Reference.html#print_stats).

The active FLIR backend uses Aravis on Linux. Keep `--no-camera` on other systems unless your camera libraries are configured. The one-hour rolling history uses RAM and resets on restart. It does not record images, serials or filenames. The service has no command queue. For extension instructions and the neutral API see [ADAPTERS.md](ADAPTERS.md).

## Original Raspberry Pi and LAN workflows

The Pi can keep a Centauri Carbon 2 LAN Only session open, host one FLIR Ax5 camera, or do both. Android can read the latest measurements and up to an hour of history when you reopen the app. You can try everything with simulated data first.

**Read-only printer access.** The Pi registers a client, maintains its connection and requests status. Print controls, uploads and cloud sign-in stay on the phone. This service cannot repair cloud RTM disconnections or retry failed commands. It runs separately from the experimental tools in `tools/research`.

## Try it locally

Use Python 3.10+ on Raspberry Pi OS or Debian. Open a terminal in the unzipped companion directory or the repository's `tools/companion`. For imaging, keep `flir_snapshot.py` beside `companion.py` or in `../thermal/`.

Run a simulated print with no external packages, printer or camera.

```sh
python3 companion.py --demo --history --no-camera
```

Enter a unique random companion password of 16–256 printable ASCII characters. The process listens on the Pi's loopback address by default. In a second terminal on the Pi, try these requests. Enter the same password when curl prompts.

```sh
curl -fsS --user workshop http://127.0.0.1:8765/v1/status
curl -fsS --user workshop http://127.0.0.1:8765/v1/history
```

Expect `simulated: true`, a live printer, a disabled camera and a new history sample about every five seconds. Stop with Ctrl+C. To see a moving simulated hot spot and run the full test suite, use the following.

```sh
sudo apt install python3-numpy python3-pil python3-paho-mqtt
python3 -m unittest -v
python3 companion.py --demo --history
```

The original LAN and camera tests passed with Paho 1.x and 2.x, including a loopback MQTT broker. Both demo modes and authenticated status and history requests were exercised on Linux. Hardware, phone pairing and startup on a real Pi still need testing.

## Connect the phone

1. Put both devices on a private VPN such as Tailscale. Use the Pi's numeric VPN IPv4 address. Allow only the intended phone to reach TCP port 8765. An isolated, trusted LAN is an alternative. HTTP Basic sends credentials, print filenames and imagery without transport encryption. Never forward the port, publish it to the internet or put passwords into URLs.
2. Stop the local demo. Substitute your Pi's address for the example address below.

   ```sh
   python3 companion.py --demo --history --bind 100.80.10.20
   ```

3. Open **Pi companion** in Link Workshop, enter `100.80.10.20:8765` with your Pi's actual address and the companion password, then tap **Test and save**. The Android client supplies the username `workshop`. The dashboard should show simulated data.
4. Once a physical camera is live, use **Add thermal camera**. The dashboard hides this action during simulation. For a manual MJPEG entry use `http://100.80.10.20:8765/stream.mjpg` with the same username and password. The stream shows colorized pixels. Use the raw image for pixel measurements.

The server accepts a specific address assigned to the Pi. Android accepts private LAN IPv4 or VPN addresses in 100.64.0.0/10. Omit paths and hostnames when pairing. To change the port, set `--port` on the Pi and include the new port on the phone.

## Monitor a real CC2

Use a printer already configured for **LAN Only** and reachable on its private LAN IPv4 address. The printer session uses unencrypted MQTT on TCP 1883, so keep that network trusted even when the phone uses a VPN. Use the printer's LAN access code, separate from the companion password. No Elegoo account is required. Test with the printer idle and close other direct clients first. Firmware may restrict simultaneous clients.

In Bash, substitute your printer IP, serial number and Pi VPN address below. This prompts for the LAN code without putting it in shell history. The companion then asks for its own password.

```bash
sudo apt install python3-paho-mqtt
(
  read -rs -p 'Printer LAN access code: ' WORKSHOP_LAN_PASSWORD
  echo
  export WORKSHOP_LAN_PASSWORD
  python3 companion.py --bind 100.80.10.20 --history --no-camera \
    --printer 192.168.1.70 --serial YOUR_SERIAL
)
```

The monitor polls every 15 seconds and merges intervening updates. A sequence gap or 45 seconds without fresh data marks readings stale. Temporary failures retry after increasing delays up to 60 seconds. A rejected registration or access refusal stops the printer worker. Check the code, serial and other clients, then restart the companion. It never asks the printer to evict another client. If direct control is disrupted, stop the Pi session before reconnecting from Android.

## Add a physical thermal camera

Use a single A5, A15, A35 or A65. Connect the camera to the PoE injector's powered output and the Pi's Ethernet interface to its data port. Keep a separate network connection for the phone and printer. For a link-local camera, configure the dedicated Ethernet interface for link-local IPv4. Close direct camera viewers before starting.

```sh
sudo apt install python3-numpy python3-pil python3-gi gir1.2-aravis-0.8 aravis-tools-cli
arv-tool-0.8
python3 companion.py --bind 100.80.10.20 --history
```

Confirm Aravis lists a single supported camera. The last command runs camera-only. For combined operation remove `--no-camera` from the real printer command. The camera worker changes temporary acquisition settings, requests temperature-linear Mono16 and captures up to two frames per second even without viewers. It rejects unrecognized formats and scales. Verify temperatures against the camera's own software before interpreting them. This preview is unsuitable for unattended safety decisions.

## Responses and troubleshooting

Every route requires HTTP Basic authentication. A 401 indicates missing or incorrect credentials. A 503 on an image route means no fresh frame. Camera failures retry independently and expire the previous frame immediately. Frames also expire after five seconds.

| GET path | Contents |
| --- | --- |
| `/v1/status` | Version, simulation flag, independent device states and ages in milliseconds. Only use readings when the corresponding state is `live`. Printer status may retain a previous filename and values while disconnected. |
| `/v1/history` | Requires `--history`, otherwise 404. Up to 720 five-second samples in RAM, cleared on restart. Includes epoch milliseconds, device ages, progress, layer and nozzle, bed, peak and center temperatures. Gaps have null readings. No images or job identifiers. |
| `/snapshot.jpg`, `/stream.mjpg` | Latest color image and continuous MJPEG preview. |
| `/raw.png`, `/thermal.json` | Raw 16-bit counts and metadata. Match the X-Frame headers and calculate °C as count × kelvin_per_count − 273.15. |

History pairs the latest available readings at sample time. The two sensors can have different ages, and separate jobs can appear in the same hour. Keep the Pi clock synchronized.

## Optional startup with systemd

After a successful foreground test, stop the foreground process. From the companion directory, copy the runtime files to a dedicated location. The sample below starts printer-only.

```sh
sudo install -d -m 0755 /opt/link-workshop
sudo install -m 0644 companion.py printer.py elegoo_cloud.py fleet.py workshop.py adapters.py dashboard.html /opt/link-workshop/
sudo touch /etc/link-workshop.env
sudo chmod 0600 /etc/link-workshop.env
sudoedit /etc/link-workshop.env
```

Set both values in the root-only environment file. Replace these placeholders. Keep this file off shared drives and out of source control.

```ini
WORKSHOP_PREVIEW_PASSWORD='replace-with-unique-random-password'
WORKSHOP_LAN_PASSWORD='replace-with-printer-lan-code'
```

Create `/etc/systemd/system/link-workshop.service` with your addresses and serial. For camera support, copy `flir_snapshot.py` into `/opt/link-workshop/` and remove `--no-camera`. For camera-only operation also omit the printer and serial arguments and LAN password.

```ini
[Unit]
Description=Link Workshop Pi monitor
Wants=network-online.target
After=network-online.target

[Service]
DynamicUser=yes
WorkingDirectory=/opt/link-workshop
EnvironmentFile=/etc/link-workshop.env
ExecStart=/usr/bin/python3 -B /opt/link-workshop/companion.py --bind 100.80.10.20 --history --no-camera --printer 192.168.1.70 --serial YOUR_SERIAL
Restart=on-failure
RestartSec=15
NoNewPrivileges=yes
PrivateTmp=yes
ProtectSystem=strict
ProtectHome=yes

[Install]
WantedBy=multi-user.target
```

```sh
sudo systemctl daemon-reload
sudo systemctl enable --now link-workshop.service
sudo systemctl status link-workshop.service
sudo journalctl -u link-workshop.service -n 30
```

Check the dashboard too. The HTTP service can be running while a device is unavailable. After changing credentials, run `sudo systemctl restart link-workshop.service`. Use `sudo systemctl disable --now link-workshop.service` to stop it and disable startup.
