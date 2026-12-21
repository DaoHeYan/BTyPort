# BTyPort Helper (Windows)

Windows Bluetooth SPP (RFCOMM) companion for [BTyPort](../README.md), receiving framed input from the Android sender (`app/.../spp`):

- **TEXT** (`TEXT_BEGIN` / `TEXT_CHUNK` / `TEXT_COMMIT`) → `SendInput` `KEYEVENTF_UNICODE` injection (does not touch the clipboard)
- **TOUCH** → Win32 `InjectTouchInput`
- **PING** → immediate `PONG` from the reader thread without waiting behind queued input
- **HELLO** → replies with `WELCOME` and the capability bitmask
- **CONTROL** → media key injection and `pointer_fallback:hid` signaling when UIPI blocks injection
- **KEY_ACTION** → `SendInput` `VK_BACK` / `VK_RETURN` in the same FIFO queue as text

## Requirements

- Windows 10 2004 (build 19041) or newer, x64
- .NET 8 SDK (development builds only; installer and portable zip bundle the runtime)
- An already-paired Classic Bluetooth Android device (pair in Windows Settings first)

## Install & Uninstall

- **Installer**: Run `BTyPortHelper-1.0.0-win-x64-setup.exe`. Installs per-user to `%LOCALAPPDATA%\Programs\BTyPort Helper` (no administrator elevation required), creates a Start Menu shortcut, optional Desktop shortcut, and a default sign-in autostart shortcut. The app runs in the system tray. A `Local\` mutex enforces a single running instance per user session.
- **Portable**: Extract `BTyPortHelper-1.0.0-win-x64-portable.zip` and run `BTyPortHelper.exe`.
- **Updating**: Exit the helper from the system tray first, then run the installer again to update in place.
- **Uninstall**: Use Windows **Installed apps**. `%APPDATA%\BTyPort` (trusted devices and logs) is preserved, and only autostart entries pointing to this install path are removed. Removing a previously created elevated scheduled task may trigger a UAC prompt; if cancelled, remove the task manually.
- Local artifacts are currently **not code-signed**.

## Build & Run

```pwsh
cd Helper
dotnet build
dotnet run
```

Publish a single self-contained executable:

```pwsh
dotnet publish -c Release
# Output: bin\Release\net8.0-windows10.0.19041.0\win-x64\publish\BTyPortHelper.exe
```

## Packaging

Requires .NET 8 SDK and [Inno Setup 6.7.3 or newer](https://jrsoftware.org/isdl.php). Run from the repository root:

```pwsh
./Helper/build-package.ps1
# Custom ISCC location:
./Helper/build-package.ps1 -IsccPath 'C:\Tools\Inno Setup\ISCC.exe'
# Offline packaging when packages are already restored:
./Helper/build-package.ps1 -NoRestore
```

The script runs regression tests, publishes the self-contained EXE, compiles the installer, builds the portable ZIP, and writes artifacts plus `SHA256SUMS.txt` under `Helper/dist/` using the `Version` in `BTyPortHelper.csproj`.

## Regression & Package Tests

```pwsh
dotnet run --project Helper.Tests/BTyPortHelper.Tests.csproj -c Release
```

`Helper.Tests` links the real session, framing, and stream code with stubbed OS injection and logging drivers (no real keystrokes are sent).

Package lifecycle verification (run under a clean user account with no existing install and Helper exited; refuses to run if EXE/uninstall records exist with a missing registry entry):

```pwsh
./Helper/installer/Test-Package.Preflight.Tests.ps1
./Helper/installer/Test-Package.ps1 -InstallerPath ./Helper/dist/BTyPortHelper-1.0.0-win-x64-setup.exe
```

The preflight script only checks rejection conditions without installing or writing to the registry. `Test-Package.ps1` installs twice into an isolated directory under `Helper/obj/` and uninstalls without enabling Bluetooth or creating shortcuts, verifying EXE hashes, per-user uninstall registry entries, preserved trust data, and install logs.

## Autostart & UIPI Notes

- **Do not run as a Windows Service** — services run in Session 0, where `InjectTouchInput` fails.
- Enabling autostart in the tray main window creates a logon-triggered Task Scheduler entry running at standard user integrity (one UAC prompt may appear when creating or removing the task). If creation fails or UAC is cancelled, it falls back to a shortcut in the current user's Startup folder.
- Standard desktop apps do not require elevating Helper. If a target window runs as Administrator, Windows **UIPI** blocks injection from lower-integrity processes; Helper sends `pointer_fallback:hid` on `CONTROL` so the sender can keep pointer input on HID, or you can run Helper at matching integrity.
- During text injection, `ImmPreeditGuard` temporarily disables and restores the foreground window's IMM32 composition state without switching the system keyboard layout.
- Stream writes enforce a 5-second timeout so a stalled peer cannot hang teardown, and Bluetooth listener restarts coalesce with the running session cleanup.
- Touch injection suppresses mouse hover and can behave inconsistently in legacy GDI apps. Text injection uses `SendInput` `KEYEVENTF_UNICODE` without modifying the clipboard; a commented clipboard + `Ctrl+V` fallback exists at the bottom of `TextInjector.cs`.

## Protocol Reference

| Frame Type | Direction | Android Sender | Helper Behavior |
|---|---|---|---|
| `0x01` TEXT | Phone → Helper | Retired; no longer sent | Disconnects on receipt (use `TEXT_BEGIN` / `CHUNK` / `COMMIT`) |
| `0x02` TOUCH | Phone → Helper | `SppController.sendTouch` | `InjectTouchInput` |
| `0x03` CONTROL | Bidirectional | `media_key:<key>` (`SppProtocol.mediaKeyControlPayload`) | Injects media key; replies `pointer_fallback:hid` when UIPI blocks injection |
| `0x05` PING | Bidirectional | Heartbeat | Reader replies `PONG` immediately without queueing behind input |
| `0x06` PONG | Bidirectional | Heartbeat reply | Ignored |
| `0x07` HELLO | Phone → Helper | Sent immediately on connect (`SppProtocol.helloPayload`) | Parsed; replies with `WELCOME` |
| `0x08` WELCOME | Helper → Phone | `SppProtocol.parseWelcome`; stops auto-reconnect on mismatch | Advertises capability bitmask and max receive size |
| `0x09` TEXT_BEGIN | Phone → Helper | Starts text transaction | Declares total length and hash |
| `0x0A` TEXT_CHUNK | Phone → Helper | Sends text chunk | Buffers and validates offset |
| `0x0B` TEXT_COMMIT | Phone → Helper | Requests commit | Injects once complete and hash-verified |
| `0x0C` TEXT_RESULT | Helper → Phone | Acknowledges ID | Sent after injection call finishes |
| `0x0F` KEY_ACTION | Phone → Helper | IME Backspace / Enter (when peer advertises bit 11) | Same FIFO queue as text; injects `VK_BACK` / `VK_RETURN` via `SendInput` |
| `0x10` KEY_ACTION_RESULT | Helper → Phone | Acknowledges ID | Sent after injection call finishes |

`HELLO` carries no client flags (`[major=1, minor=0, nameLength, name]`). `WELCOME` advertises capability vector `0x19EF` / `0x19E7`:
- **bit 5**: staged text (`TEXT_BEGIN` / `TEXT_CHUNK` / `TEXT_COMMIT`)
- **bit 6**: heartbeat replies during staged injection
- **bit 11**: `editKeys` (`KEY_ACTION` / `KEY_ACTION_RESULT`)
- **bit 12**: `fineScroll` (high-resolution scrolling)

The reader loop is decoupled from the bounded FIFO injection worker. See [text delivery confirmation boundary](../docs/text-delivery-boundary.md) for framing, rejection, and acknowledgment semantics.

## Frame Format

```text
+--------+--------+--------+--------+----------+----------+
| 0xAA   |  Type  |    Length       | Payload  | Checksum |
| 1 byte | 1 byte | 2B big-endian   | N bytes  | XOR(B)   |
+--------+--------+--------+--------+----------+----------+
```

## Known Limitations

- Windows-only (Touch Injection API is Windows-specific).
- Reconnections from the same phone wait for prior worker cleanup, but sessions from different phones have no global input arbitration; use one connected phone at a time.
- Text uses global `SendInput` without pinning output to a specific window or a product-level focus guard; switching windows mid-injection can change the target.
- No fallback for the legacy plain-text + `\n` protocol. Only `0xAA`-framed packets are accepted; non-`0xAA` peers stall waiting for magic bytes and are disconnected by the ~11-second heartbeat watchdog.

## Troubleshooting

- **`InjectTouchInput` fails with error `5` / `0x5`**: Check integrity level mismatch (UIPI) and whether the current session allows injection (RDP, secure desktop, or elevated windows may restrict it).
- **No response after connecting**: Confirm `SppController.connect(device)` succeeded on Android (filter Logcat for `SppController`) and verify firewall / antivirus rules do not block either side.
- **Specific app ignores text injection**: Verify the app accepts Unicode keyboard events (Notepad, browsers, Office, and IDEs normally do). For apps with custom or anti-cheat input handlers, see the commented clipboard + `Ctrl+V` fallback in `TextInjector.cs`.
