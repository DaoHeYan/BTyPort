# Protocol Fixtures

Shared golden TSV fixtures for Kotlin, C#, Python, and C++ SPP protocol conformance tests. Part of [BTyPort](../../README.md).

Tests must invoke each endpoint's production codec, session, and queue directly; do not reimplement the protocol in tests or regenerate expected bytes using the code under test. When changing the wire contract, update the specification first and review fixture diffs manually.

## Format & Fixture Inventory

UTF-8 TSV; `#` starts a comment line; `-` denotes empty bytes or an empty list; hex is uppercase; frame name lists are comma-separated. Row 1 defines column headers.

| File | Count | Contract |
| --- | --- | --- |
| `frames.tsv` | 37 | Name, frame kind, type byte, payload hex, full wire hex. Covers Windows/Linux/pre-baseline `WELCOME`, `KEY_ACTION`/`KEY_ACTION_RESULT`, retired v1 `TEXT`, staged frames, and semantically invalid payloads. Valid framing does not imply session acceptance. |
| `sessions.tsv` | 22 | Ordered input frames; separate expected UTF-8 hex injections, reply frame sequences, and `open`/`reject` state for Windows and Linux (`ibus`/`fcitx`/`receiver`). `welcome` resolves to the platform `WELCOME`. |
| `receipts.tsv` | 5 | Android outbox incoming frame sequences and expected staged receipt state (`pending`/`true`/`false`). `PONG`, mismatched IDs, and truncated results must not confirm a transaction. |
| `wire-errors.tsv` | 5 | Corrupted or truncated wire bytes. IBus/Fcitx `reject` must close the connection without replying to a subsequent `PING`; `pending` waits for more bytes. Bounded streams on Android/Helper throw corruption or EOF errors. |

Key invariants:
- Fixed staged ID `0x89ABCDEF` verifies Kotlin signed `Int` vs unsigned wire encoding.
- `中🙂文\nZ` splits its two chunks mid-emoji UTF-8 bytes; injection occurs only after `TEXT_COMMIT` matches total length, offset, and FNV-1a 64-bit hash. Text ACKs mean only that the injection API accepted the text, not that the target editor saved it.
- Platform TAB policy: Windows rejects `TAB`; Linux (`ibus`/`fcitx`) and Android Receiver accept `TAB`. Both expectations are encoded in `sessions.tsv`.

## Running Tests

From the repository root:

```powershell
# Android + Receiver (Kotlin)
.\gradlew.bat :app:testDebugUnitTest :receiver:testDebugUnitTest --no-daemon --offline

# Windows Helper (C#, uses injection stubs)
dotnet run --project Helper.Tests/BTyPortHelper.Tests.csproj --no-restore

# IBus portable tests (Python, no GI/GLib required)
python -X utf8 -m unittest discover -s linux/btyport-ibus -p 'test_*.py'
```

Linux native integration and standalone C++ tests:

```bash
# IBus native GLib / private D-Bus / AF_UNIX socket tests
dbus-run-session -- python3 linux/btyport-ibus/integration_glib_test.py

# Fcitx standalone protocol & reply queue CTest (no Fcitx/BlueZ required)
cmake -S linux/btyport-fcitx/tests -B build/fcitx-reply-tests
cmake --build build/fcitx-reply-tests
ctest --test-dir build/fcitx-reply-tests --output-on-failure
```

## CI & Endpoint Coverage

Changes to `protocol/fixtures/` trigger [android-ci.yml](../../.github/workflows/android-ci.yml), [helper-ci.yml](../../.github/workflows/helper-ci.yml), and [linux-ci.yml](../../.github/workflows/linux-ci.yml). Linux CI runs IBus portable/GLib integration tests and the full Fcitx addon build/CTest on Ubuntu 24.04. See [text-delivery-boundary.md](../../docs/text-delivery-boundary.md) for the normative contract.

| Endpoint | Covered Production Path | Not Covered by Fixtures/CI |
| --- | --- | --- |
| Android | Framing, fragmented reads, `WELCOME` negotiation, staged sender, outbox receipts | Real Bluetooth sockets / cross-device interop |
| Android Receiver | Framing, 37-frame round-trip, `WELCOME` (`0x00A1`), 22 sessions (`linux_*`), reject with `result_failure` keeping connection, wire errors | Real RFCOMM / `commitText` / phone interop |
| Windows Helper | Sync/async framing, fragmented reads, `SppSession`, staged receiver, injection and reply order | Real IME / editor / Bluetooth matrix |
| IBus | Buffered framing, 22 portable sessions, GLib callback teardown, `EAGAIN`/partial write/deadline, 7 native GLib/socket suites | Real IBus `commit_text` / desktop frontend / BlueZ RFCOMM / phone interop |
| Fcitx | `SppProtocol` framing/v1/staged dispatch, 37 frames / 22 sessions / 5 wire errors, `SppReplyQueue`, full addon build + 38 adapter integration tests (incl. 96 KiB/256 KiB payloads) | Real BlueZ RFCOMM / phone / desktop frontend injection |

## Current Baseline Summary

v1 `TEXT` (`0x01`) and `HID_WATCH`/`HID_WATCH_RESULT` (`0x0D`/`0x0E`) are retired (v1 `TEXT` closes the connection on all endpoints; `0x0D`/`0x0E` are not reused). `KEY_ACTION`/`KEY_ACTION_RESULT` (`0x0F`/`0x10`) use capability bit 11 (`editKeys`, `0x0800`), and `fineScroll` (bit 12, `0x1000`) independently gates `TouchPacket` state 7 (preventing legacy fallback conflicts). On UIPI `ERROR_ACCESS_DENIED (5)`, Windows Helper sends a one-way `CONTROL` (`0x03`) UTF-8 notification `"pointer_fallback:hid"` (400 ms throttle) so the phone temporarily routes pointer input via kernel `HID_MOUSE`. Baseline `WELCOME` capabilities are `welcome_windows = 0x19EF`, `welcome_linux = 0x0021`, and Android Receiver `0x00A1` (Linux + bit 7).
