"""Real GLib/Gio + AF_UNIX integration; run separately from portable mock tests."""
import contextlib
import io
import multiprocessing
import os
import pathlib
import socket
import struct
import time
import unittest

import gi
gi.require_version("Gio", "2.0")
gi.require_version("GLib", "2.0")
from gi.repository import Gio, GLib
import btyport_spp as spp

ROOT = pathlib.Path(__file__).resolve().parents[2] / "protocol/fixtures"
def rows(name):
    return [line.split("\t") for line in (ROOT / name).read_text(encoding="utf-8").splitlines()
            if line and not line.startswith("#")]
FRAMES = {row[0]: bytes.fromhex(row[4]) for row in rows("frames.tsv")}
def names(value):
    return [] if value == "-" else value.split(",")
def wire(value):
    return b"".join(FRAMES["welcome_linux" if name == "welcome" else name] for name in names(value))

def private_bus():
    return Gio.DBusConnection.new_for_address_sync(
        os.environ["DBUS_SESSION_BUS_ADDRESS"],
        Gio.DBusConnectionFlags.AUTHENTICATION_CLIENT | Gio.DBusConnectionFlags.MESSAGE_BUS_CONNECTION,
        None, None)

def bluez_peer(ready, delay, error):
    """Separate process: delayed replies can expose blocking in the receiver's loop."""
    bus = private_bus()
    node = Gio.DBusNodeInfo.new_for_xml("""<node><interface name='org.bluez.ProfileManager1'>
      <method name='RegisterProfile'><arg type='o' direction='in'/><arg type='s' direction='in'/>
      <arg type='a{sv}' direction='in'/></method></interface></node>""")
    calls = [0]
    def register(_bus, _sender, _path, _iface, _method, parameters, invocation):
        path, uuid, options = parameters.unpack()
        if (path != spp.PROFILE_PATH or uuid != spp.SPP_UUID or
                not options["RequireAuthentication"] or not options["RequireAuthorization"]):
            invocation.return_dbus_error("org.bluez.Error.InvalidArguments", "Profile contract changed")
            return
        calls[0] += 1
        def reply():
            if error == "org.bluez.Error.AlreadyExists" and calls[0] == 1:
                invocation.return_dbus_error(error, "Controlled registration error")
            elif error and error != "org.bluez.Error.AlreadyExists":
                invocation.return_dbus_error(error, "Controlled registration error")
            else:
                invocation.return_value(None)
            return False
        GLib.timeout_add(max(1, int(delay * 1000)), reply)
    bus.register_object("/org/bluez", node.interfaces[0], register, None, None)
    bus.call_sync("org.freedesktop.DBus", "/org/freedesktop/DBus", "org.freedesktop.DBus", "RequestName",
                  GLib.Variant("(su)", ("org.bluez", 0)), None, Gio.DBusCallFlags.NONE, 1000, None)
    ready.send(True)
    ready.close()
    GLib.MainLoop().run()

class GlibIntegrationTests(unittest.TestCase):
    def setUp(self):
        if "DBUS_SESSION_BUS_ADDRESS" not in os.environ:
            self.fail("Run under dbus-run-session; never use a real BlueZ bus")
        os.environ["DBUS_SYSTEM_BUS_ADDRESS"] = os.environ["DBUS_SESSION_BUS_ADDRESS"]
        self.output = io.StringIO()
        self.capture = contextlib.redirect_stdout(self.output)
        self.capture.__enter__()
        self.addCleanup(self.capture.__exit__, None, None, None)
        parent, child = multiprocessing.get_context("spawn").Pipe(duplex=False)
        delay = 0.5 if self._testMethodName == "test_slow_registration_keeps_loop_responsive" else 0
        error = {"test_registration_already_exists": "org.bluez.Error.AlreadyExists",
                 "test_registration_error": "org.bluez.Error.Rejected"}.get(self._testMethodName)
        self.manager = multiprocessing.get_context("spawn").Process(target=bluez_peer, args=(child, delay, error))
        self.manager.start()
        self.addCleanup(self.stop_manager)
        child.close()
        self.assertTrue(parent.poll(3), "Private BlueZ peer did not start")
        self.assertTrue(parent.recv())
        parent.close()
        self.texts = []
        self.edits = []
        self.receiver = spp.SppReceiver(
            lambda text: self.texts.append(text) or True,
            on_edit_key=lambda action, count: self.edits.append((action, count)) or True,
        )
        self.addCleanup(self.stop_receiver)
        self.assertTrue(self.receiver.start())
        self.client = private_bus()
        self.addCleanup(self.client.close_sync, None)
        self.peers = []
        self.addCleanup(lambda: [peer.close() for peer in self.peers])

    def stop_manager(self):
        self.manager.terminate()
        self.manager.join(3)
        self.assertFalse(self.manager.is_alive())

    def stop_receiver(self):
        self.receiver.stop()

    def spin(self, predicate, timeout=2):
        loop = GLib.MainLoop()
        deadline = time.monotonic() + timeout
        errors = []
        def tick():
            try:
                if predicate():
                    loop.quit()
                    return False
                self.assertLess(time.monotonic(), deadline, "GLib scenario timed out")
            except Exception as error:
                errors.append(error)
                loop.quit()
                return False
            return True
        GLib.timeout_add(5, tick)
        loop.run()
        if errors:
            raise errors[0]

    def connect_peer(self, blocked=False, extra_fd=False, invalid_index=False):
        server, peer = socket.socketpair()
        server.setblocking(False)
        peer.setblocking(False)
        self.peers.append(peer)
        filler = 0
        if blocked:
            server.setsockopt(socket.SOL_SOCKET, socket.SO_SNDBUF, 1024)
            while True:
                try:
                    filler += server.send(b"U" * 1024)
                except BlockingIOError:
                    break
            self.assertGreater(filler, 0)
        fd_list = Gio.UnixFDList.new()
        fd_index = fd_list.append(server.fileno())
        if extra_fd:
            fd_list.append(server.fileno())
        if invalid_index:
            fd_index = 7
        completed = []
        def finish(bus, result, _data):
            try:
                bus.call_with_unix_fd_list_finish(result)
                completed.append(None)
            except GLib.Error as error:
                completed.append(error)
        self.client.call_with_unix_fd_list(
            self.receiver._bus.get_unique_name(), spp.PROFILE_PATH, "org.bluez.Profile1", "NewConnection",
            GLib.Variant("(oha{sv})", ("/org/bluez/hci0/dev_TEST", fd_index, {})),
            None, Gio.DBusCallFlags.NONE, 1000, fd_list, None, finish, None)
        server.close()
        self.spin(lambda: bool(completed))
        self.assertIsNone(completed[0])
        # append() duplicates the sender fd; release our FD list after the method reply.
        for descriptor in fd_list.steal_fds():
            os.close(descriptor)
        return peer, filler

    def collect(self, peer, data):
        while True:
            try:
                block = peer.recv(4096)
                if not block:
                    return True
                data.extend(block)
            except BlockingIOError:
                return False

    def test_slow_registration_keeps_loop_responsive(self):
        started = time.monotonic()
        ticks = []
        self.spin(lambda: ticks.append(time.monotonic()) or time.monotonic() >= started + 0.15)
        self.assertLess(ticks[0] - started, 0.25, "RegisterProfile blocked the GLib input loop")
        self.assertGreater(len(ticks), 5)
        self.spin(lambda: "SPP profile 已註冊" in self.output.getvalue())

    def test_registration_already_exists(self):
        self.spin(lambda: "AlreadyExists" in self.output.getvalue() and "SPP profile 已註冊" in self.output.getvalue())

    def test_registration_error(self):
        self.spin(lambda: "RegisterProfile 失敗" in self.output.getvalue())
        self.assertNotIn("SPP profile 已註冊", self.output.getvalue())

    def test_shared_sessions_through_public_profile_and_real_watches(self):
        for row in rows("sessions.tsv"):
            with self.subTest(session=row[0]):
                peer, _ = self.connect_peer()
                self.texts.clear()
                peer.sendall(wire(row[1]))
                received = bytearray()
                expected = wire(row[6])
                eof = []
                def done():
                    eof[:] = [self.collect(peer, received)]
                    return eof[0] if row[7] == "reject" else len(received) >= len(expected)
                self.spin(done)
                self.assertEqual(expected, received)
                self.assertEqual(row[7] == "reject", eof[0])
                self.assertEqual([bytes.fromhex(value).decode("utf-8") for value in names(row[5])], self.texts)

    def long_staged_burst(self, size, bad_hash=False):
        peer, _ = self.connect_peer()
        prefix, suffix = b"IBUS_BEGIN\n", "\nIBUS_END 中🙂文\n".encode("utf-8")
        payload = prefix + b"x" * (size - len(prefix) - len(suffix)) + suffix
        digest = 14695981039346656037
        for byte in payload:
            digest = ((digest ^ byte) * 1099511628211) & 0xffffffffffffffff
        transaction = 123
        frames = [FRAMES["hello"], spp._build_frame(spp.T_TEXT_BEGIN,
                  struct.pack(">IIQ", transaction, size, digest ^ int(bad_hash)))]
        for offset in range(0, size, spp.MAX_PAYLOAD - 8):
            frames.append(spp._build_frame(spp.T_TEXT_CHUNK,
                          struct.pack(">II", transaction, offset) + payload[offset:offset + spp.MAX_PAYLOAD - 8]))
        frames += [spp._build_frame(spp.T_TEXT_COMMIT, struct.pack(">I", transaction)), FRAMES["ping"]]
        pending = memoryview(b"".join(frames))
        # Queue more than the framing limit before dispatching any receiver callback.
        # AF_UNIX's finite kernel buffer still provides real read/write fragmentation.
        peer.setsockopt(socket.SOL_SOCKET, socket.SO_SNDBUF, 512 * 1024)
        initial = peer.send(pending)
        self.assertGreater(initial, 64 * 1024, "Kernel did not queue a large burst")
        pending = pending[initial:]
        received = bytearray()
        eof = []
        expected = FRAMES["welcome_linux"] + spp._build_frame(
            spp.T_TEXT_RESULT, struct.pack(">IB", transaction, 0)) + FRAMES["pong"]
        def done():
            nonlocal pending
            try:
                eof[:] = [self.collect(peer, received)]
            except ConnectionResetError:
                eof[:] = [True]  # Closing with unread burst bytes resets an AF_UNIX peer.
            if eof[0]:
                return True
            if pending:
                try:
                    pending = pending[peer.send(pending):]
                except BlockingIOError:
                    pass
            return not pending and len(received) >= len(expected)
        self.spin(done)
        if bad_hash:
            self.assertTrue(eof[0], "Invalid hash must close the connection")
            self.assertEqual(FRAMES["welcome_linux"], received, "Rejected text must not confirm suffix PING")
            self.assertEqual([], self.texts)
        else:
            self.assertFalse(eof[0], f"Valid {size}-byte burst was disconnected: {self.output.getvalue()}")
            self.assertEqual(expected, received)
            self.assertEqual([payload.decode("utf-8")], self.texts)
            conn = next(iter(self.receiver._conns.values()))
            self.assertEqual(bytearray(), conn.buf)
            self.assertIsNone(conn.staged.id)
            self.assertIsNone(conn.write_source_id)
            self.assertIsNone(conn.write_timeout_id)

    def test_96k_staged_burst_commits_once_and_keeps_receipts(self):
        self.long_staged_burst(96 * 1024)

    def test_256k_staged_burst_commits_once_and_keeps_receipts(self):
        self.long_staged_burst(spp.MAX_STAGED_TEXT)

    def test_long_staged_hash_rejection_never_confirms_suffix_ping(self):
        self.long_staged_burst(96 * 1024, bad_hash=True)

    def test_real_backpressure_keeps_fifo_and_removes_sources(self):
        peer, filler = self.connect_peer(blocked=True)
        peer.sendall(wire("hello,begin,chunk_first,chunk_last,commit,ping"))
        started = time.monotonic()
        ticks = []
        self.spin(lambda: ticks.append(1) or time.monotonic() >= started + 0.1)
        self.assertGreater(len(ticks), 5)
        self.assertEqual(["中🙂文\nZ"], self.texts)
        conn = next(iter(self.receiver._conns.values()))
        self.assertIsNotNone(conn.write_source_id)
        self.assertIsNotNone(conn.write_timeout_id)
        received = bytearray()
        expected = wire("welcome,result_success,pong")
        self.spin(lambda: self.collect(peer, received) or len(received) >= filler + len(expected))
        self.assertEqual(b"U" * filler + expected, received)
        self.assertIsNone(conn.write_source_id)
        self.assertIsNone(conn.write_timeout_id)

    def test_absolute_deadline_and_replacement_clear_old_sources(self):
        peer, filler = self.connect_peer(blocked=True)
        peer.sendall(wire("hello"))
        self.spin(lambda: bool(next(iter(self.receiver._conns.values())).write_timeout_id))
        conn = next(iter(self.receiver._conns.values()))
        old_sources = (conn.source_id, conn.write_source_id, conn.write_timeout_id)
        started = time.monotonic()
        self.spin(lambda: time.monotonic() >= started + 0.5)
        peer.sendall(wire("ping"))
        self.spin(lambda: not self.receiver._conns)
        self.assertLess(time.monotonic() - started, 1.25, "Later PING renewed the original deadline")
        self.assertTrue(all(GLib.MainContext.default().find_source_by_id(source) is None for source in old_sources))
        received = bytearray()
        self.assertTrue(self.collect(peer, received))
        self.assertEqual(b"U" * filler, received)
        next_peer, _ = self.connect_peer()
        next_peer.sendall(wire("ping"))
        received.clear()
        self.spin(lambda: self.collect(next_peer, received) or bool(received))
        self.assertEqual(wire("pong"), received)

    def test_profile_fd_transfer_closes_unused_and_invalid_handles(self):
        peer, _ = self.connect_peer(extra_fd=True)
        completed = []
        def finish(bus, result, _data):
            try:
                bus.call_finish(result)
                completed.append(None)
            except GLib.Error as error:
                completed.append(error)
        self.client.call(self.receiver._bus.get_unique_name(), spp.PROFILE_PATH,
                         "org.bluez.Profile1", "RequestDisconnection",
                         GLib.Variant("(o)", ("/org/bluez/hci0/dev_TEST",)),
                         None, Gio.DBusCallFlags.NONE, 1000, None, finish, None)
        self.spin(lambda: bool(completed))
        self.assertIsNone(completed[0])
        self.assertTrue(self.collect(peer, bytearray()), "Unused descriptor kept the connection alive")
        peer, _ = self.connect_peer(extra_fd=True, invalid_index=True)
        self.assertEqual({}, self.receiver._conns)
        self.assertTrue(self.collect(peer, bytearray()), "Invalid handle leaked incoming descriptors")

    def test_key_action_roundtrip_over_socket(self):
        peer_unadvertised, _ = self.connect_peer()
        peer_unadvertised.sendall(wire("hello,key_action_backspaces"))
        rejected_rx = bytearray()
        self.spin(lambda: self.collect(peer_unadvertised, rejected_rx))
        self.assertEqual(wire("welcome"), bytes(rejected_rx))
        self.assertEqual([], self.edits)

        self.receiver._capabilities = spp.CAP_DEFAULT | spp.CAP_EDIT_KEYS
        peer, _ = self.connect_peer()
        peer.sendall(wire("hello,key_action_backspaces,key_action_enter,ping"))
        expected_welcome = spp._build_frame(
            spp.T_WELCOME,
            bytes([1, 0, 0x08, 0x21, 0x40, 0x00]),
        )
        expected = expected_welcome + wire("key_action_result_success,key_action_result_success,pong")
        received = bytearray()
        self.spin(lambda: self.collect(peer, received) or len(received) >= len(expected))
        self.assertEqual(expected, received)
        self.assertEqual([(spp.KEY_ACTION_BACKSPACE, 2), (spp.KEY_ACTION_ENTER, 1)], self.edits)

if __name__ == "__main__":
    unittest.main(verbosity=2)
