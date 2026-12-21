"""Exercise production codecs/receiver with the repository's shared golden wire corpus."""
import importlib.util
import pathlib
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
spec = importlib.util.spec_from_file_location("fixture_spp", pathlib.Path(__file__).with_name("btyport_spp.py"))
spp = importlib.util.module_from_spec(spec)
spec.loader.exec_module(spp)
ROOT = pathlib.Path(__file__).resolve().parents[2] / "protocol" / "fixtures"


def rows(file):
    return [line.split("\t") for line in (ROOT / file).read_text(encoding="utf-8").splitlines()
            if line and not line.startswith("#")]


def names(value):
    return [] if value == "-" else value.split(",")


def unhex(value):
    return b"" if value == "-" else bytes.fromhex(value)


FRAMES = {row[0]: (row[1], int(row[2], 16), unhex(row[3]), unhex(row[4])) for row in rows("frames.tsv")}


class SharedProtocolTests(unittest.TestCase):
    def test_shared_wire_roundtrip_and_one_byte_fragmentation(self):
        for name, (kind, type_, payload, wire) in FRAMES.items():
            with self.subTest(name=name):
                # Linux intentionally ignores TOUCH/CONTROL/RESPONSE, but framing stays interoperable.
                if hasattr(spp, "T_" + kind):
                    self.assertEqual(type_, getattr(spp, "T_" + kind))
                self.assertEqual(wire, spp._build_frame(type_, payload))
                conn, parsed = spp._Conn(1), []
                for byte in wire:
                    conn.buf.append(byte)
                    parsed.extend(conn.take_frames())
                self.assertEqual([(type_, payload)], parsed)
                self.assertEqual(bytearray(), conn.buf)

    def test_shared_bad_wire_rejects_corruption_but_waits_for_remaining_bytes(self):
        for name, wire, outcome in rows("wire-errors.tsv"):
            with self.subTest(name=name):
                conn = spp._Conn(1)
                conn.buf.extend(unhex(wire))
                if outcome == "reject":
                    with self.assertRaises(spp._FrameError):
                        conn.take_frames()
                else:
                    self.assertEqual("pending", outcome)
                    self.assertEqual([], conn.take_frames())
                    self.assertEqual(unhex(wire), conn.buf)

    def test_shared_sessions_commit_exactly_once_and_never_acknowledge_rejection(self):
        for row in rows("sessions.tsv"):
            name, inputs, _, _, _, text_hex, replies, outcome = row
            with self.subTest(name=name):
                committed, written = [], []
                receiver = spp.SppReceiver(lambda text: committed.append(text.encode("utf-8").hex().upper()) or True)
                conn = spp._Conn(1)
                receiver._conns[1] = conn
                receiver._write = lambda fd, wire: written.append(wire) or True
                receiver._close = lambda fd: receiver._conns.pop(fd, None)
                accepted = True
                # Use the real buffered parser, including frame boundaries split across reads.
                for frame_name in names(inputs):
                    for byte in FRAMES[frame_name][3]:
                        conn.buf.append(byte)
                        for type_, payload in conn.take_frames():
                            accepted = receiver._dispatch(1, type_, payload)
                        if not accepted:
                            break
                    if not accepted:
                        break
                self.assertEqual(outcome == "open", accepted)
                self.assertEqual(names(text_hex), committed)
                expected = [FRAMES["welcome_linux" if key == "welcome" else key][3] for key in names(replies)]
                self.assertEqual(expected, written)
                self.assertEqual(outcome == "open", 1 in receiver._conns)


if __name__ == "__main__":
    unittest.main()
