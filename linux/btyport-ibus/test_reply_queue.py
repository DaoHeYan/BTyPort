"""Fault-injection tests for real receiver callbacks without IBus, BlueZ or GLib."""
import errno
import importlib.util
from enum import IntFlag
import pathlib
import sys
import types
import unittest
from test_protocol_fixtures import FRAMES, rows as fixture_rows
from unittest.mock import call, patch

gi = types.ModuleType("gi")
gi.require_version = lambda *_: None
gi.repository = types.ModuleType("gi.repository")
gi.repository.Gio = types.SimpleNamespace()
gi.repository.GLib = types.SimpleNamespace()
sys.modules.setdefault("gi", gi)
sys.modules.setdefault("gi.repository", gi.repository)
spec = importlib.util.spec_from_file_location("btyport_spp_reply_test", pathlib.Path(__file__).with_name("btyport_spp.py"))
spp = importlib.util.module_from_spec(spec)
spec.loader.exec_module(spp)


class Condition(IntFlag):
    IN = 1
    OUT = 2
    HUP = 4
    ERR = 8
    NVAL = 16


class FakeLoop:
    IOCondition = Condition
    PRIORITY_DEFAULT = 0

    def __init__(self):
        self.sources = {}
        self.next_id = 1
        self.removed = []

    def unix_fd_add_full(self, priority, fd, condition, callback):
        return self._add("io", callback, (fd, condition))

    def timeout_add(self, interval, callback):
        return self._add("timer", callback, (interval,))

    def _add(self, kind, callback, args):
        id_ = self.next_id
        self.next_id += 1
        self.sources[id_] = (kind, callback, args)
        return id_

    def source_remove(self, id_):
        if id_ not in self.sources:
            raise AssertionError("source removed twice or removed after GLib already destroyed it")
        self.removed.append(id_)
        del self.sources[id_]

    def fire(self, id_, condition=None):
        kind, callback, args = self.sources[id_]
        keep = callback(args[0], condition) if kind == "io" else callback()
        if not keep:
            self.sources.pop(id_, None)


class ReplyWriteTests(unittest.TestCase):
    def setUp(self):
        self.now = 100.0
        self.loop = FakeLoop()
        self.committed = []
        self.receiver = spp.SppReceiver(lambda text: self.committed.append(text) or True)
        for target, value in (("GLib", self.loop),):
            mock = patch.object(spp, target, value)
            mock.start()
            self.addCleanup(mock.stop)
        for owner, name, options in (
            (spp.time, "monotonic", {"side_effect": lambda: self.now}),
            (spp.os, "set_blocking", {}),
            (spp.os, "close", {}),
            (spp.os, "write", {}),
        ):
            mock = patch.object(owner, name, **options)
            setattr(self, name, mock.start())
            self.addCleanup(mock.stop)
        self.receiver._add_conn(42)
        self.conn = self.receiver._conns[42]

    def dispatch_reply(self, type_):
        if type_ == spp.T_WELCOME:
            return self.receiver._dispatch(42, spp.T_HELLO, FRAMES["hello"][2]), FRAMES["welcome_linux"][3]
        if type_ == spp.T_PONG:
            return self.receiver._dispatch(42, spp.T_PING, b""), FRAMES["pong"][3]
        self.conn.handshake_complete = True
        for name in ("begin", "chunk_first", "chunk_last"):
            _, frame_type, payload, _ = FRAMES[name]
            self.receiver._dispatch(42, frame_type, payload)
        return self.receiver._dispatch(42, spp.T_TEXT_COMMIT, FRAMES["commit"][2]), FRAMES["result_success"][3]

    def test_corrupt_wire_cannot_acknowledge_suffix_ping_and_cleans_all_sources(self):
        for name, wire, outcome in fixture_rows("wire-errors.tsv"):
            if outcome != "reject":
                continue
            with self.subTest(name=name):
                self.receiver._add_conn(42)
                self.conn = self.receiver._conns[42]
                self.close.reset_mock()
                self.write.side_effect = BlockingIOError(errno.EAGAIN, "blocked")
                self.assertTrue(self.dispatch_reply(spp.T_WELCOME)[0])
                self.write.reset_mock()
                with patch.object(spp.os, "read", return_value=bytes.fromhex(wire)):
                    self.loop.fire(self.conn.source_id, Condition.IN)
                self.assertEqual([], self.committed)
                self.write.assert_not_called()
                self.close.assert_called_once_with(42)
                self.assertNotIn(42, self.receiver._conns)
                self.assertEqual({}, self.loop.sources)

    def test_corruption_rejects_the_entire_buffered_batch_before_dispatch(self):
        damaged = next(bytes.fromhex(row[1]) for row in fixture_rows("wire-errors.tsv")
                       if row[0] == "bad_checksum_then_ping")
        batch = FRAMES["begin"][3] + damaged
        with patch.object(spp.os, "read", return_value=batch):
            self.loop.fire(self.conn.source_id, Condition.IN)
        self.assertEqual([], self.committed)
        self.write.assert_not_called()
        self.close.assert_called_once_with(42)
        self.assertEqual({}, self.loop.sources)

    def test_partial_reads_and_noise_still_deliver_text_then_pong(self):
        # Each callback has an incomplete frame until its final byte arrives.
        self.conn.handshake_complete = True
        staged = b"".join(FRAMES[name][3] for name in ("begin", "chunk_first", "chunk_last", "commit"))
        wire = b"\x00\x01" + staged + b"\x00" + FRAMES["ping"][3]
        self.write.side_effect = lambda fd, data: len(data)
        for byte in wire:
            with patch.object(spp.os, "read", return_value=bytes([byte])):
                self.loop.fire(self.conn.source_id, Condition.IN)
        self.assertEqual(["中🙂文\nZ"], self.committed)
        self.assertEqual([call(42, FRAMES["result_success"][3]), call(42, FRAMES["pong"][3])],
                         self.write.call_args_list)
        self.close.assert_not_called()
        self.assertIs(self.conn, self.receiver._conns[42])
        self.assertEqual(bytearray(), self.conn.buf)

    def test_eagain_returns_immediately_then_resumes_all_reply_types_in_order(self):
        self.write.side_effect = BlockingIOError(errno.EAGAIN, "blocked")
        expected = bytearray()
        for type_ in (spp.T_WELCOME, spp.T_PONG, spp.T_TEXT_RESULT):
            accepted, frame = self.dispatch_reply(type_)
            self.assertTrue(accepted)
            expected.extend(frame)
        self.assertEqual(3, self.write.call_count)  # one syscall, no synchronous wait/retry per enqueue
        expected_text_hex = next(row[5] for row in fixture_rows("sessions.tsv") if row[0] == "staged_unicode")
        self.assertEqual([bytes.fromhex(expected_text_hex).decode("utf-8")], self.committed)
        timer = self.conn.write_timeout_id
        writer = self.conn.write_source_id
        actual = bytearray()

        def short_write(fd, data):
            actual.extend(data[:2])
            return min(2, len(data))

        self.write.side_effect = short_write
        self.loop.fire(writer, Condition.OUT)
        self.assertEqual(expected, actual)
        self.assertEqual(0, self.conn.replies.pending_bytes)
        self.assertIsNone(self.conn.write_source_id)
        self.assertIsNone(self.conn.write_timeout_id)
        self.assertIn(timer, self.loop.removed)
        self.assertIn(writer, self.loop.removed)
        self.close.assert_not_called()

    def test_partial_write_then_eagain_keeps_offset_and_original_deadline(self):
        for type_ in (spp.T_WELCOME, spp.T_PONG, spp.T_TEXT_RESULT):
            with self.subTest(type_=type_):
                self.write.side_effect = [2, BlockingIOError(errno.EAGAIN, "blocked")]
                accepted, frame = self.dispatch_reply(type_)
                self.assertTrue(accepted)
                self.assertEqual(len(frame) - 2, self.conn.replies.pending_bytes)
                deadline = self.conn.replies.deadline
                self.now += 0.8
                self.write.side_effect = BlockingIOError(errno.EAGAIN, "blocked")
                self.loop.fire(self.conn.write_source_id, Condition.OUT)
                self.assertEqual(deadline, self.conn.replies.deadline)
                self.write.side_effect = lambda fd, data: len(data)
                self.loop.fire(self.conn.write_source_id, Condition.OUT)
                self.assertEqual(frame[2:], bytes(self.write.call_args.args[1]))
                self.assertIsNone(self.conn.replies.deadline)

    def test_deadline_closes_partial_reply_and_all_sources_without_another_write(self):
        for type_ in (spp.T_WELCOME, spp.T_PONG, spp.T_TEXT_RESULT):
            with self.subTest(type_=type_):
                self.receiver._add_conn(42)
                self.conn = self.receiver._conns[42]
                self.close.reset_mock()
                self.write.side_effect = [2, BlockingIOError(errno.EAGAIN, "blocked")]
                self.assertTrue(self.dispatch_reply(type_)[0])
                sources = (self.conn.source_id, self.conn.write_source_id, self.conn.write_timeout_id)
                calls = self.write.call_count
                self.now += spp.REPLY_DEADLINE_SECONDS
                self.loop.fire(self.conn.write_timeout_id)
                self.assertNotIn(42, self.receiver._conns)
                self.assertEqual(calls, self.write.call_count)
                self.close.assert_called_once_with(42)
                self.assertTrue(all(id_ not in self.loop.sources for id_ in sources))
                self.assertFalse(self.dispatch_reply(spp.T_PONG)[0])

    def test_fatal_write_closes_partial_reply_and_stops_dispatch(self):
        for type_ in (spp.T_WELCOME, spp.T_PONG, spp.T_TEXT_RESULT):
            with self.subTest(type_=type_):
                self.receiver._add_conn(42)
                self.conn = self.receiver._conns[42]
                self.close.reset_mock()
                self.write.side_effect = [2, BrokenPipeError(errno.EPIPE, "closed")]
                self.assertFalse(self.dispatch_reply(type_)[0])
                self.close.assert_called_once_with(42)
                self.assertNotIn(42, self.receiver._conns)
                self.assertEqual({}, self.loop.sources)

    def test_zero_write_is_fatal(self):
        self.write.return_value = 0
        self.assertFalse(self.dispatch_reply(spp.T_WELCOME)[0])
        self.close.assert_called_once_with(42)

    def test_peer_error_during_pending_write_closes_session(self):
        self.write.side_effect = BlockingIOError(errno.EAGAIN, "blocked")
        self.dispatch_reply(spp.T_PONG)
        calls = self.write.call_count
        self.loop.fire(self.conn.write_source_id, Condition.HUP)
        self.assertEqual(calls, self.write.call_count)
        self.assertEqual({}, self.loop.sources)
        self.close.assert_called_once_with(42)

    def test_close_removes_sources_and_late_callbacks_cannot_touch_reused_fd(self):
        self.write.side_effect = BlockingIOError(errno.EAGAIN, "blocked")
        self.dispatch_reply(spp.T_WELCOME)
        stale_read = self.loop.sources[self.conn.source_id][1]
        stale_write = self.loop.sources[self.conn.write_source_id][1]
        stale_timeout = self.loop.sources[self.conn.write_timeout_id][1]
        self.receiver._add_conn(42)
        replacement = self.receiver._conns[42]
        calls = self.write.call_count
        self.close.reset_mock()
        self.assertFalse(stale_read(42, Condition.HUP))
        self.assertFalse(stale_write(42, Condition.HUP))
        self.assertFalse(stale_timeout())
        self.assertIs(replacement, self.receiver._conns[42])
        self.assertEqual(calls, self.write.call_count)
        self.close.assert_not_called()
        self.receiver._close(42)
        self.receiver._close(42)
        self.close.assert_called_once_with(42)

    def test_early_timer_does_not_extend_deadline(self):
        self.write.side_effect = BlockingIOError(errno.EAGAIN, "blocked")
        self.dispatch_reply(spp.T_PONG)
        deadline = self.conn.replies.deadline
        self.now += 0.2
        self.loop.fire(self.conn.write_timeout_id)
        self.assertEqual(deadline, self.conn.replies.deadline)
        self.now = deadline
        self.loop.fire(self.conn.write_timeout_id)
        self.close.assert_called_once_with(42)

    def test_queue_overflow_closes_instead_of_dropping_a_frame(self):
        self.write.side_effect = BlockingIOError(errno.EAGAIN, "blocked")
        self.assertTrue(self.receiver._write(42, b"x" * spp.MAX_REPLY_BYTES))
        self.assertFalse(self.dispatch_reply(spp.T_PONG)[0])
        self.close.assert_called_once_with(42)
        self.assertEqual({}, self.loop.sources)

    def test_syscall_budget_yields_even_for_one_byte_writes(self):
        self.write.return_value = 1
        data = b"x" * (spp.MAX_WRITES_PER_CALLBACK + 10)
        self.assertTrue(self.receiver._write(42, data))
        self.assertEqual(spp.MAX_WRITES_PER_CALLBACK, self.write.call_count)
        self.assertEqual(10, self.conn.replies.pending_bytes)
        self.loop.fire(self.conn.write_source_id, Condition.OUT)
        self.assertEqual(0, self.conn.replies.pending_bytes)

    def test_interrupted_write_yields_and_retries_on_writable_event(self):
        self.write.side_effect = InterruptedError(errno.EINTR, "signal")
        self.assertTrue(self.dispatch_reply(spp.T_PONG)[0])
        self.assertEqual(1, self.write.call_count)
        self.write.side_effect = lambda fd, data: len(data)
        self.loop.fire(self.conn.write_source_id, Condition.OUT)
        self.assertIsNone(self.conn.replies.deadline)

    def test_nonblocking_setup_failure_rejects_fd_before_registering_read_source(self):
        self.receiver._close(42)
        self.close.reset_mock()
        self.set_blocking.side_effect = OSError("invalid descriptor")
        self.receiver._add_conn(42)
        self.assertNotIn(42, self.receiver._conns)
        self.assertEqual({}, self.loop.sources)
        self.close.assert_called_once_with(42)

    def test_watch_or_timer_registration_failure_closes_pending_reply(self):
        for method in ("unix_fd_add_full", "timeout_add"):
            with self.subTest(method=method):
                self.receiver._add_conn(42)
                self.close.reset_mock()
                self.write.side_effect = BlockingIOError(errno.EAGAIN, "blocked")
                with patch.object(self.loop, method, side_effect=RuntimeError("source failed")):
                    self.assertFalse(self.dispatch_reply(spp.T_WELCOME)[0])
                self.close.assert_called_once_with(42)
                self.assertEqual({}, self.loop.sources)

    def test_expired_reply_blocks_new_reply_before_another_syscall(self):
        self.write.side_effect = BlockingIOError(errno.EAGAIN, "blocked")
        self.dispatch_reply(spp.T_WELCOME)
        calls = self.write.call_count
        self.now = self.conn.replies.deadline
        self.assertFalse(self.dispatch_reply(spp.T_PONG)[0])
        self.assertEqual(calls, self.write.call_count)
        self.close.assert_called_once_with(42)


if __name__ == "__main__":
    unittest.main()
