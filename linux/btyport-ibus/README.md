# ibus-btyport

Pure-Python IBus input method engine that receives Bluetooth SPP text directly via BlueZ `Profile1` and commits it into the focused window without touching the clipboard. Counterpart to [`btyport-fcitx`](../btyport-fcitx/README.md) for IBus desktops (including default GNOME, with no `GTK_IM_MODULE` setup needed). Part of [BTyPort](../../README.md).

## Install

Requires **IBus** (preinstalled on GNOME). Conflicts with `btyport-fcitx` at the package level because both register the same BlueZ SPP UUID (`1101`); install only one.

```bash
sudo apt install ./ibus-btyport_*.deb
ibus restart
```

For future automatic `apt upgrade` updates (planned; hosted APT repo not yet live), see [`../apt-repo/README.md`](../apt-repo/README.md).

- **Add input source**: Open GNOME Settings -> Keyboard -> Input Sources -> `+` -> add **BTyPort** (on other desktops, use `ibus-setup`).
- **Autostart listener**: The package enables a systemd user service (`btyport-ibus.service`) globally so SPP listening starts on future logins without switching to BTyPort first. To start it immediately in the current session, run `systemctl --user start btyport-ibus` (environments without a systemd user session fall back to starting the listener when BTyPort is first selected).
- **Authorization**: The BlueZ profile requires a paired and authorized (`Trusted`) device. Run `bluetoothctl trust <phone-MAC>` once if no desktop authorization prompt appears.

## Usage

1. Pair the Android app over Bluetooth; mouse/touch uses kernel HID, and text uses SPP.
2. Select **BTyPort** as the active IBus input source when typing from the phone. Physical keyboard keys pass through as English while staged UTF-8 text from the phone is committed via `commit_text` (per [text-delivery-boundary.md](../../docs/text-delivery-boundary.md)). Switch back to a local IME when typing CJK on the PC keyboard.

## Comparison with `btyport-fcitx`

| Feature | `btyport-fcitx` | `ibus-btyport` |
| --- | --- | --- |
| Language / Package | C++ (`amd64` `.deb`) | Pure Python (`Architecture: all` `.deb`) |
| GNOME setup | Requires `GTK_IM_MODULE` environment variables | Native on GNOME, no extra setup |
| Background listener | Loaded at startup (`OnDemand=False`) | `systemd` user unit on login (lazy fallback without systemd) |
| Active IM requirement | Commits even while another Fcitx5 IM is active | Must select **BTyPort** as active IBus input source to commit |

## Build & Package

```bash
# Build distributable ibus-btyport_*.deb (Architecture: all)
./build-deb.sh

# Or run standalone against a running ibus-daemon
./btyport-engine
```

## Architecture & File Layout

```text
Phone --(Bluetooth SPP)--> BlueZ Profile1 --> btyport-engine (IBus) --commit_text--> Focused window
Phone --(Bluetooth HID)--> Linux kernel (no engine required)
```

| File | Responsibility |
| --- | --- |
| `btyport-engine` | IBus engine entry point (key passthrough + SPP listener startup, single source of `VERSION`) |
| `btyport_spp.py` | SPP framing, staged text verification, bounded nonblocking reply queue, and BlueZ `Profile1` (`1101`) adapter |
| `btyport.xml` | IBus component descriptor (`<version>` synced from `btyport-engine` by `build-deb.sh`) |
| `btyport-ibus.service` | `systemd` user unit keeping the SPP listener active after login |

Runtime constraints:
- `WELCOME`, `PONG`, and `TEXT_RESULT` use a bounded nonblocking reply FIFO (64 KiB cap, 1 s absolute deadline from enqueue). `EAGAIN` resumes on GLib writable events; timeouts, errors, zero progress, or queue overflow close the connection and clean up read/write/timer sources.
- Readable callbacks consume up to 4096 bytes at a time and parse frames immediately so valid staged payloads (up to 256 KiB) do not trip the 64 KiB framing buffer.

## Tests

Portable protocol and fault-injection unit tests (no PyGObject, IBus, or BlueZ required, run from the repository root):

```bash
python3 -X utf8 -m unittest discover -s linux/btyport-ibus -p 'test_*.py' -v
```

Native GLib/Gio integration tests on Linux (requires `python3-gi`, `gir1.2-glib-2.0`, and `dbus-daemon`, using a private D-Bus session, BlueZ stub, and in-memory commit callback):

```bash
dbus-run-session -- /usr/bin/python3 -X utf8 linux/btyport-ibus/integration_glib_test.py
```
