"""Protocol tests that run without a desktop IBus/BlueZ session."""
import importlib.util
import pathlib
import struct
import sys
import types
import unittest

gi = types.ModuleType("gi")
gi.require_version = lambda *_: None
gi.repository = types.ModuleType("gi.repository")
gi.repository.Gio = types.SimpleNamespace()
gi.repository.GLib = types.SimpleNamespace()
sys.modules.setdefault("gi", gi)
sys.modules.setdefault("gi.repository", gi.repository)

spec = importlib.util.spec_from_file_location("btyport_spp", pathlib.Path(__file__).with_name("btyport_spp.py"))
spp = importlib.util.module_from_spec(spec)
spec.loader.exec_module(spp)


def digest(data):
    value = 14695981039346656037
    for byte in data:
        value = ((value ^ byte) * 1099511628211) & 0xffffffffffffffff
    return value


class StagedTextTests(unittest.TestCase):
    def _establish(self, receiver, fd=1):
        conn = spp._Conn(fd)
        conn.handshake_complete = True
        receiver._conns[fd] = conn
        return conn

    def test_no_commit_no_callback_and_one_commit_one_result(self):
        committed, written = [], []
        receiver = spp.SppReceiver(lambda text: committed.append(text) or True)
        self._establish(receiver, 1)
        receiver._write = lambda fd, frame: written.append(frame) or True
        data = "中文".encode()
        self.assertTrue(receiver._dispatch(1, spp.T_TEXT_BEGIN, struct.pack(">IIQ", 7, len(data), digest(data))))
        self.assertTrue(receiver._dispatch(1, spp.T_TEXT_CHUNK, struct.pack(">II", 7, 0) + data))
        self.assertEqual([], committed)
        self.assertTrue(receiver._dispatch(1, spp.T_TEXT_COMMIT, struct.pack(">I", 7)))
        self.assertEqual(["中文"], committed)
        self.assertEqual((spp.T_TEXT_RESULT, struct.pack(">IB", 7, 0)),
                         (written[0][1], written[0][4:-1]))

    def test_wrong_hash_rejects_without_commit(self):
        committed = []
        receiver = spp.SppReceiver(lambda text: committed.append(text) or True)
        self._establish(receiver, 1)
        receiver._close = lambda fd: receiver._conns.pop(fd, None)
        data = b"hello"
        receiver._dispatch(1, spp.T_TEXT_BEGIN, struct.pack(">IIQ", 9, len(data), 0))
        receiver._dispatch(1, spp.T_TEXT_CHUNK, struct.pack(">II", 9, 0) + data)
        self.assertFalse(receiver._dispatch(1, spp.T_TEXT_COMMIT, struct.pack(">I", 9)))
        self.assertEqual([], committed)

    def test_key_action_rejected_when_edit_keys_capability_not_advertised(self):
        edits, written = [], []
        receiver = spp.SppReceiver(
            lambda text: True,
            on_edit_key=lambda action, count: edits.append((action, count)) or True,
        )
        self._establish(receiver, 1)
        receiver._write = lambda fd, frame: written.append(frame) or True
        receiver._close = lambda fd: receiver._conns.pop(fd, None)

        self.assertFalse(receiver._dispatch(1, spp.T_KEY_ACTION, struct.pack(">IBH", 1, spp.KEY_ACTION_BACKSPACE, 2)))
        self.assertNotIn(1, receiver._conns)
        self.assertEqual([], edits)
        self.assertEqual([], written)

    def test_key_action_executes_rejects_interleaved_and_closes_on_failure(self):
        edits, written = [], []
        allow = [True]
        receiver = spp.SppReceiver(
            lambda text: True,
            on_edit_key=lambda action, count: allow[0] and (edits.append((action, count)) or True),
            capabilities=spp.CAP_DEFAULT | spp.CAP_EDIT_KEYS,
        )
        self._establish(receiver, 1)
        receiver._write = lambda fd, frame: written.append(frame) or True
        receiver._close = lambda fd: receiver._conns.pop(fd, None)

        self.assertTrue(receiver._dispatch(1, spp.T_KEY_ACTION, struct.pack(">IBH", 0x89ABCDEF, spp.KEY_ACTION_BACKSPACE, 2)))
        self.assertTrue(receiver._dispatch(1, spp.T_KEY_ACTION, struct.pack(">IBH", 12, spp.KEY_ACTION_ENTER, 1)))
        self.assertEqual([(1, 2), (2, 1)], edits)
        self.assertEqual((spp.T_KEY_ACTION_RESULT, struct.pack(">IB", 0x89ABCDEF, 0)), (written[0][1], written[0][4:-1]))
        self.assertEqual((spp.T_KEY_ACTION_RESULT, struct.pack(">IB", 12, 0)), (written[1][1], written[1][4:-1]))

        data = b"hi"
        self.assertTrue(receiver._dispatch(1, spp.T_TEXT_BEGIN, struct.pack(">IIQ", 20, len(data), digest(data))))
        self.assertFalse(receiver._dispatch(1, spp.T_KEY_ACTION, struct.pack(">IBH", 21, 1, 1)))
        self.assertNotIn(1, receiver._conns)

        for bad_payload in (
            b"\x00" * 6,
            struct.pack(">IBH", 0, 1, 1),
            struct.pack(">IBH", 1, 3, 1),
            struct.pack(">IBH", 1, 1, 0),
            struct.pack(">IBH", 1, 1, spp.MAX_KEY_ACTION_COUNT + 1),
        ):
            self._establish(receiver, 2)
            self.assertFalse(receiver._dispatch(2, spp.T_KEY_ACTION, bad_payload))
            self.assertNotIn(2, receiver._conns)

        allow[0] = False
        self._establish(receiver, 3)
        self.assertFalse(receiver._dispatch(3, spp.T_KEY_ACTION, struct.pack(">IBH", 30, 1, 1)))
        self.assertNotIn(3, receiver._conns)
        self.assertEqual(2, len(written))

    def test_handshake_rejects_pre_hello_bad_hello_and_repeated_hello(self):
        written = []
        receiver = spp.SppReceiver(lambda text: True)
        receiver._write = lambda fd, frame: written.append(frame) or True
        receiver._close = lambda fd: receiver._conns.pop(fd, None)

        # Pre-HELLO TEXT_BEGIN closes without WELCOME.
        receiver._conns[1] = spp._Conn(1)
        data = b"hi"
        self.assertFalse(receiver._dispatch(1, spp.T_TEXT_BEGIN, struct.pack(">IIQ", 1, len(data), digest(data))))
        self.assertNotIn(1, receiver._conns)
        self.assertEqual([], written)

        # Malformed initial HELLO payloads close without WELCOME.
        bad_hellos = (
            b"\x01\x00",
            b"\x02\x00\x00",
            b"\x01\x01\x00",
            b"\x01\x00\x04",
            bytes([1, 0, 65]) + b"A" * 65,
            b"\x01\x00\x01\xff",
        )
        for bad in bad_hellos:
            receiver._conns[2] = spp._Conn(2)
            self.assertFalse(receiver._dispatch(2, spp.T_HELLO, bad))
            self.assertNotIn(2, receiver._conns)
        self.assertEqual([], written)

        # Valid HELLO succeeds once; repeated HELLO closes connection.
        receiver._conns[3] = spp._Conn(3)
        self.assertTrue(receiver._dispatch(3, spp.T_HELLO, b"\x01\x00\x00"))
        self.assertTrue(receiver._conns[3].handshake_complete)
        self.assertEqual(1, len(written))
        self.assertFalse(receiver._dispatch(3, spp.T_HELLO, b"\x01\x00\x00"))
        self.assertNotIn(3, receiver._conns)
        self.assertEqual(1, len(written))

    def test_sanitize_blocks_unicode_controls_and_preserves_safe_formats(self):
        self.assertEqual("a\nb\tc", spp._sanitize("a\nb\tc"))
        self.assertEqual("ab", spp._sanitize("a\rb"))
        self.assertEqual("ab", spp._sanitize("a\x85b"))
        self.assertEqual("ab", spp._sanitize("a\u2028b"))
        self.assertEqual("ab", spp._sanitize("a\u202eb"))
        self.assertEqual("ab", spp._sanitize("a\ufeffb"))
        self.assertEqual("\u200c\u200d", spp._sanitize("\u200c\u200d"))
        flag = "\U0001F3F4\U000E0067\U000E0062\U000E007F"
        self.assertEqual(flag, spp._sanitize(flag))

    def test_engine_edit_key_respects_surrounding_text_capability(self):
        class FakeEngine:
            def __init__(self):
                self.calls = []
            def delete_surrounding_text(self, offset, size):
                self.calls.append(("delete", offset, size))
            def forward_key_event(self, keyval, keycode, state):
                self.calls.append(("key", keyval, keycode, state))

        fake_ibus = types.SimpleNamespace(
            Engine=FakeEngine,
            Capabilite=types.SimpleNamespace(SURROUNDING_TEXT=32),
            KEY_BackSpace=0xFF08,
            KEY_Return=0xFF0D,
            ModifierType=types.SimpleNamespace(RELEASE_MASK=1 << 30),
        )
        prev_gi = sys.modules.get("gi")
        prev_repo = sys.modules.get("gi.repository")
        prev_spp = sys.modules.get("btyport_spp")
        try:
            gi_mod = types.ModuleType("gi")
            gi_mod.require_version = lambda *_: None
            repo_mod = types.ModuleType("gi.repository")
            repo_mod.Gio = types.SimpleNamespace()
            repo_mod.GLib = types.SimpleNamespace()
            repo_mod.IBus = fake_ibus
            gi_mod.repository = repo_mod
            sys.modules["gi"] = gi_mod
            sys.modules["gi.repository"] = repo_mod
            sys.modules["btyport_spp"] = spp
            from importlib.machinery import SourceFileLoader
            engine_path = pathlib.Path(__file__).with_name("btyport-engine")
            loader = SourceFileLoader("btyport_engine_mod", str(engine_path))
            mod = types.ModuleType("btyport_engine_mod")
            mod.__file__ = str(engine_path)
            loader.exec_module(mod)

            eng = mod.BTyPortEngine()
            eng.do_focus_in()
            eng.do_set_capabilities(32)
            self.assertTrue(mod.BTyPortEngine.edit_key(spp.KEY_ACTION_BACKSPACE, 3))
            self.assertTrue(mod.BTyPortEngine.edit_key(spp.KEY_ACTION_ENTER, 1))
            eng.do_set_capabilities(0)
            self.assertTrue(mod.BTyPortEngine.edit_key(spp.KEY_ACTION_BACKSPACE, 2))
            self.assertEqual([
                ("delete", -3, 3),
                ("key", 0xFF0D, 0, 0),
                ("key", 0xFF0D, 0, 1 << 30),
                ("key", 0xFF08, 0, 0),
                ("key", 0xFF08, 0, 1 << 30),
                ("key", 0xFF08, 0, 0),
                ("key", 0xFF08, 0, 1 << 30),
            ], eng.calls)
            eng.do_focus_out()
            self.assertFalse(mod.BTyPortEngine.edit_key(spp.KEY_ACTION_ENTER, 1))
        finally:
            if prev_gi is not None:
                sys.modules["gi"] = prev_gi
            if prev_repo is not None:
                sys.modules["gi.repository"] = prev_repo
            if prev_spp is not None:
                sys.modules["btyport_spp"] = prev_spp
            else:
                sys.modules.pop("btyport_spp", None)


if __name__ == "__main__":
    unittest.main()
