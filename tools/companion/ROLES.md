# Choose the host and clients

Hosting is optional. Decide which device should maintain each printer connection. You can run both a host and a client on one device.

| Goal | Printer connection | Viewer |
| --- | --- | --- |
| Phone only | Link Workshop Android | Its normal printer screen |
| Phone hosts for a TV, tablet or another phone | Link Workshop Android | Open the address displayed by Other apps in a browser |
| Phone hosts while a PC or Pi records | Link Workshop Android | The paired companion reads the phone and serves history |
| Always-on PC or Pi | Companion direct printer adapter | Android Pi companion or any authorized dashboard browser |
| Phone runs all fleet features | Termux companion with direct adapters or a paired Android source | Local browser, Android Pi companion, or other authorized browsers |
| Phone hosts one printer and watches another | Android Other apps and an independent companion elsewhere | Android Pi companion reads that other host |

## Native Android host

1. Connect to the printer as usual using LAN or Elegoo cloud.
2. Open Settings → Automations & integrations → Other apps. Enable **Answer apps on this Wi-Fi**.
3. Open the displayed address on a viewer, including Silk on Fire TV. Request pairing and approve only the matching code on the host. Remove a device in Other apps to revoke access.

The native host normally listens on 8765 and serves its own dashboard at /. It uses paired bearer tokens. Use its browser page for a second Android phone. The Pi companion screen expects a different protocol. Keep the phone connected and the printer service running. If the host goes offline, clients cannot collect new readings.

## Pair a computer or a Termux session to Android

Use Python 3.10+ in this folder. On Windows substitute py -3 for python3. In Termux install Python with `pkg install python` and keep the extracted project and credentials under the private home folder. No extra Python packages are needed for phone telemetry.

From a computer, replace the example with the address shown by Other apps. On the same phone use 127.0.0.1 instead. Use a trusted local network or private VPN. For a home VPN enable the matching switch on Android. HTTP sends pairing and status traffic without encryption. Never expose either server to the public internet.

```sh
python3 phone.py pair 192.168.1.42:8765 --name "Workshop PC"
python3 phone.py status
```

The first command requests approval. The second reads once and exits without opening any listening port. Repeat status as desired. Pair once per client. The token is kept in ~/.workshop/phone.json in plaintext with owner-only permissions on Unix. On Windows keep the folder private. Do not share the file. To pair another host specify a different --session path on each command. For a changed phone address, revoke the old pairing and pair again into a new file. Avoid DHCP address changes with a router reservation.

## Dual role on the same phone

Run these commands in Termux after enabling the Android host. Skip the pairing command if already paired on loopback.

```sh
python3 phone.py pair 127.0.0.1 --name "Local recorder"
python3 phone.py serve --archive ~/phone.sqlite
```

Choose a separate dashboard password of 16–256 printable ASCII characters. The paired companion reads the Android service on 8765 and serves the local dashboard on http://127.0.0.1:8766/dashboard with username workshop. In Android Settings → Pi companion enter 127.0.0.1:8766 and that dashboard password. Use Test and save. This client view never changes the app's printer connection. The Android host continues to publish its own direct printer readings. The bridge transfers telemetry, including available fans, without copying printer credentials, filenames or camera feeds. Use the native host page for its camera.

Keep Termux running while collecting. Android may suspend either process. A stopped recorder cannot recover missed observations. Ctrl+C stops only the recorder. Turn off Other apps separately to stop native hosting.

## PC, Pi or phone as shared fleet host

The same serve command runs on a computer after pairing. It binds to loopback unless you specify --bind with the hosting machine's own private IPv4 address. For example, if the PC owns 192.168.1.30, run the following on that PC.

```sh
python3 phone.py serve --bind 192.168.1.30 --archive workshop.sqlite
```

Clients use 192.168.1.30:8766 and the companion password. Each viewer with that password can see all configured telemetry and history. Revoking the companion on Android cuts off future reads but does not erase stored history or disable downstream access. Stop the companion or change its password separately.

For a mixed fleet include a paired phone entry alongside other printers in fleet.json. Use a distinct ID per source and avoid configuring a second direct connection to the same printer.

```json
{
  "version": 2,
  "primary": "bedroom",
  "printers": [
    {"id":"bedroom","driver":"workshop-phone","options":{"session":"~/.workshop/phone.json"}},
    {"id":"studio","driver":"moonraker","options":{"url":"http://192.168.1.90:7125"}}
  ]
}
```

```sh
python3 companion.py --config fleet.json --port 8766 --no-camera --history
```

The browser shows all printers. Android Pi companion sees the selected primary. Direct printer adapters work without a phone host. Follow README.md for their individual requirements. Use --port 8766 whenever a native host already occupies 8765 on the same device. There is no automatic failover or command forwarding.
