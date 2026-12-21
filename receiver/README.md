# BTyPort Android Receiver

Standalone Android application module (`InputMethodService` + Bluetooth Classic SPP server) for [BTyPort](../README.md) that receives UTF-8 text over Bluetooth and commits it into the currently focused input field.

## Requirements

- Android 7.0 (API 24) or newer (legacy Bluetooth permissions on Android 7–11; runtime `BLUETOOTH_CONNECT` on Android 12+)
- No native `.so` libraries — one APK runs on 32-bit ARM, 64-bit ARM, and x86 devices
- Device firmware must allow both Bluetooth Classic RFCOMM/SPP and third-party IMEs (some Android TV vendors restrict one of these; Android 7 TV hardware requires field testing)

## Build

```powershell
.\gradlew.bat :receiver:testDebugUnitTest :receiver:lintDebug :receiver:assembleDebug :receiver:assembleRelease
```

Debug APK output:

```text
receiver/build/outputs/apk/debug/receiver-debug.apk
```

Install the debug build with:

```powershell
adb install -r receiver/build/outputs/apk/debug/receiver-debug.apk
```

`assembleRelease` produces `receiver-release-unsigned.apk`. Sign release builds with a production keystore stored outside the repository (existing `.gitignore` rules block keystore and signing property files placed in the project root). Do not use a debug signature as a release upgrade path.

## Setup

1. Pair the devices in Android system Bluetooth settings.
2. Open **BTyPort Receiver** and grant Nearby Devices permission. Notification permission is optional (shows status and a Stop action).
3. Tap **Manage allowed devices**, select the bonded devices allowed to type, and save. The allowlist is empty by default and never auto-trusts paired devices on upgrade; unchecking a device revokes input permission for its active connection.
4. Tap **Open keyboard settings** and enable the BTyPort receiver keyboard.
5. Tap **Choose BTyPort receiver keyboard** and set it as the active IME.
6. The SPP listener starts automatically once setup completes (no manual Start tap required). After the sender finishes its HID connection, it establishes the SPP link.
7. Optionally tap **Focus test input box** at the bottom of the app. A status bar above the field shows the connected device name, and incoming SPP text appears directly in the box.

Android does not allow silent activation of third-party IMEs, so steps 4–5 always use system UI. The receiver IME has no soft keys and renders only a 48dp connection status bar; to switch back, open the app and tap **Switch back to other keyboard**.

- **Switching IME away**: Stops the SPP listener; switching back to BTyPort resumes it so the sender does not assume text is still deliverable.
- **Persistent Stop**: Tapping **Stop** in the notification persists across field switches, app restarts, and process recreation. Open the app and tap **Start receiving** to resume.
- **Auto-resume**: When not explicitly stopped, the listener resumes after process death, Bluetooth re-enable, or device re-pairing as long as at least one bonded device exists and BTyPort is the active IME.
- Text is never persisted or replayed across input fields.

## Protocol & Delivery Semantics

Only the latest protocol baseline is supported. See [text delivery confirmation boundary](../docs/text-delivery-boundary.md) for the full contract.

- **Transport & access control**: Secure RFCOMM with the standard SPP UUID. Only MAC addresses that are both in the Receiver allowlist and currently bonded in Android are accepted. Only one session is active at a time; a new authorized connection immediately replaces the old one.
- **Capabilities & limits**: `WELCOME` advertises `caps = 0x00A1` (text, staged text, explicit rejection) with a 16 KiB max receive frame size. Touch, media control, and retired HID watch features are not advertised.
- **Staged text**: Uses `TEXT_BEGIN` / `TEXT_CHUNK` / `TEXT_COMMIT` with total length, offset, and FNV-1a 64 verification. Single-message staged limit is **256 KiB**. `TEXT_BEGIN` binds to the active IME and input field; switching fields mid-transfer rejects the transaction.
- **Timeouts**:
  - **15 s staged timeout** from `TEXT_BEGIN` or the last `TEXT_CHUNK` (`PING` does not extend it; expired `CHUNK` / `COMMIT` disconnects without injecting).
  - **16 s established idle timeout** for inactive sessions.
- **Chunked commit**: Commits text to `InputConnection.commitText()` in **32 KiB** chunks to avoid `oneway` Binder buffer overflow. Commit wait scales with payload length (~5 s at 256 KiB).
- **`TEXT_RESULT` status semantics**:
  - **Status `0`**: Accepted by `commitText`.
  - **Status `1`**: Definite non-delivery (no active text field, screen off/locked, password field, newline in a single-line field, or pre-commit timeout). The connection stays open for subsequent fields.
  - Connection closes only when `commitText` has already started with an indeterminate outcome, or on protocol/framing errors.
- **Fields & rejected frames**: Incognito fields (`IME_FLAG_NO_PERSONALIZED_LEARNING`) are accepted; only password fields are rejected. `TAB` is accepted. `CONTROL`, `TOUCH`, and other unsupported frames are safely ignored. Retired v1 `TEXT` and `HID_WATCH` (`0x0D` / `0x0E`) frames close the connection.
- **`KEY_ACTION` status**: `KEY_ACTION` / `KEY_ACTION_RESULT` (`0x0F` / `0x10`) and `InputMethodService` edit-key dispatch are implemented and unit-tested, but **bit 11 (`editKeys`) is not advertised yet** in `WELCOME` pending dual-device field validation. Until then, IME Enter/Backspace remain on Bluetooth HID while IME text uses SPP.
- **Fixtures**: Shared `protocol/fixtures` are verified by `ProtocolFixtureTest` (matches `linux_*` results; `WELCOME` additionally sets bit 7).

## Verification Scope

JVM protocol, sanitizer, and timing tests, Android Lint, and debug/release builds are automated via the Gradle command above. Bluetooth Classic server behavior, HID + SPP coexistence, and status-bar `InputMethodService.commitText()` still require testing on two physical Android devices; passing JVM tests or emulator runs does not substitute for device verification.
