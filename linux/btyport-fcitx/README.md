# btyport-fcitx

Fcitx5 C++ addon that receives Bluetooth SPP text directly via BlueZ `Profile1` and injects it into the currently focused window without an external daemon. Part of [BTyPort](../../README.md).

## Install

Requires Ubuntu 24.04 (`amd64`) with **Fcitx5** installed. Conflicts with `ibus-btyport` at the package level because both register the same BlueZ SPP UUID (`1101`); install only one.

```bash
sudo apt install ./btyport-fcitx_*.deb
fcitx5 -r -d
```

For future automatic `apt upgrade` updates (planned; hosted APT repo not yet live), see [`../apt-repo/README.md`](../apt-repo/README.md).

- **Authorization**: The BlueZ profile requires a paired and authorized (`Trusted`) device. Run `bluetoothctl trust <phone-MAC>` once if the desktop prompt does not appear or no agent is running.
- **GNOME (Wayland)**: Add the following to `~/.config/environment.d/im-fcitx.conf`, then log out and back in (standard Fcitx5 setup on GNOME):
  ```ini
  GTK_IM_MODULE=fcitx
  QT_IM_MODULE=fcitx
  XMODIFIERS=@im=fcitx
  ```

## Usage

1. Open Fcitx5 Configuration -> Input Method and add **BTyPort**.
2. Pair the Android app over Bluetooth; mouse/touch uses kernel HID, and text uses SPP.
3. Keep **BTyPort** active for English passthrough from the physical keyboard while receiving staged UTF-8 text from the phone via `commitString` (bypassing key processing and the clipboard). Switch back to a local IME when typing CJK on the PC keyboard.

Multi-chunk text is staged, verified, and committed only upon `TEXT_COMMIT` per [text-delivery-boundary.md](../../docs/text-delivery-boundary.md).

## Build & Package

Build dependencies: `cmake`, `g++`, `fcitx5`, `libfcitx5core-dev`, `libfcitx5utils-dev`.

```bash
# Build distributable .deb via CPack (outputs to build/)
./build-deb.sh

# Or build only the addon shared library
cmake -B build -DCMAKE_BUILD_TYPE=Release
cmake --build build
```

Artifacts:
- `build/btyport.so` — Fcitx5 addon library
- `build/btyport-fcitx_*.deb` — Debian package installing into `/usr/lib/<arch>/fcitx5/` and `/usr/share/fcitx5/`

## Architecture & File Layout

```text
Phone --(Bluetooth SPP)--> BlueZ Profile1 --> BTyPort addon (in Fcitx5) --commitString--> Focused window
Phone --(Bluetooth HID)--> Linux kernel (no addon required)
```

| File | Responsibility |
| --- | --- |
| `src/BTyPortEngine.{h,cpp}` | Minimal passthrough Fcitx5 engine; starts SPP listener |
| `src/BTyPortSpp.{h,cpp}` | BlueZ `Profile1` registration (UUID `1101`) and `commitString` dispatch |
| `src/SppProtocol.h` | Wire framing, UTF-8 validation, and staged session logic (v1 `TEXT` rejected); shared by addon and tests |
| `src/SppReplyQueue.h` | Bounded nonblocking reply FIFO with partial-write offsets and absolute deadlines |
| `src/btyport*.conf.in` | Fcitx5 addon and input method registration templates |

Runtime constraints:
- `WELCOME`, `PONG`, and `TEXT_RESULT` share a single nonblocking FIFO (64 KiB cap, 1 s absolute deadline from enqueue, max 64 write syscalls per callback). `EAGAIN` yields to the event loop; timeout, fatal write error, zero progress, or overflow closes the connection without dropping partial frames.
- Reads consume up to 4096 bytes per callback and parse immediately so back-to-back frames do not exceed the 64 KiB framing buffer. Valid staged text may be up to 256 KiB.
- Checksum mismatches or oversized frames close the connection immediately so a corrupted `TEXT` cannot be skipped before replying to a later `PING`. Incomplete frames wait for more bytes.

## Tests

### Standalone Protocol & Queue Tests

Runs without Fcitx or BlueZ against the shared fixtures in [protocol/fixtures/README.md](../../protocol/fixtures/README.md):

```bash
cmake -S tests -B build/fcitx-reply-tests
cmake --build build/fcitx-reply-tests
ctest --test-dir build/fcitx-reply-tests --output-on-failure
```

The standalone CTest suite covers `EAGAIN`, partial writes, frame ordering, deadlines, fatal errors, zero writes, `EINTR`, queue/callback caps, framing, staging, v1 rejection, corruption-before-`PING`, unfocused rejection, timeouts, and invalid UTF-8.

### Full Addon Build & Integration Tests (Ubuntu / WSL)

The full addon build enables the 2 standalone tests plus 38 adapter integration tests using `dbus-run-session`, real `AF_UNIX` sockets via the public `Profile1` method, the real Fcitx event loop, and an in-memory `InputContext` (covering the 22 shared sessions, kernel `EAGAIN`/FIFO, focus switches, deadlines, queue limits, reconnect/disconnect/teardown, 96 KiB/256 KiB staged payloads, and hash mismatch). Disable tests with `-DBUILD_TESTING=OFF`.

```bash
sudo apt-get update
sudo apt-get install -y build-essential cmake pkg-config dbus-daemon libfcitx5core-dev libfcitx5utils-dev
cmake -S linux/btyport-fcitx -B build/fcitx-linux-build -DCMAKE_BUILD_TYPE=Debug -DBUILD_TESTING=ON
cmake --build build/fcitx-linux-build --parallel 2
ctest --test-dir build/fcitx-linux-build --output-on-failure
```

### Docker Verification

From the repository root:

```bash
docker build -f linux/btyport-fcitx/tests/Dockerfile -t btyport-fcitx-tests .
docker run --rm btyport-fcitx-tests
```

Adapter tests run against private D-Bus/BlueZ stubs and an in-memory frontend; they do not replace real desktop, BlueZ RFCOMM, and phone end-to-end verification.
