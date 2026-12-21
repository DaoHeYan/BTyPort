# BTyPort SPP 收訊（Python / GLib 版）。
#
# 直接在本進程用 GLib 主迴圈：註冊 BlueZ Profile1（RFCOMM, UUID 1101），收手機端
# 送來的文字 frame，解出文字後丟給 on_text callback。與 helper-linux 的 protocol::frame、
# 以及 Fcitx5 版的 BTyPortSpp 線格式完全一致。
#
# 線格式：[Magic 0xAA][Type 1B][Length 2B big-endian][Payload N][Checksum 1B = payload XOR]
import os
from collections import deque
import math
import struct
import time
import unicodedata

import gi

gi.require_version("Gio", "2.0")
gi.require_version("GLib", "2.0")
from gi.repository import Gio, GLib  # noqa: E402

SPP_UUID = "00001101-0000-1000-8000-00805f9b34fb"
PROFILE_PATH = "/org/btyport/ibus"

MAGIC = 0xAA
MAX_PAYLOAD = 16 * 1024

T_TEXT = 0x01
T_PING = 0x05
T_PONG = 0x06
T_HELLO = 0x07
T_WELCOME = 0x08
T_TEXT_BEGIN = 0x09
T_TEXT_CHUNK = 0x0A
T_TEXT_COMMIT = 0x0B
T_TEXT_RESULT = 0x0C
T_KEY_ACTION = 0x0F
T_KEY_ACTION_RESULT = 0x10
KEY_ACTION_BACKSPACE = 1
KEY_ACTION_ENTER = 2
MAX_KEY_ACTION_COUNT = 1024
CAP_DEFAULT = 0x0021
CAP_EDIT_KEYS = 0x0800
MAX_HELLO_NAME_BYTES = 64
MAX_STAGED_TEXT = 256 * 1024
MAX_REPLY_BYTES = 64 * 1024
REPLY_DEADLINE_SECONDS = 1.0
MAX_WRITES_PER_CALLBACK = 64
RETRY_INITIAL_MS = 250
RETRY_MAX_MS = 4000
MAX_RETRY_ATTEMPTS = 12


class _ReplyQueue:
    """Ordered nonblocking output; each frame keeps its original enqueue deadline."""

    def __init__(self):
        self.frames = deque()
        self.pending_bytes = 0

    @property
    def deadline(self):
        return self.frames[0][2] if self.frames else None

    def append(self, data, now):
        if not data or self.pending_bytes + len(data) > MAX_REPLY_BYTES:
            raise BufferError("SPP reply queue limit exceeded")
        self.frames.append([data, 0, now + REPLY_DEADLINE_SECONDS])
        self.pending_bytes += len(data)

    def flush(self, write, now):
        # No wait or busy retry. Even repeated EINTR / short writes yield to the IME loop.
        for _ in range(MAX_WRITES_PER_CALLBACK):
            if not self.frames:
                return
            data, offset, deadline = self.frames[0]
            if now() >= deadline:
                raise TimeoutError("SPP reply write deadline exceeded")
            try:
                sent = write(memoryview(data)[offset:])
            except (BlockingIOError, InterruptedError):
                return
            if not 0 < sent <= len(data) - offset:
                raise OSError("SPP reply write made no progress")
            self.frames[0][1] += sent
            self.pending_bytes -= sent
            if self.frames[0][1] == len(data):
                self.frames.popleft()


class _StagedText:
    def __init__(self):
        self.id = None
        self.length = 0
        self.hash = 0
        self.data = bytearray()
        self.deadline = 0.0

    def expire(self):
        if self.id is not None and time.monotonic() >= self.deadline:
            self.id = None
            self.data.clear()

    def begin(self, payload):
        if len(payload) != 16 or self.id is not None:
            raise ValueError("invalid TEXT_BEGIN")
        self.id, self.length, self.hash = struct.unpack(">IIQ", payload)
        if not 0 < self.length <= MAX_STAGED_TEXT:
            raise ValueError("invalid staged text length")
        self.data = bytearray()
        self.deadline = time.monotonic() + 15

    def chunk(self, payload):
        if len(payload) <= 8 or self.id is None:
            raise ValueError("invalid TEXT_CHUNK")
        id_, offset = struct.unpack(">II", payload[:8])
        if id_ != self.id or offset != len(self.data) or len(self.data) + len(payload) - 8 > self.length:
            raise ValueError("out-of-order or oversized TEXT_CHUNK")
        self.data.extend(payload[8:])
        self.deadline = time.monotonic() + 15

    def commit(self, payload):
        if len(payload) != 4 or self.id is None or struct.unpack(">I", payload)[0] != self.id or len(self.data) != self.length:
            raise ValueError("invalid TEXT_COMMIT")
        id_, data = self.id, bytes(self.data)
        self.id = None
        self.data.clear()
        digest = 14695981039346656037
        for byte in data:
            digest = ((digest ^ byte) * 1099511628211) & 0xffffffffffffffff
        if digest != self.hash:
            raise ValueError("staged text hash mismatch")
        return id_, data

# org.bluez.Profile1 介面（BlueZ 連線進來時呼叫 NewConnection 把 RFCOMM fd 交給我們）。
_PROFILE_XML = """
<node>
  <interface name='org.bluez.Profile1'>
    <method name='Release'/>
    <method name='NewConnection'>
      <arg type='o' name='device' direction='in'/>
      <arg type='h' name='fd' direction='in'/>
      <arg type='a{sv}' name='fd_properties' direction='in'/>
    </method>
    <method name='RequestDisconnection'>
      <arg type='o' name='device' direction='in'/>
    </method>
  </interface>
</node>
"""


_RETRYABLE_DBUS_ERRORS = frozenset({
    "org.freedesktop.DBus.Error.NoReply",
    "org.freedesktop.DBus.Error.ServiceUnknown",
    "org.freedesktop.DBus.Error.Timeout",
    "org.bluez.Error.Failed",
})


def _dbus_error_name(err):
    getter = getattr(err, "get_dbus_name", None)
    if callable(getter):
        name = getter()
        if name:
            return name
    dbus_err = getattr(Gio, "DBusError", None)
    if dbus_err is not None:
        remote_getter = getattr(dbus_err, "get_remote_error", None)
        if callable(remote_getter):
            name = remote_getter(err)
            if name:
                return name
    return ""


def _xor_checksum(data: bytes) -> int:
    c = 0
    for b in data:
        c ^= b
    return c


def _build_frame(ftype: int, payload: bytes) -> bytes:
    n = len(payload)
    return bytes([MAGIC, ftype, (n >> 8) & 0xFF, n & 0xFF]) + payload + bytes([_xor_checksum(payload)])


class _FrameError(ValueError):
    """A malformed frame invalidates the session's ordered text receipts."""


class _Conn:
    """一條 RFCOMM 連線：累積緩衝 + 解 frame。"""

    def __init__(self, fd: int, device: str = ""):
        self.fd = fd
        self.device = device
        self.buf = bytearray()
        self.source_id = None  # GLib fd watch id；存著才能在主動關閉時精準移除
        self.write_source_id = None
        self.write_timeout_id = None
        self.replies = _ReplyQueue()
        self.staged = _StagedText()
        self.handshake_complete = False

    def take_frames(self):
        """從緩衝取出所有完整 frame，回傳 [(type, payload), ...]。"""
        # 用 pos 游標走緩衝，迴圈結束才一次性 del 已消化的前段，避免每顆 frame 都
        # del self.buf[:n] 造成 O(n²)（大量 frame 或逐 byte 重新同步時特別明顯）。
        out = []
        buf = self.buf
        pos = 0
        n = len(buf)
        while True:
            # 1. 對齊 magic（吃掉 frame 間雜訊；舊版 Android/Helper 曾在尾端多送一顆 0x00）
            while pos < n and buf[pos] != MAGIC:
                pos += 1
            if n - pos < 4:
                break
            length = (buf[pos + 2] << 8) | buf[pos + 3]
            if length > MAX_PAYLOAD:
                raise _FrameError("frame payload exceeds limit")
            total = 4 + length + 1
            if n - pos < total:
                break  # frame 還沒收完
            payload = bytes(buf[pos + 4 : pos + 4 + length])
            if _xor_checksum(payload) != buf[pos + 4 + length]:
                raise _FrameError("frame checksum mismatch")
            ftype = buf[pos + 1]
            pos += total
            out.append((ftype, payload))
        if pos:
            del buf[:pos]
        return out


class SppReceiver:
    """註冊 SPP profile、收文字，呼叫 on_text(str)。失敗時靜默退場、不拋出。"""

    def __init__(self, on_text, on_edit_key=None, capabilities=CAP_DEFAULT):
        self._on_text = on_text
        self._on_edit_key = on_edit_key
        self._capabilities = capabilities
        self._bus = None
        self._reg_id = 0
        self._watch_id = 0  # Gio.bus_watch_name id
        self._conns = {}  # fd -> _Conn
        self._profile_registered = False
        self._bluez_present = False
        self._retry_source_id = None
        self._retry_delay_ms = RETRY_INITIAL_MS
        self._retry_attempts = 0
        self._register_cancellable = None

    def start(self):
        try:
            self._bus = Gio.bus_get_sync(Gio.BusType.SYSTEM, None)
            node = Gio.DBusNodeInfo.new_for_xml(_PROFILE_XML)
            self._reg_id = self._bus.register_object(
                PROFILE_PATH, node.interfaces[0], self._on_method_call, None, None
            )
        except GLib.Error as e:
            print(f"[BTyPort] SPP 啟動失敗（停用直收）: {e}", flush=True)
            return False
        # 監看 org.bluez：appeared 在「目前已在」和「重啟後重新上線」都會觸發，所以連首次
        # 註冊都收進同一條路。一招解「IME 比 bluetoothd 早起」「bluetoothd 重啟遺忘註冊」。
        self._watch_id = Gio.bus_watch_name_on_connection(
            self._bus,
            "org.bluez",
            Gio.BusNameWatcherFlags.NONE,
            lambda *_: self._on_bluez_appeared(),
            lambda *_: self._on_bluez_vanished(),
        )
        return True

    def stop(self):
        self._bluez_present = False
        self._cancel_register()
        self._cancel_retry()
        for fd in list(self._conns):
            self._close(fd)
        if self._watch_id:
            Gio.bus_unwatch_name(self._watch_id)
            self._watch_id = 0
        if self._bus is not None and self._profile_registered:
            self._profile_registered = False
            try:
                self._bus.call(
                    "org.bluez",
                    "/org/bluez",
                    "org.bluez.ProfileManager1",
                    "UnregisterProfile",
                    GLib.Variant("(o)", (PROFILE_PATH,)),
                    None,
                    Gio.DBusCallFlags.NONE,
                    500,
                    None,
                    lambda *_: None,
                    None,
                )
            except GLib.Error:
                pass
            flush_sync = getattr(self._bus, "flush_sync", None)
            if callable(flush_sync):
                try:
                    flush_sync(None)
                except GLib.Error:
                    pass
        if self._bus is not None and self._reg_id:
            self._bus.unregister_object(self._reg_id)
            self._reg_id = 0

    def _on_bluez_appeared(self):
        self._bluez_present = True
        self._profile_registered = False
        self._cancel_register()
        self._cancel_retry()
        self._retry_delay_ms = RETRY_INITIAL_MS
        self._retry_attempts = 0
        self._register_profile()

    def _on_bluez_vanished(self):
        self._bluez_present = False
        self._profile_registered = False
        self._cancel_register()
        self._cancel_retry()
        print("[BTyPort] bluez 離線，等待重新上線重註冊", flush=True)

    def _cancel_register(self):
        if self._register_cancellable is not None:
            self._register_cancellable.cancel()
            self._register_cancellable = None

    def _cancel_retry(self):
        if self._retry_source_id is not None:
            GLib.source_remove(self._retry_source_id)
            self._retry_source_id = None

    def _schedule_register_retry(self):
        if not self._bluez_present or self._retry_attempts >= MAX_RETRY_ATTEMPTS:
            print("[BTyPort] SPP profile 重試註冊已達上限或 bluez 離線，停止重試", flush=True)
            return
        self._cancel_retry()
        self._retry_attempts += 1
        delay_ms = self._retry_delay_ms
        self._retry_delay_ms = min(self._retry_delay_ms * 2, RETRY_MAX_MS)
        self._retry_source_id = GLib.timeout_add(delay_ms, self._on_retry_register)

    def _on_retry_register(self):
        self._retry_source_id = None
        if self._bluez_present and not self._profile_registered:
            self._register_profile()
        return False

    def _register_profile(self):
        # 注意：放進 (osa{sv}) 的要是「原始 dict（值為 Variant）」，不要先包成 a{sv} Variant，
        # 否則 GLib 的 Python 綁定會把它當 dict 再 iterate 而出錯。
        opts = {
            "Name": GLib.Variant("s", "BTyPort IBus"),
            "Role": GLib.Variant("s", "server"),
            # RequireAuthentication=True：強制連線經過配對認證+加密，只有已 bond 的裝置能連，
            # 擋掉未配對/偽冒裝置直接開 channel 注入文字（收到的字串會直送焦點視窗）。
            # RequireAuthorization=True：bonded 仍不夠——任何「配對過」的裝置（朋友傳檔配過的
            # 手機等）都不該能注入文字（焦點是終端機時 \n 等於執行指令）。開啟後 BlueZ 對
            # 「未標記 Trusted」的裝置會透過桌面藍牙 agent 跳授權提示（可記住）；已 Trusted
            # 的裝置（正常從 PC 設定配對的就是）完全無感。等效 Windows Helper 的
            # AllowList + TrustPrompt，用 OS 內建機制達成。被拒時：bluetoothctl trust <MAC>。
            "RequireAuthorization": GLib.Variant("b", True),
            "RequireAuthentication": GLib.Variant("b", True),
        }
        # BlueZ can reply slowly; never suspend the input/socket event loop while registering.
        # Keep the original default timeout and name-appeared retry policy.
        self._cancel_register()
        cancellable = Gio.Cancellable()
        self._register_cancellable = cancellable
        self._bus.call(
            "org.bluez",
            "/org/bluez",
            "org.bluez.ProfileManager1",
            "RegisterProfile",
            GLib.Variant("(osa{sv})", (PROFILE_PATH, SPP_UUID, opts)),
            None,
            Gio.DBusCallFlags.NONE,
            -1,
            cancellable,
            self._on_profile_registered,
            cancellable,
        )

    def _on_profile_registered(self, bus, result, user_data):
        if self._register_cancellable is user_data:
            self._register_cancellable = None
        cancelled = (
            user_data is not None and getattr(user_data, "is_cancelled", lambda: False)()
        ) or not self._bluez_present
        try:
            bus.call_finish(result)
            if cancelled:
                return
            self._profile_registered = True
            self._retry_delay_ms = RETRY_INITIAL_MS
            self._retry_attempts = 0
            self._cancel_retry()
            print("[BTyPort] SPP profile 已註冊（UUID 1101），等手機連線", flush=True)
        except GLib.Error as e:
            if cancelled:
                return
            err_name = _dbus_error_name(e)
            if err_name == "org.bluez.Error.AlreadyExists":
                if self._profile_registered:
                    print("[BTyPort] profile 已存在（沿用）", flush=True)
                else:
                    print("[BTyPort] profile 尚被舊實例佔用（AlreadyExists），排程重試註冊", flush=True)
                    self._schedule_register_retry()
            elif err_name in _RETRYABLE_DBUS_ERRORS:
                print(f"[BTyPort] RegisterProfile 暫時性失敗，排程重試 ({err_name}): {e}", flush=True)
                self._schedule_register_retry()
            else:
                print(f"[BTyPort] RegisterProfile 失敗（等下次上線重試）: {err_name or e}", flush=True)

    # --- BlueZ Profile1 方法 ---
    def _on_method_call(self, conn, sender, path, iface, method, params, invocation):
        if method == "NewConnection":
            device, fd_index, _props = params.unpack()
            fd_list = invocation.get_message().get_unix_fd_list()
            # get() duplicates the descriptor while Gio's message still owns the original.
            # Take ownership now so _close really disconnects, even if Gio retains the message.
            fds = fd_list.steal_fds() if fd_list is not None else []
            fd = fds[fd_index] if 0 <= fd_index < len(fds) else -1
            for index, unused in enumerate(fds):
                if index != fd_index:
                    os.close(unused)
            invocation.return_value(None)
            if fd >= 0:
                self._add_conn(fd, device)
        elif method == "RequestDisconnection":
            (device,) = params.unpack()
            invocation.return_value(None)
            # 僅關閉與 device 相符的連線，避免舊裝置斷線通知誤砍已取代它的新連線。
            for fd, conn_obj in list(self._conns.items()):
                if conn_obj.device == device:
                    self._close(fd)
        elif method == "Release":
            self._profile_registered = False
            invocation.return_value(None)
        else:
            invocation.return_value(None)

    def _add_conn(self, fd: int, device: str = ""):
        # 單連線設計：新連線一律頂掉所有既有連線。否則手機 BT 斷線重連、舊 RFCOMM fd
        # 還沒 EOF（半開）時，兩條 conn 並存 → HELLO 各回一次 WELCOME、TEXT 被 commit
        # 兩次（重複注入）。先全關再加新的，也縮小同時被多裝置連入的攻擊面。
        for old_fd in list(self._conns):
            print(f"[BTyPort] 新連線進入，關閉既有連線 (fd={old_fd})", flush=True)
            self._close(old_fd)
        try:
            os.set_blocking(fd, False)
        except OSError as exc:
            print(f"[BTyPort] 無法設定 nonblocking fd，拒絕連線: {exc}", flush=True)
            try:
                os.close(fd)
            except OSError:
                pass
            return
        conn = _Conn(fd, device=device)
        self._conns[fd] = conn
        try:
            conn.source_id = GLib.unix_fd_add_full(
                GLib.PRIORITY_DEFAULT,
                fd,
                GLib.IOCondition.IN | GLib.IOCondition.HUP | GLib.IOCondition.ERR,
                lambda ready_fd, condition: self._on_readable(ready_fd, condition, conn),
            )
        except Exception as exc:
            print(f"[BTyPort] 無法註冊 RFCOMM fd watch，拒絕連線 (fd={fd}): {exc}", flush=True)
            self._conns.pop(fd, None)
            try:
                os.close(fd)
            except OSError:
                pass
            return
        print(f"[BTyPort] 手機已連線 (fd={fd})", flush=True)

    def _on_readable(self, fd, condition, expected=None):
        c = self._conns.get(fd)
        if c is None or (expected is not None and c is not expected):
            return False
        if condition & (GLib.IOCondition.HUP | GLib.IOCondition.ERR | GLib.IOCondition.NVAL):
            if (condition & GLib.IOCondition.IN) and not (condition & GLib.IOCondition.NVAL):
                while True:
                    if not self._read_once_and_dispatch(fd, c, close_on_eof=False, stop_on_error=True):
                        break
                    if self._conns.get(fd) is not c:
                        return True
            if self._conns.get(fd) is c:
                self._close(fd)
            return True
        # 關閉一律走 _close（內部 source_remove 精準移除 watch），callback 自身回 True——
        # source 已在 _close 移除，回 True 不會被重排；不再靠「return False」移除，避免主動
        # 關閉路徑（RequestDisconnection）沒有移除手段。
        self._read_once_and_dispatch(fd, c, close_on_eof=True, stop_on_error=False)
        return True

    def _read_once_and_dispatch(self, fd, c, close_on_eof=True, stop_on_error=False):
        try:
            # Parse each bounded read before collecting more input. Complete staged
            # chunks must not accumulate against the incomplete-frame buffer limit.
            # The readable watch will dispatch remaining bytes on the next turn.
            data = os.read(fd, 4096)
            if not data:  # EOF
                if close_on_eof:
                    self._close(fd)
                return False
            c.buf.extend(data)
            if len(c.buf) > MAX_PAYLOAD * 4:
                print("[BTyPort] 緩衝過大，斷線", flush=True)
                self._close(fd)
                return False
        except InterruptedError:
            return stop_on_error
        except BlockingIOError:
            return False
        except OSError:
            if not stop_on_error:
                self._close(fd)
            return False

        try:
            frames = c.take_frames()
        except _FrameError as exc:
            # Close before dispatching anything from a damaged batch.
            print(f"[BTyPort] 封包損壞，關閉連線: {exc}", flush=True)
            self._close(fd)
            return False
        for ftype, payload in frames:
            if not self._dispatch(fd, ftype, payload):
                return False
        return True

    def _dispatch(self, fd, ftype, payload):
        c = self._conns.get(fd)
        if c is None:
            return False
        if not c.handshake_complete:
            if ftype == T_HELLO:
                try:
                    _parse_hello(payload)
                except Exception as exc:
                    print(f"[BTyPort] HELLO 無效，關閉連線 (fd={fd}): {exc}", flush=True)
                    self._close(fd)
                    return False
                # WELCOME：caps=0x0021 宣告 text（bit 0）與 staged text（bit 5）；maxRecv=16384。
                # KEY_ACTION（0x0F）已實作並受單元測試驗證，但真實桌面環境尚未實測 delete_surrounding_text /
                # forward_key_event(keycode=0)，暫不宣告 editKeys（bit 11），維持手機端既有的 HID 路徑。
                welcome = struct.pack(">BBHH", 1, 0, self._capabilities, MAX_PAYLOAD)
                if not self._write(fd, _build_frame(T_WELCOME, welcome)):
                    return False
                c.handshake_complete = True
                print(f"[BTyPort] WELCOME 已排隊 (fd={fd})", flush=True)
                return True
            if ftype == T_PING:
                return self._write(fd, _build_frame(T_PONG, b""))
            print(f"[BTyPort] 握手完成前收到未授權封包 0x{ftype:02X}，關閉連線 (fd={fd})", flush=True)
            self._close(fd)
            return False

        c.staged.expire()
        if ftype == T_HELLO:
            print(f"[BTyPort] 重複收到 HELLO，關閉連線 (fd={fd})", flush=True)
            self._close(fd)
            return False
        elif ftype == T_PING:
            return self._write(fd, _build_frame(T_PONG, b""))
        elif ftype == T_TEXT:
            # v1 TEXT has no receipt and is below the protocol baseline.
            print(f"[BTyPort] 不再支援 v1 TEXT，關閉連線 (fd={fd})", flush=True)
            self._close(fd)
            return False
        elif ftype in (T_TEXT_BEGIN, T_TEXT_CHUNK, T_TEXT_COMMIT):
            try:
                if ftype == T_TEXT_BEGIN:
                    c.staged.begin(payload)
                elif ftype == T_TEXT_CHUNK:
                    c.staged.chunk(payload)
                else:
                    id_, data = c.staged.commit(payload)
                    requested = data.decode("utf-8", "strict")
                    text = _sanitize(requested)
                    if not text or text != requested or not self._on_text(text):
                        raise ValueError("staged TEXT rejected by input target")
                    return self._write(fd, _build_frame(T_TEXT_RESULT, struct.pack(">IB", id_, 0)))
            except Exception as exc:
                print(f"[BTyPort] staged 文字未確認，關閉連線: {exc}", flush=True)
                self._close(fd)
                return False
        elif ftype == T_KEY_ACTION:
            try:
                if not (self._capabilities & CAP_EDIT_KEYS):
                    raise ValueError("KEY_ACTION requires negotiated editKeys")
                if c.staged.id is not None or len(payload) != 7:
                    raise ValueError("invalid or interleaved KEY_ACTION")
                id_, action, count = struct.unpack(">IBH", payload)
                if id_ == 0 or action not in (KEY_ACTION_BACKSPACE, KEY_ACTION_ENTER) or not 1 <= count <= MAX_KEY_ACTION_COUNT:
                    raise ValueError("invalid KEY_ACTION fields")
                if self._on_edit_key is None or not self._on_edit_key(action, count):
                    raise ValueError("KEY_ACTION rejected by input target")
                return self._write(fd, _build_frame(T_KEY_ACTION_RESULT, struct.pack(">IB", id_, 0)))
            except Exception as exc:
                print(f"[BTyPort] KEY_ACTION 未確認，關閉連線: {exc}", flush=True)
                self._close(fd)
                return False
        # TOUCH / 其餘：滑鼠走 HID，一律忽略。
        return True

    def _write(self, fd, data: bytes):
        c = self._conns.get(fd)
        if c is None:
            return False
        try:
            c.replies.append(data, time.monotonic())
        except BufferError as exc:
            self._fail_write(c, exc)
            return False
        return self._drain_write(c)

    def _drain_write(self, c):
        try:
            c.replies.flush(lambda data: os.write(c.fd, data), time.monotonic)
            self._sync_write_sources(c)
        except Exception as exc:
            # A failed GLib watch/timer registration is also a failed delivery path.
            self._fail_write(c, exc)
            return False
        return True

    def _sync_write_sources(self, c):
        if c.replies.deadline is None:
            for field in ("write_source_id", "write_timeout_id"):
                source = getattr(c, field)
                if source is not None:
                    GLib.source_remove(source)
                    setattr(c, field, None)
            return
        if c.write_source_id is None:
            c.write_source_id = GLib.unix_fd_add_full(
                GLib.PRIORITY_DEFAULT, c.fd,
                GLib.IOCondition.OUT | GLib.IOCondition.HUP | GLib.IOCondition.ERR | GLib.IOCondition.NVAL,
                lambda fd, condition: self._on_writable(c, condition),
            )
        if c.write_timeout_id is None:
            remaining_ms = max(1, math.ceil((c.replies.deadline - time.monotonic()) * 1000))
            c.write_timeout_id = GLib.timeout_add(remaining_ms, lambda: self._on_write_timeout(c))

    def _on_writable(self, c, condition):
        # Compare the connection object as well as fd: a removed source must not touch a reused fd.
        if self._conns.get(c.fd) is not c:
            return False
        if condition & (GLib.IOCondition.HUP | GLib.IOCondition.ERR | GLib.IOCondition.NVAL):
            self._fail_write(c, OSError("SPP reply fd closed"))
        else:
            self._drain_write(c)
        return True  # removal is owned by _close / _sync_write_sources

    def _on_write_timeout(self, c):
        if self._conns.get(c.fd) is not c:
            return False
        c.write_timeout_id = None  # this one-shot callback owns its source removal
        if c.replies.deadline is not None and time.monotonic() >= c.replies.deadline:
            self._fail_write(c, TimeoutError("SPP reply write deadline exceeded"))
        else:
            try:
                self._sync_write_sources(c)
            except Exception as exc:
                self._fail_write(c, exc)
        return False

    def _fail_write(self, c, exc):
        print(f"[BTyPort] 回覆未完整送出，關閉連線 (fd={c.fd}): {exc}", flush=True)
        self._close(c.fd)

    def _close(self, fd):
        c = self._conns.pop(fd, None)
        if c is None:
            return
        # All sources belong to this connection. Removal is safe inside their own callback.
        for field in ("source_id", "write_source_id", "write_timeout_id"):
            source = getattr(c, field)
            if source is not None:
                GLib.source_remove(source)
                setattr(c, field, None)
        try:
            os.close(fd)
        except OSError:
            pass
        print(f"[BTyPort] 連線關閉 (fd={fd})", flush=True)


def _parse_hello(payload: bytes) -> str:
    if len(payload) < 3:
        raise ValueError("HELLO is too short")
    major, minor, name_len = payload[0], payload[1], payload[2]
    if major != 1 or minor != 0:
        raise ValueError(f"unsupported HELLO version v{major}.{minor}")
    if name_len > MAX_HELLO_NAME_BYTES or len(payload) != 3 + name_len:
        raise ValueError("invalid HELLO device name length")
    return payload[3:].decode("utf-8", "strict") if name_len else ""


def _is_disallowed_char(ch: str) -> bool:
    if ch in ("\n", "\t"):
        return False
    code = ord(ch)
    if code < 0x20:
        return True
    if code < 0x7F:
        return False
    cat = unicodedata.category(ch)
    if cat in ("Cc", "Zl", "Zp"):
        return True
    if cat == "Cf":
        return not (code in (0x200C, 0x200D) or 0xE0020 <= code <= 0xE007F)
    return False


def _sanitize(s: str) -> str:
    # 濾掉控制字元、行/段分隔符與高風險不可見格式字元；保留 \n、\t、ZWNJ/ZWJ 與 emoji tag。
    return "".join(ch for ch in s if not _is_disallowed_char(ch))
