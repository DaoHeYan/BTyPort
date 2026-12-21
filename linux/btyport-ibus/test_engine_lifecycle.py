"""Lifecycle, BlueZ retry, and surrounding-text capability tests for IBus engine & SPP."""
import importlib.machinery
import importlib.util
import pathlib
import signal
import sys
import types
import unittest
from unittest import mock

HERE = pathlib.Path(__file__).resolve().parent


class _FakeGLibError(Exception):
    def __init__(self, message, dbus_name=None):
        super().__init__(message)
        self.message = message
        self.dbus_name = dbus_name


def _fake_get_remote_error(err):
    name = getattr(err, "dbus_name", None)
    if name:
        return name
    msg = getattr(err, "message", "")
    if msg.startswith("GDBus.Error:"):
        parts = msg.split(":", 2)
        if len(parts) >= 2 and parts[1]:
            return parts[1]
    if "." in msg and " " not in msg:
        return msg
    return None


def _make_gi_modules():
    gi = types.ModuleType("gi")
    gi.require_version = lambda *_: None

    repo = types.ModuleType("gi.repository")
    glib = types.ModuleType("gi.repository.GLib")
    glib.Error = _FakeGLibError
    glib.Variant = lambda sig, val: (sig, val)
    glib.PRIORITY_DEFAULT = 0
    glib.IOCondition = types.SimpleNamespace(IN=1, OUT=4, HUP=16, ERR=8, NVAL=32)
    glib.timeout_add = lambda ms, cb: 1
    glib.source_remove = lambda sid: True

    class _FakeCancellable:
        def __init__(self):
            self._cancelled = False

        def cancel(self):
            self._cancelled = True

        def is_cancelled(self):
            return self._cancelled

    gio = types.ModuleType("gi.repository.Gio")
    gio.BusType = types.SimpleNamespace(SYSTEM=1)
    gio.BusNameWatcherFlags = types.SimpleNamespace(NONE=0)
    gio.DBusCallFlags = types.SimpleNamespace(NONE=0)
    gio.DBusSignalFlags = types.SimpleNamespace(NONE=0)
    gio.Cancellable = _FakeCancellable
    gio.DBusError = types.SimpleNamespace(get_remote_error=_fake_get_remote_error)
    gio.bus_unwatch_name = lambda wid: None

    class _FakeEngine:
        __gtype__ = object()

        def do_destroy(self):
            return None

    ibus = types.ModuleType("gi.repository.IBus")
    ibus.Engine = _FakeEngine
    ibus.Capabilite = types.SimpleNamespace(SURROUNDING_TEXT=1 << 5)
    ibus.ModifierType = types.SimpleNamespace(RELEASE_MASK=1 << 30)
    ibus.KEY_BackSpace = 0xFF08
    ibus.KEY_Return = 0xFF0D
    ibus.Text = types.SimpleNamespace(new_from_string=lambda s: s)
    ibus.init = lambda: None
    ibus.main = lambda: None
    ibus.quit = lambda: None

    repo.GLib = glib
    repo.Gio = gio
    repo.IBus = ibus
    gi.repository = repo
    return gi, repo, glib, gio, ibus


def _load_module(name, path, is_script=False):
    loader = importlib.machinery.SourceFileLoader(name, str(path)) if is_script else None
    spec = importlib.util.spec_from_file_location(name, path, loader=loader)
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod


class SppAlreadyExistsRetryTests(unittest.TestCase):
    def setUp(self):
        self.gi, self.repo, self.glib, self.gio, self.ibus = _make_gi_modules()
        self.timers = []
        self.removed = []
        self.next_id = 100
        self.glib.timeout_add = self._timeout_add
        self.glib.source_remove = self._source_remove
        self.mod_patch = mock.patch.dict(
            sys.modules,
            {
                "gi": self.gi,
                "gi.repository": self.repo,
                "gi.repository.GLib": self.glib,
                "gi.repository.Gio": self.gio,
                "gi.repository.IBus": self.ibus,
            },
        )
        self.mod_patch.start()
        self.spp_mod = _load_module("btyport_spp_lifecycle_test", HERE / "btyport_spp.py")

    def tearDown(self):
        self.mod_patch.stop()

    def _timeout_add(self, delay_ms, callback):
        self.next_id += 1
        self.timers.append((self.next_id, delay_ms, callback))
        return self.next_id

    def _source_remove(self, source_id):
        self.removed.append(source_id)
        return True

    def test_already_exists_retries_with_bounded_backoff_when_unregistered(self):
        receiver = self.spp_mod.SppReceiver(lambda text: True)
        register_calls = []
        receiver._register_profile = lambda: register_calls.append(1)

        class _FailAlreadyExistsBus:
            def call_finish(self, _res):
                raise _FakeGLibError("GDBus.Error:org.bluez.Error.AlreadyExists: Already Exists")

        receiver._on_bluez_appeared()
        self.assertEqual(1, len(register_calls))

        delays = []
        for _ in range(self.spp_mod.MAX_RETRY_ATTEMPTS + 3):
            receiver._on_profile_registered(_FailAlreadyExistsBus(), object(), None)
            if not self.timers:
                break
            sid, delay_ms, cb = self.timers.pop(0)
            delays.append(delay_ms)
            self.assertFalse(cb())

        self.assertEqual(
            [250, 500, 1000, 2000, 4000, 4000, 4000, 4000, 4000, 4000, 4000, 4000],
            delays,
        )
        self.assertEqual(1 + self.spp_mod.MAX_RETRY_ATTEMPTS, len(register_calls))

    def test_already_exists_is_ignored_when_already_registered_and_reset_on_release_or_vanish(self):
        receiver = self.spp_mod.SppReceiver(lambda text: True)
        receiver._register_profile = lambda: None

        class _OkBus:
            def call_finish(self, _res):
                return None

        class _AlreadyExistsBus:
            def call_finish(self, _res):
                raise _FakeGLibError("org.bluez.Error.AlreadyExists")

        receiver._on_bluez_appeared()
        receiver._on_profile_registered(_OkBus(), object(), None)
        self.assertTrue(receiver._profile_registered)

        # Same owner AlreadyExists while registered must NOT schedule retries.
        receiver._on_profile_registered(_AlreadyExistsBus(), object(), None)
        self.assertEqual([], self.timers)

        # Profile1.Release clears _profile_registered so future AlreadyExists retries again.
        inv = types.SimpleNamespace(return_value=lambda _v: None)
        receiver._on_method_call(None, None, None, "org.bluez.Profile1", "Release", None, inv)
        self.assertFalse(receiver._profile_registered)
        receiver._on_profile_registered(_AlreadyExistsBus(), object(), None)
        self.assertEqual(1, len(self.timers))
        pending_id = self.timers[0][0]

        # BlueZ vanishing cancels pending retry timer and clears registration.
        receiver._on_bluez_vanished()
        self.assertIn(pending_id, self.removed)
        self.assertFalse(receiver._profile_registered)

    def test_transient_dbus_error_retries_and_unknown_error_does_not(self):
        receiver = self.spp_mod.SppReceiver(lambda text: True)
        register_calls = []
        receiver._register_profile = lambda: register_calls.append(1)

        class _NoReplyBus:
            def call_finish(self, _res):
                raise _FakeGLibError("timeout", dbus_name="org.freedesktop.DBus.Error.NoReply")

        class _AccessDeniedBus:
            def call_finish(self, _res):
                raise _FakeGLibError("AlreadyExists mentioned in message", dbus_name="org.freedesktop.DBus.Error.AccessDenied")

        receiver._on_bluez_appeared()
        receiver._on_profile_registered(_AccessDeniedBus(), object(), None)
        self.assertEqual([], self.timers)

        receiver._on_profile_registered(_NoReplyBus(), object(), None)
        self.assertEqual(1, len(self.timers))
        self.assertEqual(250, self.timers[0][1])

    def test_request_disconnection_closes_only_matching_device(self):
        receiver = self.spp_mod.SppReceiver(lambda text: True)
        closed = []
        receiver._close = closed.append
        receiver._conns[42] = self.spp_mod._Conn(42, device="/org/bluez/hci0/dev_NEW")
        inv = types.SimpleNamespace(return_value=lambda _v: None)

        receiver._on_method_call(
            None, None, None, "org.bluez.Profile1", "RequestDisconnection",
            types.SimpleNamespace(unpack=lambda: ("/org/bluez/hci0/dev_OLD",)), inv,
        )
        self.assertEqual([], closed)

        receiver._on_method_call(
            None, None, None, "org.bluez.Profile1", "RequestDisconnection",
            types.SimpleNamespace(unpack=lambda: ("/org/bluez/hci0/dev_NEW",)), inv,
        )
        self.assertEqual([42], closed)

    def test_add_conn_closes_fd_if_watch_registration_fails(self):
        receiver = self.spp_mod.SppReceiver(lambda text: True)
        closed_fds = []
        self.glib.unix_fd_add_full = mock.Mock(side_effect=RuntimeError("fd watch failed"))
        with mock.patch.object(self.spp_mod.os, "set_blocking"), \
             mock.patch.object(self.spp_mod.os, "close", side_effect=closed_fds.append):
            receiver._add_conn(99, device="/org/bluez/hci0/dev_TEST")
        self.assertEqual({}, receiver._conns)
        self.assertEqual([99], closed_fds)

    def test_in_hup_drains_buffered_frames_before_closing(self):
        receiver = self.spp_mod.SppReceiver(lambda text: True)
        conn = self.spp_mod._Conn(55, device="/org/bluez/hci0/dev_TEST")
        receiver._conns[55] = conn
        closed = []
        dispatched = []
        receiver._close = lambda fd: (closed.append(fd), receiver._conns.pop(fd, None))
        receiver._dispatch = lambda fd, ftype, payload: dispatched.append((fd, ftype, payload)) or True
        ping = self.spp_mod._build_frame(self.spp_mod.T_PING, b"")
        reads = [ping, BlockingIOError()]

        def _fake_read(_fd, _size):
            item = reads.pop(0)
            if isinstance(item, Exception):
                raise item
            return item

        with mock.patch.object(self.spp_mod.os, "read", side_effect=_fake_read):
            cond = self.glib.IOCondition.IN | self.glib.IOCondition.HUP
            self.assertTrue(receiver._on_readable(55, cond, conn))
        self.assertEqual([(55, self.spp_mod.T_PING, b"")], dispatched)
        self.assertEqual([55], closed)

    def test_stop_cancels_inflight_register_ignores_cancelled_reply_and_flushes_bus(self):
        calls = []
        flushes = []

        class _FakeBus:
            def call(self, _bus_name, _obj, _iface, method, _params, _reply_type, _flags, _timeout, cancellable, callback, user_data):
                calls.append((method, cancellable, callback, user_data))

            def call_finish(self, _res):
                raise _FakeGLibError("org.bluez.Error.AlreadyExists")

            def flush_sync(self, cancellable):
                flushes.append(cancellable)

            def unregister_object(self, _reg_id):
                pass

        receiver = self.spp_mod.SppReceiver(lambda text: True)
        receiver._bus = _FakeBus()
        receiver._reg_id = 1
        receiver._bluez_present = True
        receiver._register_profile()

        self.assertEqual(1, len(calls))
        method, cancellable, callback, user_data = calls[0]
        self.assertEqual("RegisterProfile", method)
        self.assertIsNotNone(cancellable)
        self.assertFalse(cancellable.is_cancelled())

        receiver._profile_registered = True
        receiver.stop()

        self.assertTrue(cancellable.is_cancelled())
        self.assertEqual(2, len(calls))
        self.assertEqual("UnregisterProfile", calls[1][0])
        self.assertEqual([None], flushes)

        # Late error callback for the cancelled RegisterProfile must not schedule retry.
        callback(receiver._bus, object(), user_data)
        self.assertEqual([], self.timers)

    def test_late_success_reply_after_stop_or_vanish_does_not_mark_registered(self):
        calls = []

        class _FakeBus:
            def call(self, _bus_name, _obj, _iface, method, _params, _reply_type, _flags, _timeout, cancellable, callback, user_data):
                calls.append((method, cancellable, callback, user_data))

            def call_finish(self, _res):
                return None

            def flush_sync(self, _cancellable):
                pass

            def unregister_object(self, _reg_id):
                pass

        receiver = self.spp_mod.SppReceiver(lambda text: True)
        receiver._bus = _FakeBus()
        receiver._reg_id = 1
        receiver._bluez_present = True
        receiver._register_profile()

        _method, cancellable, callback, user_data = calls[0]
        receiver.stop()
        self.assertTrue(cancellable.is_cancelled())

        callback(receiver._bus, object(), user_data)
        self.assertFalse(receiver._profile_registered)
        self.assertEqual([], self.timers)


class EngineSingleInstanceAndSurroundingTests(unittest.TestCase):
    def setUp(self):
        self.gi, self.repo, self.glib, self.gio, self.ibus = _make_gi_modules()
        self.mod_patch = mock.patch.dict(
            sys.modules,
            {
                "gi": self.gi,
                "gi.repository": self.repo,
                "gi.repository.GLib": self.glib,
                "gi.repository.Gio": self.gio,
                "gi.repository.IBus": self.ibus,
            },
        )
        self.mod_patch.start()
        self.engine_mod = _load_module("btyport_engine_lifecycle_test", HERE / "btyport-engine", is_script=True)

    def tearDown(self):
        self.mod_patch.stop()

    def test_duplicate_ibus_instance_exits_zero_without_starting_spp(self):
        events = []

        class _FakeBus:
            def is_connected(self):
                return True

            def connect(self, signal, cb):
                pass

            def get_connection(self):
                return object()

            def request_name(self, name, flags):
                events.append(("request_name", name, flags))
                return 3  # DBUS_REQUEST_NAME_REPLY_EXISTS (not primary owner)

        class _FakeSpp:
            def __init__(self, **_kwargs):
                events.append(("spp_init",))

            def start(self):
                events.append(("spp_start",))

        self.ibus.Bus = _FakeBus
        self.ibus.Factory = types.SimpleNamespace(new=lambda _c: types.SimpleNamespace(add_engine=lambda *_: None))
        self.engine_mod.SppReceiver = _FakeSpp

        with mock.patch.object(sys, "argv", ["btyport-engine", "--ibus"]):
            with self.assertRaises(SystemExit) as cm:
                self.engine_mod.main()
        self.assertEqual(0, cm.exception.code)
        self.assertEqual([("request_name", self.engine_mod.IBUS_BUS_NAME, 0x5)], events)

    def test_request_name_zero_exits_nonzero_for_systemd_retry(self):
        events = []

        class _FakeBus:
            def is_connected(self):
                return True

            def connect(self, signal, cb):
                pass

            def get_connection(self):
                return object()

            def request_name(self, name, flags):
                events.append(("request_name", name, flags))
                return 0  # D-Bus failure

        class _FakeSpp:
            def __init__(self, **_kwargs):
                events.append(("spp_init",))

        self.ibus.Bus = _FakeBus
        self.ibus.Factory = types.SimpleNamespace(new=lambda _c: types.SimpleNamespace(add_engine=lambda *_: None))
        self.engine_mod.SppReceiver = _FakeSpp

        with mock.patch.object(sys, "argv", ["btyport-engine", "--ibus", "--replace"]):
            with self.assertRaises(SystemExit) as cm:
                self.engine_mod.main()
        self.assertEqual(1, cm.exception.code)
        self.assertEqual([("request_name", self.engine_mod.IBUS_BUS_NAME, 0x7)], events)

    def test_request_name_already_owner_continues_and_name_lost_exits_zero(self):
        events = []
        subscriptions = []
        unsubscribed = []

        class _FakeConn:
            def signal_subscribe(self, _sender, _iface, signal, _path, arg0, _flags, cb, _user_data):
                subscriptions.append((signal, arg0, cb))
                return 42

            def signal_unsubscribe(self, sub_id):
                unsubscribed.append(sub_id)

        class _FakeBus:
            def is_connected(self):
                return True

            def connect(self, signal, cb):
                pass

            def get_connection(self):
                return _FakeConn()

            def request_name(self, name, flags):
                events.append(("request_name", name, flags))
                return 4  # DBUS_REQUEST_NAME_REPLY_ALREADY_OWNER

        class _FakeSpp:
            def __init__(self, **_kwargs):
                pass

            def start(self):
                events.append(("spp_start",))

            def stop(self):
                events.append(("spp_stop",))

        def _fake_main():
            _sig, _arg0, cb = subscriptions[0]
            cb(None, None, None, None, "NameLost", (self.engine_mod.IBUS_BUS_NAME,))

        self.ibus.Bus = _FakeBus
        self.ibus.Factory = types.SimpleNamespace(new=lambda _c: types.SimpleNamespace(add_engine=lambda *_: None))
        self.ibus.main = _fake_main
        self.engine_mod.SppReceiver = _FakeSpp

        with mock.patch.object(sys, "argv", ["btyport-engine", "--ibus"]):
            self.engine_mod.main()

        self.assertEqual(
            [
                ("request_name", self.engine_mod.IBUS_BUS_NAME, 0x5),
                ("spp_start",),
                ("spp_stop",),
            ],
            events,
        )
        self.assertEqual([42], unsubscribed)

    def test_name_lost_subscribed_before_request_name_and_unsubscribed_on_early_exit(self):
        events = []

        class _FakeConn:
            def signal_subscribe(self, _sender, _iface, sig, _path, arg0, _flags, _cb, _user_data):
                events.append(("subscribe", sig, arg0))
                return 77

            def signal_unsubscribe(self, sub_id):
                events.append(("unsubscribe", sub_id))

        class _FakeBus:
            def is_connected(self):
                return True

            def connect(self, signal_name, cb):
                pass

            def get_connection(self):
                return _FakeConn()

            def request_name(self, name, flags):
                events.append(("request_name", name, flags))
                return 3  # DBUS_REQUEST_NAME_REPLY_EXISTS

        self.ibus.Bus = _FakeBus
        self.ibus.Factory = types.SimpleNamespace(new=lambda _c: types.SimpleNamespace(add_engine=lambda *_: None))
        with mock.patch.object(sys, "argv", ["btyport-engine", "--ibus", "--replace"]):
            with self.assertRaises(SystemExit) as cm:
                self.engine_mod.main()
        self.assertEqual(0, cm.exception.code)
        self.assertEqual(
            [
                ("subscribe", "NameLost", self.engine_mod.IBUS_BUS_NAME),
                ("request_name", self.engine_mod.IBUS_BUS_NAME, 0x7),
                ("unsubscribe", 77),
            ],
            events,
        )

    def test_replace_restores_global_engine_only_when_needed_and_cancels_on_shutdown(self):
        class _Desc:
            def __init__(self, name):
                self._name = name

            def get_name(self):
                return self._name

        def run_case(initial_global, later_global, set_current=False, finish_error=False, cancel_inflight=False):
            events = []
            timers = []
            removed = []
            async_calls = []
            timer_scheduled = [False]
            self.engine_mod.BTyPortEngine.current = None
            self.addCleanup(setattr, self.engine_mod.BTyPortEngine, "current", None)

            def _timeout_add(delay_ms, cb):
                sid = 200 + len(timers)
                timers.append((sid, delay_ms, cb))
                timer_scheduled[0] = True
                return sid

            class _FakeBus:
                def is_connected(self):
                    return True

                def connect(self, signal_name, cb):
                    pass

                def get_connection(self):
                    return object()

                def request_name(self, name, flags):
                    events.append(("request_name", flags))
                    return 1  # PRIMARY_OWNER

                def get_global_engine(self):
                    name = later_global if timer_scheduled[0] else initial_global
                    return None if name is None else _Desc(name)

                def set_global_engine_async(self, name, timeout, cancellable, cb, user_data):
                    async_calls.append((name, timeout, cancellable, cb, user_data))

                def set_global_engine_async_finish(self, _res):
                    events.append(("finish",))
                    if finish_error:
                        raise _FakeGLibError("boom")

            class _FakeSpp:
                def __init__(self, **_kwargs):
                    pass

                def start(self):
                    events.append(("spp_start",))
                    return True

                def stop(self):
                    events.append(("spp_stop",))

            def _fake_main():
                if cancel_inflight and timers:
                    _sid, _delay, cb = timers.pop(0)
                    self.assertFalse(cb())
                    return
                if set_current:
                    self.engine_mod.BTyPortEngine.current = object()
                if timers:
                    _sid, _delay, cb = timers.pop(0)
                    self.assertFalse(cb())
                    for _name, _timeout, _c, finish_cb, user_data in async_calls:
                        finish_cb(bus_ref[0], object(), user_data)

            bus_ref = []
            original_init = _FakeBus

            def _make_bus():
                b = original_init()
                bus_ref.append(b)
                return b

            self.glib.timeout_add = _timeout_add
            self.glib.source_remove = lambda sid: removed.append(sid) or True
            self.ibus.Bus = _make_bus
            self.ibus.Factory = types.SimpleNamespace(new=lambda _c: types.SimpleNamespace(add_engine=lambda *_: None))
            self.ibus.main = _fake_main
            self.engine_mod.SppReceiver = _FakeSpp

            with mock.patch.object(sys, "argv", ["btyport-engine", "--ibus", "--replace"]):
                self.engine_mod.main()
            return events, timers, removed, async_calls

        # Case 1: btyport was active and still active with current=None -> restores.
        events, _timers, removed, calls = run_case("btyport", "btyport")
        self.assertEqual(1, len(calls))
        self.assertEqual("btyport", calls[0][0])
        self.assertIn(("finish",), events)
        self.assertEqual([], removed)

        # Case 2: daemon cleared global_engine to None after old owner exited -> restores.
        _events, _timers, _removed, calls = run_case("btyport", None)
        self.assertEqual(1, len(calls))

        # Case 3: user switched away before timer fired -> does not steal back.
        _events, _timers, _removed, calls = run_case("btyport", "chewing")
        self.assertEqual([], calls)

        # Case 4: already focused -> does not call set_global_engine_async.
        _events, _timers, _removed, calls = run_case("btyport", "btyport", set_current=True)
        self.assertEqual([], calls)

        # Case 5: another engine was global before --replace -> never schedules restore.
        _events, _timers, _removed, calls = run_case("chewing", "chewing")
        self.assertEqual([], calls)

        # Case 6: shutdown cancels inflight set_global_engine_async and late finish drains safely.
        events, _timers, _removed, calls = run_case("btyport", "btyport", finish_error=True, cancel_inflight=True)
        self.assertEqual(1, len(calls))
        self.assertTrue(calls[0][2].is_cancelled())
        calls[0][3](types.SimpleNamespace(set_global_engine_async_finish=lambda _r: events.append(("late_finish",))), object(), calls[0][4])
        self.assertIn(("late_finish",), events)

    def test_sigterm_and_sigint_stop_spp_remove_other_source_and_exit_zero(self):
        for fired_sig, other_sig in ((signal.SIGTERM, signal.SIGINT), (signal.SIGINT, signal.SIGTERM)):
            with self.subTest(signal=fired_sig):
                events = []
                handlers = {}
                removed = []
                callbacks = {}

                def _unix_signal_add(_prio, sig, cb):
                    sid = 300 + int(sig)
                    handlers[sig] = (sid, cb)
                    return sid

                class _FakeBus:
                    def is_connected(self):
                        return True

                    def connect(self, sig_name, cb):
                        callbacks[sig_name] = cb

                    def get_connection(self):
                        return object()

                    def request_name(self, _name, _flags):
                        return 1

                class _FakeSpp:
                    def __init__(self, **_kwargs):
                        pass

                    def start(self):
                        events.append("spp_start")
                        return True

                    def stop(self):
                        events.append("spp_stop")

                def _fake_main():
                    if fired_sig == signal.SIGTERM:
                        # Simulate disconnect racing with SIGTERM: graceful signal still exits 0.
                        callbacks["disconnected"]()
                    self.assertFalse(handlers[fired_sig][1]())

                self.glib.unix_signal_add = _unix_signal_add
                self.glib.source_remove = lambda sid: removed.append(sid) or True
                self.ibus.Bus = _FakeBus
                self.ibus.Factory = types.SimpleNamespace(new=lambda _c: types.SimpleNamespace(add_engine=lambda *_: None))
                self.ibus.quit = lambda: events.append("ibus_quit")
                self.ibus.main = _fake_main
                self.engine_mod.SppReceiver = _FakeSpp

                with mock.patch.object(sys, "argv", ["btyport-engine", "--ibus"]):
                    self.engine_mod.main()

                self.assertEqual(["spp_start", "ibus_quit", "ibus_quit", "spp_stop"] if fired_sig == signal.SIGTERM else ["spp_start", "ibus_quit", "spp_stop"], events)
                self.assertEqual([handlers[other_sig][0]], removed)

    def test_disconnected_stops_spp_and_exits_nonzero_for_systemd_restart(self):
        events = []
        callbacks = {}

        class _FakeBus:
            def is_connected(self):
                return True

            def connect(self, signal, cb):
                callbacks[signal] = cb

            def get_connection(self):
                return object()

            def request_name(self, _name, _flags):
                return 1

        class _FakeSpp:
            def __init__(self, **_kwargs):
                pass

            def start(self):
                events.append("spp_start")

            def stop(self):
                events.append("spp_stop")

        self.ibus.Bus = _FakeBus
        self.ibus.Factory = types.SimpleNamespace(new=lambda _c: types.SimpleNamespace(add_engine=lambda *_: None))
        self.ibus.main = lambda: callbacks["disconnected"]()
        self.engine_mod.SppReceiver = _FakeSpp

        with mock.patch.object(sys, "argv", ["btyport-engine", "--ibus"]):
            with self.assertRaises(SystemExit) as cm:
                self.engine_mod.main()
        self.assertEqual(1, cm.exception.code)
        self.assertEqual(["spp_start", "spp_stop"], events)

    def test_surrounding_text_requested_and_caps_preserved_across_focus_cycle(self):
        engine_cls = self.engine_mod.BTyPortEngine
        eng = engine_cls()
        calls = []
        eng.get_surrounding_text = lambda: calls.append("get_surrounding_text")
        eng.delete_surrounding_text = lambda offset, n: calls.append(("delete_surrounding_text", offset, n))
        eng.forward_key_event = lambda key, code, state: calls.append(("forward_key_event", key, state))

        eng.do_enable()
        eng.do_set_capabilities(int(self.ibus.Capabilite.SURROUNDING_TEXT))
        eng.do_focus_in()
        eng.do_focus_out()
        self.assertIsNone(engine_cls.current)
        eng.do_focus_in()
        self.assertIs(eng, engine_cls.current)

        self.assertEqual(["get_surrounding_text", "get_surrounding_text", "get_surrounding_text"], calls[:3])
        self.assertTrue(engine_cls.edit_key(self.engine_mod.KEY_ACTION_BACKSPACE, 2))
        self.assertEqual(("delete_surrounding_text", -2, 2), calls[-1])

        eng.do_destroy()
        self.assertEqual(0, eng._client_caps)
        self.assertIsNone(engine_cls.current)


if __name__ == "__main__":
    unittest.main()
