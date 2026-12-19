#!/usr/bin/env python3
"""Tests for es-probe-stream.py + lz4_block.py.

The decoder script has a hyphen in its name (``es-probe-stream.py``),
so it cannot be imported normally; it is loaded with the
SourceFileLoader pattern (kept from the lead's fix) and re-exported
as ``es_probe_stream``.  ``feed.py`` is loaded the same way, under a
throwaway name, only inside the integration test.

Record fixtures are produced by the *independent* encoder below,
written from the P1 wire-format spec in this file (ULEB128, zigzag,
str-u8, and a literals-only encoding in the LZ4 prepend-size format) --
not by calling production encoders -- so an encoder/decoder pair
sharing the same misunderstanding cannot pass together.  The LZ4
decoder is additionally pinned by hand-built match vectors computed
by hand from the LZ4 block spec.  If the real S20 capture
(``s20-probe-live.bin``) sits next to this file, a whole-capture
integration test decodes it end to end; otherwise that test skips.

Run from this folder:  python3 -m unittest -v test_es_probe_stream
"""

import importlib.machinery
import importlib.util
import json
import os
import struct
import sys
import tempfile
import unittest
from io import BytesIO

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)


def _load_module(name, filename):
    """Load a (possibly hyphenated) source file as a module."""
    loader = importlib.machinery.SourceFileLoader(
        name, os.path.join(HERE, filename))
    spec = importlib.util.spec_from_loader(name, loader)
    mod = importlib.util.module_from_spec(spec)
    loader.exec_module(mod)
    return mod


lz4_mod = _load_module("lz4_block_under_test", "lz4_block.py")
sys.modules.setdefault("lz4_block", lz4_mod)
probe = _load_module("es_probe_stream", "es-probe-stream.py")
sys.modules["es_probe_stream"] = probe

STREAM_MAGIC = probe.STREAM_MAGIC
DeltaAccumulator = probe.DeltaAccumulator
decode_unsigned_varint = probe.decode_unsigned_varint
decode_signed_zigzag_varint = probe.decode_signed_zigzag_varint
decode_record = probe.decode_record
process_stream = probe.process_stream
RingFileParser = probe.RingFileParser
convert_to_event = probe.convert_to_event
KIND_MAP = probe.KIND_MAP
lz4_block_decompress = lz4_mod.lz4_block_decompress
lz4_block_compress_literals = lz4_mod.lz4_block_compress_literals

LIVE_BIN = os.path.join(HERE, "s20-probe-live.bin")


# ---------------------------------------------------------------------------
# Independent encoder, from the spec (no production code used).
# ---------------------------------------------------------------------------

def enc_uleb(value):
    if value < 0:
        raise ValueError("uleb of negative")
    out = bytearray()
    while True:
        byte = value & 0x7F
        value >>= 7
        if value:
            out.append(byte | 0x80)
        else:
            out.append(byte)
            return bytes(out)


def enc_zigzag(value):
    # 0->0, -1->1, 1->2, -2->3, 2->4 ...
    return enc_uleb(value * 2 if value >= 0 else -value * 2 - 1)


def enc_str(text):
    raw = text.encode('utf-8')[:255]
    return bytes([len(raw)]) + raw


def lz4_literals_independent(data):
    """Wire payload: LE u32 size + one literals-only LZ4 sequence."""
    out = bytearray(struct.pack('<I', len(data)))
    if not data:
        return bytes(out) + b'\x00'
    n = len(data)
    if n < 15:
        out.append(n << 4)
    else:
        out.append(0xF0)
        rem = n - 15
        while rem >= 255:
            out.append(255)
            rem -= 255
        out.append(rem)
    out.extend(data)
    return bytes(out)


def lz4_literals_decode_independent(payload):
    """Decode a literals-only wire payload the slow, obvious way."""
    (size,) = struct.unpack('<I', payload[:4])
    body = payload[4:]
    out = bytearray()
    pos = 0
    while pos < len(body):
        token = body[pos]
        pos += 1
        lit = token >> 4
        if lit == 15:
            while True:
                ext = body[pos]
                pos += 1
                lit += ext
                if ext != 255:
                    break
        out.extend(body[pos:pos + lit])
        pos += lit
        break  # literals-only encoder emits exactly one sequence (+ maybe \x00)
    if len(out) != size:
        raise AssertionError("independent decoder size mismatch")
    return bytes(out)


def enc_cpu(used_deltas, idle_deltas, freqs_khz):
    out = bytearray([1, len(used_deltas)])
    for u, i in zip(used_deltas, idle_deltas):
        out += enc_uleb(u)
        out += enc_uleb(i)
    out.append(len(freqs_khz))
    for f in freqs_khz:
        out += enc_uleb(f)
    return bytes(out)


def enc_threads(pid, threads):
    out = bytearray([2])
    out += enc_zigzag(pid)
    out.append(len(threads))
    for tid, ut, st in threads:
        out += enc_uleb(tid) + enc_uleb(ut) + enc_uleb(st)
    return bytes(out)


def enc_mem(avail_d, free_d, swapfree_d):
    return bytes([3]) + enc_zigzag(avail_d) + enc_zigzag(free_d) \
        + enc_zigzag(swapfree_d)


def enc_pressure(entries):
    """entries: dict name->(avg10, avg60, avg300, total_us)."""
    bits = {"cpu": 1, "mem": 2, "io": 4}
    mask = 0
    for name in entries:
        mask |= bits[name]
    out = bytearray([4, mask])
    for name in ("cpu", "mem", "io"):
        if name in entries:
            for v in entries[name]:
                out += enc_uleb(v)
    return bytes(out)


def enc_kills(delta):
    return bytes([5]) + enc_uleb(delta)


def enc_gpu(percent, busy_ms):
    return bytes([6, 1]) + enc_uleb(percent) + enc_uleb(busy_ms)


def enc_gpu_unavailable():
    return bytes([6, 0])


def enc_thermal(zones):
    out = bytearray([7, len(zones)])
    for idx, typ, temp_delta in zones:
        out += enc_uleb(idx) + enc_str(typ) + enc_zigzag(temp_delta)
    return bytes(out)


def enc_net(ifaces):
    out = bytearray([8, len(ifaces)])
    for name, rxb, txb, rxp, txp in ifaces:
        out += enc_str(name)
        for v in (rxb, txb, rxp, txp):
            out += enc_uleb(v)
    return bytes(out)


_FRAG_ORDER = ["reasm_oks", "reasm_fails", "frag_oks", "frag_fails"]


def enc_frag(deltas):
    out = bytearray([9])
    mask = 0
    body = bytearray()
    for bit, name in enumerate(_FRAG_ORDER):
        if name in deltas:
            mask |= 1 << bit
            body += enc_uleb(deltas[name])
    out.append(mask)
    out += body
    return bytes(out)


def enc_proc(started_pids, ended_pids, started_truncated=0, ended_truncated=0):
    out = bytearray([10])
    out += enc_uleb(len(started_pids)) + enc_uleb(started_truncated)
    out += enc_uleb(len(ended_pids)) + enc_uleb(ended_truncated)
    for pid in started_pids:
        out += enc_uleb(pid)
    for pid in ended_pids:
        out += enc_uleb(pid)
    return bytes(out)


def enc_touch(delta):
    return bytes([11, 1]) + enc_uleb(delta)


def enc_touch_unavailable(err_kind):
    return bytes([11, 0, err_kind])


def enc_self(ut_d, st_d, rss_kb, missed_d, starved):
    return bytes([12]) + enc_uleb(ut_d) + enc_uleb(st_d) \
        + enc_uleb(rss_kb) + enc_uleb(missed_d) + bytes([starved])


def enc_perfetto(state, detail):
    return bytes([13, state]) + enc_str(detail)


def enc_meta(model, version, android):
    return bytes([14]) + enc_str(model) + enc_str(version) + enc_str(android)


def make_batch(seq, ts_mono_ms, record_bytes_list, payload=None):
    if payload is None:
        payload = lz4_literals_independent(b''.join(record_bytes_list))
    header = struct.pack('>IIQI', STREAM_MAGIC, seq, ts_mono_ms, len(payload))
    return header + payload


def make_stream(batch_specs):
    """batch_specs: list of (seq, ts, [record_bytes, ...]) or raw bytes."""
    out = BytesIO()
    for spec in batch_specs:
        if isinstance(spec, bytes):
            out.write(spec)
        else:
            seq, ts, records = spec
            out.write(make_batch(seq, ts, records))
    out.seek(0)
    return out


def decode_two(accum, first_bytes, second_bytes):
    """Decode two records back-to-back into one accumulator."""
    data = first_bytes + second_bytes
    rec1, pos = decode_record(data, 0, accum)
    rec2, end = decode_record(data, pos, accum)
    assert end == len(data), (end, len(data))
    return rec1, rec2


# ---------------------------------------------------------------------------
# LZ4.
# ---------------------------------------------------------------------------

class TestLZ4Block(unittest.TestCase):

    def test_empty_block(self):
        self.assertEqual(lz4_block_decompress(lz4_block_compress_literals(b'')), b'')
        self.assertEqual(lz4_block_decompress(lz4_literals_independent(b'')), b'')

    def test_single_byte(self):
        self.assertEqual(lz4_block_decompress(lz4_block_compress_literals(b'x')), b'x')

    def test_short_string(self):
        data = b'hello world, this is a test'
        self.assertEqual(lz4_block_decompress(lz4_block_compress_literals(data)), data)
        self.assertEqual(lz4_block_decompress(lz4_literals_independent(data)), data)

    def test_literal_length_boundaries(self):
        # 15 = in-token max; 16 needs extension; 269/270/271 straddle
        # the first 255 extension byte; 512/1000 span several.
        for n in (14, 15, 16, 254, 255, 256, 269, 270, 271, 512, 1000):
            data = bytes((i * 7 + 3) & 0xFF for i in range(n))
            with self.subTest(n=n):
                self.assertEqual(
                    lz4_block_decompress(lz4_block_compress_literals(data)), data)
                self.assertEqual(
                    lz4_block_decompress(lz4_literals_independent(data)), data)
                # Production encoder read by the independent decoder.
                self.assertEqual(
                    lz4_literals_decode_independent(
                        lz4_block_compress_literals(data)), data)

    def test_all_byte_values(self):
        data = bytes(range(256))
        self.assertEqual(lz4_block_decompress(lz4_literals_independent(data)), data)

    def test_hand_match_vector_abcd(self):
        # By hand: token 0x44 (lit 4, match code 4 => match len 8),
        # literals 'abcd', offset 4 => 'abcd' + 'abcdabcd' = 12 bytes.
        payload = struct.pack('<I', 12) + b'\x44abcd\x04\x00'
        self.assertEqual(lz4_block_decompress(payload), b'abcdabcdabcd')

    def test_hand_match_vector_extended_length_after_offset(self):
        # By hand: token 0x1F (lit 1, match code 15), literal 'x',
        # offset 1, *then* match-length extension 10.
        # match len = 15 + 4 + 10 = 29 => 30 x's total.  Reading the
        # extension before the offset (the old bug) gives 20 bytes.
        payload = struct.pack('<I', 30) + b'\x1fx\x01\x00\x0a'
        self.assertEqual(lz4_block_decompress(payload), b'x' * 30)

    def test_match_length_code_zero_is_a_match(self):
        # Token 0x10: lit 1, match code 0 => match len 4 (not "no
        # match"): 'x' + 4 copies from offset 1 = 5 x's.
        payload = struct.pack('<I', 5) + b'\x10x\x01\x00'
        self.assertEqual(lz4_block_decompress(payload), b'x' * 5)

    def test_prepended_size_mismatch_raises(self):
        payload = struct.pack('<I', 999) + b'\x10x'
        with self.assertRaises(ValueError):
            lz4_block_decompress(payload)

    def test_offset_zero_and_past_history_raise(self):
        with self.assertRaises(ValueError):
            lz4_block_decompress(struct.pack('<I', 9) + b'\x14abcd\x00\x00')
        with self.assertRaises(ValueError):
            lz4_block_decompress(struct.pack('<I', 9) + b'\x14abcd\x05\x00')

    def test_truncated_literal_raises(self):
        with self.assertRaises(ValueError):
            lz4_block_decompress(struct.pack('<I', 10) + b'\x50ab')

    def test_raw_block_api(self):
        raw = lz4_literals_independent(b'rawdata')[4:]
        self.assertEqual(
            lz4_mod.lz4_block_decompress(raw, is_stream=False,
                                         expected_size=7), b'rawdata')


class TestVarintDecoding(unittest.TestCase):

    def test_small_unsigned(self):
        for value in range(128):
            decoded, pos = decode_unsigned_varint(bytes([value]), 0)
            self.assertEqual((decoded, pos), (value, 1))

    def test_medium_unsigned_roundtrip(self):
        for value in (128, 255, 256, 16383, 16384, 2**32, 2**63 - 1, 2**64 - 1):
            data = enc_uleb(value)
            decoded, pos = decode_unsigned_varint(data, 0)
            self.assertEqual(decoded, value)
            self.assertEqual(pos, len(data))

    def test_zigzag_roundtrip(self):
        for val in (0, 1, -1, 2, -2, 100, -100, 127, -128, 1000000, -1000000,
                    2**40, -(2**40)):
            data = enc_zigzag(val)
            decoded, pos = decode_signed_zigzag_varint(data, 0)
            self.assertEqual(decoded, val, "zigzag failed for %r" % val)
            self.assertEqual(pos, len(data))

    def test_varint_at_offset_and_truncation(self):
        data = b'\x99' + enc_uleb(300)
        decoded, pos = decode_unsigned_varint(data, 1)
        self.assertEqual((decoded, pos), (300, len(data)))
        with self.assertRaises(ValueError):
            decode_unsigned_varint(b'\x80', 0)


# ---------------------------------------------------------------------------
# Record kinds 1-14 roundtrips (independent encoder -> decoder,
# two records into one accumulator to prove delta reconstruction).
# ---------------------------------------------------------------------------

class TestKindRoundtrips(unittest.TestCase):

    def test_kind_map_covers_1_to_14(self):
        self.assertEqual(sorted(KIND_MAP), list(range(1, 15)))

    def test_cpu(self):
        accum = DeltaAccumulator()
        r1, r2 = decode_two(
            accum,
            enc_cpu([100, 0], [900, 1000], [1800000, 2400000]),
            enc_cpu([5, 7], [3, 0], [1999000, 2400000]))
        self.assertEqual(r1['_kind_number'], 1)
        self.assertEqual(r1['per_core_used'], [100, 0])
        self.assertEqual(r1['per_core_idle'], [900, 1000])
        self.assertEqual(r1['khz'], [1800000, 2400000])
        self.assertEqual(r1['mhz'], [1800, 2400])
        self.assertEqual(r2['per_core_used'], [105, 7])
        self.assertEqual(r2['per_core_idle'], [903, 1000])
        self.assertEqual(r2['per_core_used_delta'], [5, 7])
        self.assertEqual(r2['mhz'], [1999, 2400])

    def test_threads(self):
        accum = DeltaAccumulator()
        r1, r2 = decode_two(
            accum,
            enc_threads(4474, [(4474, 295, 70), (4478, 0, 0)]),
            enc_threads(4474, [(4474, 10, 5), (4479, 3, 1)]))
        self.assertEqual(r1['pid'], 4474)
        self.assertEqual(r1['threads'][0]['utime'], 295)
        self.assertEqual(r1['threads'][0]['stime'], 70)
        self.assertEqual(r2['threads'][0]['utime'], 305)
        self.assertEqual(r2['threads'][0]['stime'], 75)
        # A thread first seen in batch 2 accumulates from zero.
        self.assertEqual(r2['threads'][1]['utime'], 3)

    def test_mem_zigzag_deltas(self):
        accum = DeltaAccumulator()
        r1, r2 = decode_two(accum, enc_mem(2084556, 963496, 1708436),
                            enc_mem(-100, 50, 0))
        self.assertEqual(r1['avail_kb'], 2084556)
        self.assertEqual(r2['avail_kb'], 2084456)
        self.assertEqual(r2['free_kb'], 963546)
        self.assertEqual(r2['swapfree_kb'], 1708436)
        self.assertEqual(r2['avail_delta_kb'], -100)

    def test_pressure_absolute(self):
        accum = DeltaAccumulator()
        r1, r2 = decode_two(
            accum,
            enc_pressure({"cpu": (2870, 2690, 4840, 24014579666),
                          "io": (0, 10, 140, 1967263944)}),
            enc_pressure({"mem": (5, 6, 7, 902490097)}))
        self.assertEqual(r1['mask'], 0b101)
        self.assertEqual(r1['cpu']['total_us'], 24014579666)
        self.assertNotIn('mem', r1)
        self.assertEqual(r2['mem']['avg300_millipercent'], 7)
        # total_us is absolute on the wire, not accumulated.
        self.assertEqual(r2['mem']['total_us'], 902490097)
        self.assertEqual(accum.pressure['cpu']['total_us'], 24014579666)

    def test_kills(self):
        accum = DeltaAccumulator()
        r1, r2 = decode_two(accum, enc_kills(0), enc_kills(3))
        self.assertEqual((r1['oom_kills'], r1['oom_kill_delta']), (0, 0))
        self.assertEqual((r2['oom_kills'], r2['oom_kill_delta']), (3, 3))

    def test_gpu_available_and_unavailable(self):
        accum = DeltaAccumulator()
        r1, r2 = decode_two(accum, enc_gpu(42, 12345), enc_gpu_unavailable())
        self.assertEqual(r1, {**r1, 'percent': 42})
        self.assertTrue(r1['available'])
        self.assertEqual(r1['busy_ms'], 12345)
        # busy_ms is treated as an absolute wire value (see decoder
        # docstring: the live capture has one 0/0 record, which
        # cannot distinguish absolute from delta).
        self.assertEqual(accum.gpu_busy_ms, 12345)
        self.assertFalse(r2['available'])
        self.assertEqual(r2['status'], 0)

    def test_thermal(self):
        accum = DeltaAccumulator()
        r1, r2 = decode_two(
            accum,
            enc_thermal([(0, 'cpuss-0-usr', 39500), (85, 'battery', 34400)]),
            enc_thermal([(0, 'cpuss-0-usr', -1500), (9, 'new-zone', -273000)]))
        self.assertEqual(r1['zones'][0]['temp_millic'], 39500)
        self.assertEqual(r2['zones'][0]['temp_millic'], 38000)
        # Unavailable-sensor sentinel (-273000 millic) accumulates as-is.
        self.assertEqual(r2['zones'][1]['temp_millic'], -273000)
        self.assertEqual(accum.thermal_type[9], 'new-zone')

    def test_net(self):
        accum = DeltaAccumulator()
        r1, r2 = decode_two(
            accum,
            enc_net([('wlan0', 6827790736, 6251071863, 18711045, 19994536),
                     ('lo', 100, 100, 2, 2)]),
            enc_net([('wlan0', 5318, 14160, 41, 47)]))
        self.assertEqual(r1['ifaces'][0]['rx_bytes'], 6827790736)
        self.assertEqual(r2['ifaces'][0]['rx_bytes'], 6827790736 + 5318)
        self.assertEqual(r2['ifaces'][0]['tx_pkts'], 19994536 + 47)
        self.assertEqual(r2['ifaces'][0]['rx_bytes_delta'], 5318)
        self.assertEqual(accum.net['lo'][0], 100)

    def test_frag_mask_subset(self):
        accum = DeltaAccumulator()
        r1, r2 = decode_two(
            accum,
            enc_frag({"reasm_oks": 106, "reasm_fails": 1,
                      "frag_oks": 3368, "frag_fails": 0}),
            enc_frag({"frag_oks": 5}))
        self.assertEqual(r1['mask'], 15)
        self.assertEqual(r1['reasm_oks'], 106)
        self.assertEqual(r2['frag_oks'], 3373)
        self.assertEqual(r2['frag_oks_delta'], 5)
        self.assertNotIn('reasm_oks', r2)

    def test_proc(self):
        accum = DeltaAccumulator()
        r1, r2 = decode_two(
            accum,
            enc_proc([], []),
            enc_proc([12425, 12426], [12401], started_truncated=2,
                     ended_truncated=1))
        self.assertEqual(r1['started_emitted'], 0)
        self.assertEqual(r2['started_pids'], [12425, 12426])
        self.assertEqual(r2['ended_pids'], [12401])
        self.assertEqual(r2['started_truncated'], 2)
        self.assertEqual(r2['started_emitted_total'], 2)
        self.assertEqual(r2['ended_truncated_total'], 1)

    def test_touch(self):
        accum = DeltaAccumulator()
        r1, r2 = decode_two(accum, enc_touch(0), enc_touch(7))
        self.assertEqual((r1['touches'], r1['touch_delta']), (0, 0))
        self.assertEqual((r2['touches'], r2['touch_delta']), (7, 7))
        accum2 = DeltaAccumulator()
        rec, pos = decode_record(enc_touch_unavailable(3), 0, accum2)
        self.assertFalse(rec['available'])
        self.assertEqual(rec['err_kind'], 3)
        self.assertEqual(pos, 3)

    def test_self(self):
        accum = DeltaAccumulator()
        r1, r2 = decode_two(accum,
                            enc_self(0, 10, 752, 0, 0),
                            enc_self(1, 5, 800, 2, 1))
        self.assertEqual(r1['rss_kb'], 752)
        self.assertEqual((r1['utime'], r1['stime']), (0, 10))
        self.assertEqual((r2['utime'], r2['stime']), (1, 15))
        self.assertEqual(r2['rss_kb'], 800)  # absolute, not accumulated
        self.assertEqual(r2['missed'], 2)
        self.assertEqual(r2['starved'], 1)

    def test_perfetto_state(self):
        accum = DeltaAccumulator()
        rec, pos = decode_record(enc_perfetto(2, 'tracing started'), 0, accum)
        self.assertEqual(rec['_kind_number'], 13)
        self.assertEqual(rec['state'], 2)
        self.assertEqual(rec['detail'], 'tracing started')
        self.assertEqual(pos, len(enc_perfetto(2, 'tracing started')))

    def test_meta_and_str_truncation(self):
        accum = DeltaAccumulator()
        rec, _ = decode_record(enc_meta('KONA', 'unknown', 'unknown'), 0, accum)
        self.assertEqual(rec['device_model'], 'KONA')
        self.assertEqual(rec['android_release'], 'unknown')
        # str-u8: multibyte utf8 counted in bytes; >255 truncated by encoder.
        long_model = 'pi-\u03c0-' + 'x' * 300
        rec, _ = decode_record(enc_meta(long_model, 'v1', '14'), 0,
                               DeltaAccumulator())
        self.assertEqual(len(rec['device_model'].encode('utf-8')), 255)


class TestUnknownKind(unittest.TestCase):

    def test_unknown_record_raw_hex(self):
        accum = DeltaAccumulator()
        data = bytes([99, 0xDE, 0xAD, 0xBE, 0xEF])
        rec, pos = decode_record(data, 0, accum)
        self.assertEqual(rec['_kind_number'], 99)
        self.assertEqual(rec['kind_raw'], 99)
        self.assertTrue(rec['raw_hex'].startswith('63deadbeef'))
        self.assertEqual(pos, len(data))  # rest of batch skipped

    def test_unknown_kind_does_not_kill_stream(self):
        errors = []
        stream = make_stream([
            (0, 1000, [enc_mem(10, 20, 30)]),
            (1, 1100, [bytes([99, 1, 2, 3])]),
            (2, 1200, [enc_mem(1, 1, 1)]),
        ])
        events = process_stream(stream, errors=errors)
        self.assertEqual(errors, [])
        kinds = [e['kind'] for e in events]
        self.assertEqual(kinds, ['mem', 'unknown_99', 'mem'])
        unknown = events[1]
        self.assertTrue(unknown['hot'])
        self.assertIn('raw_hex', unknown)
        # Third batch still decoded, delta still applied across the gap batch.
        self.assertEqual(events[2]['avail_kb'], 11)


# ---------------------------------------------------------------------------
# Stream-level behaviour.
# ---------------------------------------------------------------------------

class TestSequenceGaps(unittest.TestCase):

    def test_monotonic_sequence_no_gap(self):
        stream = make_stream([(s, 1000 + s * 100, [enc_mem(s, s, s)])
                              for s in range(3)])
        events = process_stream(stream)
        self.assertEqual([e['kind'] for e in events], ['mem'] * 3)
        self.assertEqual([e['seq'] for e in events], [0, 1, 2])

    def test_gap_detection_ordered_before_batch(self):
        stream = make_stream([
            (0, 1000, [enc_mem(1, 1, 1)]),
            (3, 1300, [enc_mem(1, 1, 1)]),
        ])
        events = process_stream(stream)
        kinds = [e['kind'] for e in events]
        self.assertEqual(kinds, ['mem', 'gap', 'mem'])
        gap = events[1]
        self.assertEqual(gap['missing'], 2)
        self.assertEqual(gap['seq'], 1)
        self.assertEqual(gap['got_seq'], 3)
        self.assertTrue(gap['hot'])

    def test_sequence_wrapping_no_gap(self):
        seqs = [0xFFFFFFFE, 0xFFFFFFFF, 0, 1]
        stream = make_stream([(s, 1000 + i, [enc_mem(1, 1, 1)])
                              for i, s in enumerate(seqs)])
        events = process_stream(stream)
        self.assertNotIn('gap', [e['kind'] for e in events])
        self.assertEqual([e['seq'] for e in events], seqs)

    def test_bad_lz4_batch_skipped_next_batch_decodes(self):
        bad_payload = struct.pack('<I', 999) + b'\x10x'
        bad_batch = make_batch(1, 1100, [], payload=bad_payload)
        stream = make_stream([
            (0, 1000, [enc_mem(10, 0, 0)]),
            bad_batch,
            (2, 1200, [enc_mem(5, 0, 0)]),
        ])
        errors = []
        events = process_stream(stream, errors=errors)
        self.assertEqual([e['kind'] for e in events], ['mem', 'mem'])
        self.assertEqual(events[1]['avail_kb'], 15)
        self.assertEqual(len(errors), 1)
        self.assertEqual(errors[0]['stage'], 'lz4')
        self.assertEqual(errors[0]['seq'], 1)

    def test_truncated_payload_records_error_not_crash(self):
        good = make_batch(0, 1000, [enc_mem(1, 2, 3)])
        truncated = good + struct.pack('>IIQI', STREAM_MAGIC, 1, 1100, 500) + b'\x00\x00'
        errors = []
        events = process_stream(BytesIO(truncated), errors=errors)
        self.assertEqual(len(events), 1)
        self.assertEqual(errors[-1]['stage'], 'payload')

    def test_bad_magic_first_header_raises(self):
        with self.assertRaises(ValueError):
            process_stream(BytesIO(b'NOPE' + b'\x00' * 30))


class TestRingWrapParsing(unittest.TestCase):

    def _ring(self, batches, wrap=1):
        header = struct.pack('>IIIII', STREAM_MAGIC, 1, 4096, 100, wrap)
        return header + b''.join(batches)

    def test_simple_ring_file(self):
        ring = self._ring([make_batch(1, 1000, [enc_mem(5, 6, 7)])])
        parser = RingFileParser(ring)
        self.assertEqual(parser.parse_header()['format'], 'ring')
        self.assertEqual(parser.parse_header()['capacity'], 4096)
        records = parser.parse_records()
        self.assertEqual(len(records), 1)
        self.assertEqual(records[0]['seq'], 1)
        self.assertEqual(records[0]['records'][0]['avail_kb'], 5)
        self.assertEqual(parser.errors, [])

    def test_empty_ring_file(self):
        parser = RingFileParser(struct.pack('>IIIII', STREAM_MAGIC, 1, 4096, 0, 0))
        self.assertEqual(parser.parse_records(), [])

    def test_ring_accumulator_persists_across_batches(self):
        ring = self._ring([
            make_batch(1, 1000, [enc_mem(100, 0, 0)]),
            make_batch(2, 1100, [enc_mem(23, 0, 0)]),
        ])
        records = RingFileParser(ring).parse_records()
        self.assertEqual(records[1]['records'][0]['avail_kb'], 123)

    def test_plain_stream_parses_as_stream(self):
        data = make_batch(0, 508, [enc_meta('KONA', 'unknown', 'unknown'),
                                   enc_mem(1, 2, 3)]) \
            + make_batch(1, 1500, [enc_mem(1, 1, 1)])
        parser = RingFileParser(data)
        self.assertEqual(parser.parse_header()['format'], 'stream')
        records = parser.parse_records()
        self.assertEqual([r['seq'] for r in records], [0, 1])
        self.assertEqual(records[1]['records'][0]['avail_kb'], 2)


# ---------------------------------------------------------------------------
# feed.py integration.
# ---------------------------------------------------------------------------

class TestFeedIntegration(unittest.TestCase):

    def test_convert_event_shape(self):
        event = convert_to_event({
            "_kind_number": 1, "ncore": 4,
            "per_core_used": [100, 105, 98, 102],
            "per_core_idle": [10000, 9995, 10002, 9998],
            "khz": [1800000, 1800000, 2000000, 2000000],
        }, 1000000, seq=7)
        for field in ('t', 'src', 'kind', 'text', 'seq', 'ts_mono_ms'):
            self.assertIn(field, event)
        self.assertEqual(event['src'], 'probe')
        self.assertEqual(event['kind'], 'cpu')
        self.assertEqual(event['t'], 1000.0)
        self.assertEqual(event['mhz'], [1800, 1800, 2000, 2000])

    def test_convert_event_without_seq_arg(self):
        # Older callers passed only (rec, ts_mono_ms).
        event = convert_to_event({"_kind_number": 3, "avail_kb": 1,
                                  "free_kb": 2, "swapfree_kb": 3}, 5000)
        self.assertEqual(event['kind'], 'mem')
        self.assertNotIn('seq', event)

    def test_json_serialization(self):
        event = convert_to_event({
            "_kind_number": 3, "avail_kb": 1000000, "free_kb": 800000,
            "swapfree_kb": 200000}, 1000000, seq=0)
        parsed = json.loads(json.dumps(event, ensure_ascii=False))
        self.assertEqual(parsed['kind'], 'mem')

    def test_decoded_lines_pipe_through_actual_feed_py(self):
        feed_path = os.path.join(HERE, 'feed.py')
        if not os.path.exists(feed_path):
            self.skipTest('feed.py not attached next to the test')
        feed = _load_module('feed_under_test', 'feed.py')

        stream = make_stream([
            (0, 508, [enc_meta('KONA', 'unknown', 'unknown'),
                      enc_cpu([100, 200], [900, 800], [1800000, 900000]),
                      enc_mem(2084556, 963496, 1708436),
                      enc_self(0, 10, 752, 0, 0)]),
            (1, 1790, [enc_mem(-100, 0, 0),
                       enc_thermal([(0, 'cpuss-0-usr', 39500)]),
                       enc_net([('wlan0', 1000, 2000, 3, 4)]),
                       enc_touch(2)]),
        ])
        lines = [json.dumps(e, ensure_ascii=False)
                 for e in process_stream(stream)]
        events = [json.loads(line) for line in lines]

        tmp_base = os.path.join(HERE, 'tmp')
        tmp_dir = tempfile.mkdtemp(dir=tmp_base if os.path.isdir(tmp_base)
                                   else HERE)
        old_feed_file = feed.FEED[0]
        try:
            feed.FEED[0] = os.path.join(tmp_dir, 'feed.txt')
            feed.ST['folder'] = None
            for ev in events:
                core = {k: ev.pop(k) for k in ('t', 'src', 'kind', 'text')}
                hot = bool(ev.pop('hot', False))
                # Exactly what a collector shim does with our JSON line:
                feed.emit(core['src'], core['kind'], core['text'],
                          t=core['t'], hot=hot, **ev)
            self.assertEqual(len(feed.EV), len(events))
            for stored, ev in zip(feed.EV, [json.loads(l) for l in lines]):
                for field in ('t', 'src', 'kind', 'text'):
                    self.assertIn(field, stored)
                self.assertIsInstance(stored['t'], (int, float))
                self.assertIsInstance(stored['text'], str)
                self.assertLessEqual(len(stored['text']), 600)
                self.assertEqual(stored['kind'], ev['kind'])
                self.assertEqual(stored['src'], ev['src'])
            # Extra decoded fields survive as feed.emit **data.
            by_kind = {e['kind']: e for e in feed.EV}
            self.assertEqual(by_kind['mem']['seq'], 1)
            self.assertEqual(by_kind['self']['rss_kb'], 752)
            self.assertEqual(by_kind['meta']['device_model'], 'KONA')
            self.assertEqual(by_kind['cpu']['mhz'], [1800, 900])

            # feed.finish() (timeline/summary writer) accepts them too.
            folder = os.path.join(tmp_dir, 'call')
            os.makedirs(folder)
            feed.ST['t0'] = feed.EV[0]['t']
            feed.ST['end'] = feed.EV[-1]['t']
            feed.finish(folder, [dict(e) for e in feed.EV])
            with open(os.path.join(folder, 'timeline.jsonl')) as fh:
                written = [json.loads(l) for l in fh]
            self.assertEqual(len(written), len(events))
            self.assertTrue(os.path.exists(
                os.path.join(folder, 'summary.txt')))
        finally:
            feed.FEED[0] = old_feed_file
            import shutil
            shutil.rmtree(tmp_dir, ignore_errors=True)


class TestCompleteDecoder(unittest.TestCase):

    def test_full_stream_multi_record_batches(self):
        stream = make_stream([
            (0, 1000, [enc_meta('KONA', 'unknown', 'unknown'),
                       enc_cpu([10], [90], [1000000]),
                       enc_mem(1000, 500, 200),
                       enc_self(1, 2, 512, 0, 0)]),
            (1, 2000, [enc_cpu([5], [95], [1100000]),
                       enc_mem(-250, 0, 10),
                       enc_self(1, 1, 520, 1, 0)]),
        ])
        events = process_stream(stream)
        self.assertEqual([e['kind'] for e in events],
                         ['meta', 'cpu', 'mem', 'self', 'cpu', 'mem', 'self'])
        self.assertEqual(events[2]['avail_kb'], 1000)
        self.assertEqual(events[5]['avail_kb'], 750)
        self.assertEqual(events[5]['swapfree_kb'], 210)
        self.assertEqual(events[4]['per_core_used'], [15])
        self.assertEqual(events[6]['missed'], 1)
        self.assertEqual(events[6]['rss_kb'], 520)
        for e in events:
            json.dumps(e, ensure_ascii=False)  # every line serialisable


# ---------------------------------------------------------------------------
# Real capture integration (skipped if the capture is not attached).
# ---------------------------------------------------------------------------

@unittest.skipUnless(os.path.exists(LIVE_BIN),
                     's20-probe-live.bin not attached next to the test')
class TestLiveCapture(unittest.TestCase):

    @classmethod
    def setUpClass(cls):
        with open(LIVE_BIN, 'rb') as fh:
            cls.data = fh.read()
        cls.errors = []
        cls.events = process_stream(BytesIO(cls.data), errors=cls.errors)
        parser = RingFileParser(cls.data)
        cls.batches = parser.parse_records()
        cls.parser_errors = parser.errors

    def test_whole_capture_decodes_without_errors(self):
        self.assertEqual(self.errors, [])
        self.assertEqual(self.parser_errors, [])
        self.assertEqual(len(self.data), 70267)

    def test_batches_and_sequence_range(self):
        self.assertEqual(len(self.batches), 61)
        self.assertEqual([b['seq'] for b in self.batches], list(range(61)))
        self.assertEqual(self.batches[0]['ts_mono_ms'], 508)
        self.assertEqual(self.batches[-1]['ts_mono_ms'], 60740)
        self.assertNotIn('gap', [e['kind'] for e in self.events])

    def test_per_kind_counts(self):
        counts = {}
        for e in self.events:
            counts[e['kind']] = counts.get(e['kind'], 0) + 1
        self.assertEqual(counts, {
            'cpu': 61, 'threads': 15, 'mem': 61, 'pressure': 61,
            'kills': 1, 'gpu': 1, 'thermal': 61, 'net': 61, 'frag': 1,
            'proc': 58, 'touch': 1, 'self': 61, 'meta': 1,
        })
        self.assertEqual(len(self.events), 444)
        self.assertNotIn('perfetto-state', counts)  # absent from this capture

    def test_meta_first_batch(self):
        meta = next(e for e in self.events if e['kind'] == 'meta')
        self.assertEqual(meta['device_model'], 'KONA')
        self.assertEqual(meta['probe_version'], 'unknown')
        self.assertEqual(meta['android_release'], 'unknown')
        self.assertEqual(meta['seq'], 0)

    def test_cpu_series_monotonic_and_final_values(self):
        cpus = [e for e in self.events if e['kind'] == 'cpu']
        self.assertEqual(len(cpus), 61)
        self.assertTrue(all(e['ncore'] == 8 for e in cpus))
        self.assertTrue(all(len(e['khz']) == 3 for e in cpus))
        for prev, cur in zip(cpus, cpus[1:]):
            for a, b in zip(prev['per_core_used'], cur['per_core_used']):
                self.assertGreaterEqual(b, a)
            for a, b in zip(prev['per_core_idle'], cur['per_core_idle']):
                self.assertGreaterEqual(b, a)
        self.assertEqual(cpus[0]['per_core_used'],
                         [11493392, 9780079, 9777057, 6204091,
                          3061780, 3093601, 3137729, 1805133])
        self.assertEqual(cpus[-1]['per_core_used'],
                         [11494580, 9780942, 9777905, 6204761,
                          3062207, 3094047, 3138230, 1805266])
        self.assertEqual(cpus[-1]['khz'], [1804800, 1766400, 844800])
        self.assertEqual(cpus[-1]['mhz'], [1804, 1766, 844])

    def test_mem_series(self):
        mems = [e for e in self.events if e['kind'] == 'mem']
        self.assertEqual(len(mems), 61)
        self.assertEqual(mems[0]['avail_kb'], 2084556)
        self.assertEqual(mems[0]['free_kb'], 963496)
        self.assertEqual(mems[-1]['avail_kb'], 2087228)
        self.assertEqual(mems[-1]['free_kb'], 928132)
        self.assertEqual(mems[-1]['swapfree_kb'], 1712788)
        self.assertTrue(all(e['avail_kb'] > 0 and e['free_kb'] > 0
                            and e['swapfree_kb'] > 0 for e in mems))

    def test_self_series(self):
        selves = [e for e in self.events if e['kind'] == 'self']
        self.assertEqual(len(selves), 61)
        rss = [e['rss_kb'] for e in selves]
        self.assertEqual((min(rss), max(rss)), (752, 812))
        self.assertTrue(all(e['missed'] == 0 for e in selves))
        self.assertTrue(all(e['starved'] == 0 for e in selves))
        self.assertEqual((selves[-1]['utime'], selves[-1]['stime']), (53, 411))

    def test_one_shot_kinds(self):
        kills = [e for e in self.events if e['kind'] == 'kills']
        self.assertEqual([(e['oom_kill_delta'], e['oom_kills']) for e in kills],
                         [(0, 0)])
        gpu = [e for e in self.events if e['kind'] == 'gpu']
        self.assertEqual([(e['percent'], e['busy_ms']) for e in gpu], [(0, 0)])
        frag = [e for e in self.events if e['kind'] == 'frag']
        self.assertEqual([(e['reasm_oks'], e['reasm_fails'],
                           e['frag_oks'], e['frag_fails']) for e in frag],
                         [(106, 1, 3368, 0)])
        touch = [e for e in self.events if e['kind'] == 'touch']
        self.assertEqual([(e['touch_delta'], e['touches']) for e in touch],
                         [(0, 0)])


if __name__ == '__main__':
    unittest.main(verbosity=2)
