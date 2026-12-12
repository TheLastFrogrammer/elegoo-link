# Link Workshop · Raspberry Pi companion

The Pi can keep a Centauri Carbon 2 LAN Only session open, host one FLIR Ax5 camera, or do both. Android can read the latest measurements and up to an hour of history when you reopen the app. You can try everything with simulated data first.

**Read-only printer access.** The Pi registers a client, maintains its connection and requests status. Print controls, uploads and cloud sign-in stay on the phone. This service cannot repair cloud RTM disconnections or retry failed commands. It runs separately from the experimental tools in `tools/research`.

## Try it locally

Use Python 3.9+ on Raspberry Pi OS or Debian. Open a terminal in the unzipped companion directory or the repository's `tools/companion`. For imaging, keep `flir_snapshot.py` beside `companion.py` or in `../thermal/`.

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

Both layouts passed the ten local tests with Paho 1.x and 2.x, including a loopback MQTT broker. Both demo modes and authenticated status and history requests were exercised on Linux. Hardware, phone pairing and startup on a real Pi still need testing.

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
sudo install -m 0644 companion.py printer.py /opt/link-workshop/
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
