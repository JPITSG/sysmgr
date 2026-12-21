# System Manager

A self-hosted Android device-management app and a small companion server daemon.
It lets you keep an eye on and remotely control an Android phone over your own
infrastructure — location logging, push notifications and loud alerts, scheduled
volume/Do-Not-Disturb rules, battery alerts, remote reboot automation, calendar
and contacts from your own server, and an embedded OpenVPN client that works
without root — all driven from a server you run yourself.

This is a personal project built around one owner's setup. It's shared in case
the pieces are useful to others; it is provided as-is, with no warranty (see
[License](#license)).

> **Heads up:** it's designed for a single trusted phone talking to a server
> you control on a private network. It is not a hardened, multi-tenant product.

---

## Architecture

```
   ┌─────────────────────┐        Unix control socket        ┌──────────────────┐
   │  Local automation    │  key=value on /tmp/sysmgrd.sock   │                  │
   │  (e.g. openHAB rules,│ ────────────────────────────────▶ │     sysmgrd      │
   │   cron, scripts)     │   action=message|reboot|alarm|    │  (Node.js daemon)│
   └─────────────────────┘         ping|vpn|vnc                │                  │
                                                               │  HTTPS + WSS     │
   ┌─────────────────────┐         WSS (Basic auth, TLS)       │  Basic auth      │
   │  Android phone       │ ◀───────────────────────────────▶ │  self-signed TLS │
   │  "System Manager" app│    notifications, alarms, reboot,  │  GPS → MySQL     │
   │  (VpnService, etc.)  │    vpn cmds, GPS + notification     │  notif → JSONL   │
   │                      │    backups (with acks)             │                  │
   └─────────────────────┘                                     └──────────────────┘
```

- The **app** on the phone opens a persistent authenticated WebSocket ("Remote
  Link") to **sysmgrd** and also works standalone for the on-device features.
- **sysmgrd** exposes an HTTPS/WSS endpoint for the phone and a local Unix
  **control socket** so anything on the server (openHAB rules, cron, a shell
  script) can push commands to the phone by writing simple `key=value` lines.
- The **OpenVPN client** is entirely on the phone: an embedded `openvpn` binary
  driven through Android's `VpnService`.
- **Calendar & Contacts** talks straight to your CalDAV/CardDAV server. sysmgrd
  isn't involved.

---

## Features

**On-device**
- **Overview and themes** — the app opens on a status overview rather than a
  settings list. A dial shows one arc per feature (running, needs attention or
  off) with battery, network and Remote Link vitals beneath it, a banner appears
  when your server has a newer APK, and every feature is a tile showing its live
  state: lit in the feature's colour when running, red when it needs attention,
  grey when off. Tap a tile to open that feature's settings page. Every feature
  with an on/off of its own (Remote Link, OpenVPN, VNC Server, Beacon, Calendar
  & Contacts, GPS Logger, Notification Backup, High Priority Alerts, Battery
  Alerts, Reboot Automation, automatic backups, automatic upgrades and the Log)
  also carries a switch right on the tile. Turning one off always works; turning one on needs the feature to be
  ready — a server address filled in, a profile imported, a permission granted
  — so until then the switch is faded, and a tap on it says what is missing
  instead. Light, dark or follow-the-phone themes can be switched from the
  header or from **Appearance**.
- **GPS logging** — reports location on a schedule, on Wi-Fi change, and/or at
  startup, with a configurable accuracy/timeout strategy.
- **Remote notifications & high-priority alerts** — the server can push a
  notification (optionally with an image); matching alerts can trigger a loud
  alarm tone + vibration even in silent/DND.
  High-priority alerts and remote `action=alarm` commands stop on volume up/down,
  screen on/off, or unlocking. Both play one tone cycle when started unlocked,
  and loop when started locked, up to their maximum duration. High-priority
  alerts use the configured Play duration; remote alarms use `length` (default
  15 seconds). Omitting `tone` uses the configured High Priority Alerts tone.
- **Notification history** — unlimited local history with images, pagination,
  and save/share, plus per-notification Delete/Clear actions. Tapping an image
  opens a full-screen viewer: pinch, double-tap or mouse-wheel zoom with pan and
  fling, swipe between the history's pictures, drag up or down to close, rotate,
  and save to any folder through the system file picker or share.
- **Notification backup** — optionally mirror every user-facing notification to
  your server over the Remote Link. Each notification is hashed, queued in a
  durable on-device outbox, and delivered with retry until the server
  acknowledges it; the server appends it (with its own receive time) to a
  JSON-lines store. Toggles for on/off and whether to include System Manager's
  own notifications; the app tells you if the server isn't storing them.
  A History on the page keeps the phone's own copy of what was backed up, with
  details the server record leaves out (message senders, line breaks, sub text,
  the attached picture, which opens in the same viewer).
- **Calendar & Contacts** — keeps calendars and address books from a CalDAV and
  CardDAV server on the phone, where every calendar, phone and messaging app can
  use them, and brings what you add, change and delete there to the server.
  Nextcloud signs in through the browser and gives the app a password of its own;
  any other server takes an address, a username and a password. Only encrypted
  connections are used. Several accounts, shared calendars and several address
  books work side by side, each with its own switch.
  - Repeating events with moved or cancelled occurrences, guests, time zones,
    contact photos, groups and custom labels go both ways. Only what you changed
    is replaced in the server's copy, so details the phone knows nothing about
    stay there. A **self-check** works out, for every item that arrives, what
    would be written back after an edit, and lists anything that would get lost.
  - Changes made on both sides are combined. Where both changed the same detail,
    the phone shows the server's version and a notification asks which one stays.
  - A save or a deletion only goes through while the server still has the version
    the phone has seen. Many deletions at once wait for your OK, whichever side
    they come from.
  - An event moved to another calendar on the phone is moved on the server as it
    is. Where the server doesn't move it, it is deleted in the one calendar and
    made anew in the other, unless it has guests. An event that can't go along,
    for example out of a calendar you may only look at, goes back and History says
    why.
  - The History keeps what was replaced or deleted for 30 days, with a button to
    restore it, to undo a change or to use your own version after all. It also
    says what couldn't be saved, for example in a calendar you may only look at.
  - Android schedules the syncs: every 15 minutes to once a day, and shortly after
    a change on the phone, optionally only on Wi-Fi. Nothing runs in between.
- **Reboot automation** — uses an Accessibility service to open the power menu
  and trigger a reboot (gesture + optional PIN), locally or remotely.
- **Scheduled volume / DND rules** — set media/ring/notification/alarm volumes
  and Do-Not-Disturb at chosen times.
- **BLE beacon** — broadcasts the phone as a standard iBeacon so your own BLE
  receivers can locate it by RSSI. The transmit rate is driven by **battery
  rules** you define ("at or above 66%, broadcast every 10s; at or above 33%,
  every 30s; otherwise stay silent"); the highest matching threshold wins, and
  the rate re-evaluates as the battery moves. Timing is handled by the
  Bluetooth controller. Reported advertising interruptions and failed starts
  recover automatically, with retries from 1s up to 60s and a 10s timeout per
  start attempt. Each retry checks the current battery rule and permissions.
  Enable logging to capture beacon restarts, screen/idle transitions, and
  recovery events. No wake lock is held; recovery may wait while the CPU sleeps,
  and the reported state does not prove packets are reaching a receiver. The panel
  shows live state, frequency, active rule, battery, transmit power and
  identity. Note that Android randomises the on-air Bluetooth address — match
  your receivers on the **proximity UUID**, not on a MAC.
- **Battery alerts** and **Wi-Fi change monitoring**.
- **Service notification control** — Android owns notification visibility.
  Every foreground service posts on its own named channel (task runner,
  Remote Link, VPN, beacon, VNC), so individual notifications are shown or
  hidden per channel in the system's notification settings; a **Notification
  Settings** shortcut sits under **Permissions**. The Wi-Fi monitor keeps the
  one in-app switch — turning it off moves the monitor into the Accessibility
  service, so no notification is created at all.
- **Full backup/restore over Remote Link** — one compressed `tar.gz` preserves
  all app preferences, credentials, notification history and images, the app
  log, queued notification backups, and the complete OpenVPN profile. Synced
  calendars and contacts aren't included: they are downloaded again. The server
  keeps the five most recent backups, and Restore lists them with their date and
  size to choose from. The app says first if some of your changes to calendars
  and contacts haven't reached their server yet. **Automatic backups** make one
  every day at the time you choose. If the phone is off or the Remote Link is
  down at that time, the backup is made as soon as the server can be reached
  again; one that fails is tried again after 15 minutes, 30 minutes, 1 hour and
  2 hours, and the Backup page says what went wrong.
- **Remote Link quality tests** — measure average round-trip latency over a
  10-second sample window with live results, then measure both directions with
  live byte progress during a sequential exact 1 MiB upload to sysmgrd and
  1 MiB download back to the app. Either test can be stopped while it runs;
  results remain `Unknown` until each test is run.
- **Remote Link availability statistics** — persist connection transitions and
  show uptime percentage plus total downtime (`HH:MM:SS`) over a rolling
  24-hour window. A new installation accumulates its first window from the
  first observed link state; no background polling is used.

**Embedded OpenVPN client**
- A cross-compiled `openvpn` 2.7.5 binary (OpenSSL 3.5.7, LZO 2.10, LZ4 1.10.0)
  is shipped inside the APK and driven over its management interface.
- **tun and tap** both work on an **unrooted** phone: tun via `VpnService`, and
  tap via a userspace Ethernet⇄IP bridge (ARP + framing, IPv4).
- Import a `.ovpn`/`.conf` plus certificate files; the profile is validated on
  import (structure, X.509/key checks, and a real launch-and-hold test).
- Connect/disconnect from the app or remotely via the Remote Link.

**Server (sysmgrd)**
- HTTPS + WSS with HTTP Basic auth and a self-signed TLS certificate generated
  at startup.
- Persists GPS reports to MySQL with home-radius privacy redaction.
- Local control socket for pushing `message` / `reboot` / `alarm` / `ping` /
  `vpn` / `vnc` commands to the phone.

---

## Repository layout

```
app/                     Android app (plain Java, no Gradle)
  src/main/java/...       source
  src/main/res/...        resources
  src/main/AndroidManifest.xml
sysmgrd/sysmgrd          Node.js server daemon entry point
sysmgrd/apk-version.js   Dependency-free APK manifest/version reader
native/build-openvpn.sh  Reproducible cross-compile of the embedded openvpn binary
design/                  Source for the launcher icon and the in-app icon set
tests/                   Beacon recovery, sync and backup tests, and a UI screenshot tour
ISSUES.md                Internal audit notes / known issues
```

---

## Building

### Android app

The app is plain Java built with the standard Android SDK build tools — **no
Gradle**. The pipeline is: `aapt2 compile/link` → `javac` (source/target 8) →
`d8` → inject `classes.dex` and `lib/arm64-v8a/*.so` → `zipalign` → `apksigner`.

Prerequisites:
- Android SDK **build-tools 36.0.0** and platform **android-36**
- A JDK (for `javac`)
- Android **NDK r27** (only needed to build the embedded OpenVPN binary)
- `minSdkVersion` 26, `targetSdkVersion` 36

The exact wrapper script that wires these tools together is environment-specific
(it hard-codes local SDK paths and a debug keystore) and is intentionally not
committed. Point the tools at your SDK/NDK and keystore to produce a signed APK.

Run `python3 tests/test_beacon_recovery.py` with a JDK 9+ to check beacon
recovery against simulated Android callbacks and time. This does not test
Bluetooth reception or device-specific sleep behavior.

Run `python3 tests/test_dav_sync.py` to check Calendar & Contacts without a
phone or a server: reading and rewriting events and contacts, time zones, the
HTTP and XML handling, and the sync itself with random changes and interruptions.

Run `python3 tests/test_backup_schedule.py` with a JDK to check when automatic
backups are due, in several time zones and when the clocks change.

Run `python3 tests/test_backup_keep.py` to check which backups the server keeps,
lists and sends.
It needs Node.js and openssl, and uploads to a private copy of sysmgrd on
127.0.0.1 with its own control socket, so a running sysmgrd isn't disturbed.

#### Interface assets

The interface is built in code (no layout XML), on a small design system in
`Ui.java` that holds a light and a dark palette; the activity is recreated when
the theme changes. Two generators keep the artwork reproducible:

- `python3 design/gen_ui_icons.py` writes the line icons in
  `res/drawable/ic_*.xml` from one source, so they share a grid and stroke.
- `python3 design/icons/launcher_icons.py --apply` writes the launcher icon (an
  adaptive icon: background, foreground and themed-icon layers) and derives the
  status-bar glyph from it. It then measures the rendered artwork and fails if
  it comes within 6 units of the safe zone launchers guarantee, or leaves its
  status-bar glyph less than 2.4dp of padding, so the icon cannot drift into
  hugging its margins (`--check` runs only that test; it needs Pillow and
  Inkscape). `--preview sheet.html` renders the icon under every mask, with the
  margin guides drawn on it.

`python3 tests/ui_tour.py --out /tmp/tour --themes light dark` drives an
already-running emulator or phone over `adb`: it opens every page, scrolls each
to its end and saves one stitched screenshot per page, for a quick visual check
of both themes. It only navigates and scrolls (needs Pillow).

### Embedded OpenVPN binary

The native binary is produced by a committed, reproducible script:

```
native/build-openvpn.sh
```

It downloads and verifies OpenVPN + OpenSSL + LZO + LZ4 (+ libcap-ng),
cross-compiles them for **arm64-v8a / API 26** with the NDK (deps static,
bionic dynamic, 16 KB page aligned, patched to `TARGET_ANDROID` so tun/routes/
DNS go through the `VpnService` management interface), and stages
`app/src/main/jniLibs/arm64-v8a/libopenvpn.so`. It self-skips when the version
stamp is unchanged (`FORCE_NATIVE=1` forces a rebuild).

### Server (sysmgrd)

`sysmgrd/sysmgrd` and its adjacent APK reader have no npm dependencies. Keep
both files together and run the daemon with Node 14+.

---

## Running

### sysmgrd

```
sysmgrd [--config=<path>] --bindip=<ip> --bindport=<port> --log=<path> --users=<user:pass,user2:pass2> [--backupfile=<path>] [--upgradeapk=<path>]
```

Daemon options can also be read from `--config=<path>`. Each non-empty line
contains an option name, whitespace, and its value (without the leading `--`
or `=`), for example:

```
# Full app backup archive
backupfile /etc/scripts/tmp/sysmgr.backup.tar.gz
```

Blank lines and lines beginning with `#` are ignored. If an option is present
in both places, the command-line value wins. Keep config files containing
credentials outside version control and readable only by the daemon user.

Optional GPS→MySQL persistence is enabled by adding `--gps-mysql-*`
(host/socket, database, table, user, password) and `--gps-home-lat/lon` args.
All credentials are supplied at runtime — nothing is stored in the repository.

Optional notification backup is enabled by adding `--notificationstore=<path>`;
the daemon appends each backed-up notification as one JSON object per line
(JSON Lines) to that file, created `0600`. Point it outside the repository. The
file only grows — rotate or prune it yourself if needed. The app's Notification
Backup panel tracks the last acknowledged send and the cumulative number of
notifications successfully delivered from that device.

Full app backups are enabled with `--backupfile=<path>`. The app uploads and
restores the authenticated archive through the Remote Link server at
`/backup`; sysmgrd streams uploads to a temporary file and atomically replaces
the configured `tar.gz` with mode `0600`. The Backup panel remains unavailable
unless the Remote Link is connected and this option is configured.

The configured file is always the latest backup. The four before it stay in the
same folder, named after the moment (UTC) they were stored, for example
`sysmgr.backup.20260102T030405678Z.tar.gz`; anything older is removed after the
next successful upload. `/backups` lists what there is as JSON, latest first,
with the `id`, `stored_at_ms` and `bytes` of each; `/backups/<id>` sends that one,
and `/backup` always sends the latest. An id keeps meaning the same backup when
newer ones arrive.

In-app upgrades are enabled with `--upgradeapk=<path>` (or
`upgradeapk /path/to/SystemManager.apk` in the config file). When configured,
the app shows an Upgrade panel with the currently installed version and the
served APK's version, modification date, and size. On Linux, sysmgrd reads the
version name and code from the APK's embedded manifest, caches them, and watches
the containing directory with inotify. Direct writes and atomic replacements
invalidate the cache before it is reparsed; no polling is used. Cached version
metadata is included in Remote Link status messages, so the app can compare
versions without downloading the APK.

The Upgrade panel's automatic-upgrades switch checks this metadata whenever the
app is entered with an active Remote Link. If the backend's version code is
newer, the app prompts with the backend's version name and downloads the APK
only after confirmation. Refresh still downloads and independently inspects the
APK, while Upgrade downloads and validates it before handing it to Android's
package installer. The APK may be replaced without restarting sysmgrd.

Optional state-file outputs for automation are enabled with `--statefile`,
`--statefilevpn`, and `--statefilevnc`. The first contains `Online` or `Offline`.
The VPN and VNC files contain `Disabled`, `Disconnected`, or `Connected`, based
on the latest heartbeat; both are forced to `Disabled` whenever the Remote Link
is not established.

Push a command to the phone from the server by writing to the control socket,
for example:

```
printf 'action=vpn\ncmd=connect\n' | socat -t 90 - UNIX-CONNECT:/tmp/sysmgrd.sock
```

VNC uses the same command path. Enable its on-device **Allow VNC control from
Remote Link** switch first, then use `cmd=enable`, `cmd=disable`, or
`cmd=status`:

```
printf 'action=vnc\ncmd=enable\n' | socat -t 90 - UNIX-CONNECT:/tmp/sysmgrd.sock
```

### App

Sideload the signed APK, then open the app and configure each section (Remote
Link endpoint + credentials, GPS logger, alerts, VPN profile, etc.). Several
features require you to grant Android permissions (location, notification
access, calendar, contacts, accessibility, VPN consent, battery-optimization
exemption).

---

## Security notes

- **Self-hosted and single-tenant by design.** Intended for one trusted phone
  and a server you control on a private network.
- **Server credentials are runtime-only.** sysmgrd's Basic-auth users, the
  MySQL password, and its TLS certificate are provided/generated at run time;
  none are committed. Full app backups intentionally contain the app's private
  credentials (the calendar server's included) and VPN key material, so protect
  the configured backup file and the older ones next to it like any other secret
  and keep them outside the repository.
- **TLS is self-signed.** The app has a developer option to accept any TLS
  certificate for the Remote Link — appropriate only for a trusted LAN, not the
  public internet.
- **Debug signing.** The build uses a local debug keystore; produce your own
  signing key for anything beyond personal sideloading.
- See `ISSUES.md` for an honest list of known limitations.

---

## Third-party components

This repository's own source is MIT-licensed. Building the embedded VPN binary
downloads and compiles third-party projects that are governed by **their own
licenses** — notably **OpenVPN (GPLv2)**, plus OpenSSL, LZO, LZ4 and libcap-ng.
Their source and the resulting binary are not part of this repository (they are
fetched at build time). If you distribute an APK that bundles the OpenVPN
binary, the obligations of those licenses apply to that distribution.

---

## License

[MIT](LICENSE) © 2026 JP IT
