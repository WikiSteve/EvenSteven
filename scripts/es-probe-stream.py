#!/usr/bin/env python3
"""ES Probe Stream Decoder and Forwarder.

Reads the binary probe stream produced by the P1 device binary,
decompresses, delta-decodes, and outputs JSON lines compatible with
feed.py (see ``convert_to_event`` and FINDINGS.md for the mapping).

Wire format (authoritative, verified against a real S20 capture):

* Batch: magic BE u32 0x45505231 ('EPR1') | seq BE u32 (wrapping,
  from 0) | ts_mono_ms BE u64 | len BE u32 (byte length of the LZ4
  payload that follows the 20-byte header) | payload.
* Payload: LE u32 uncompressed_size + raw LZ4 block
  (``lz4_flex::compress_prepend_size``; see lz4_block.py).
* Records inside the decompressed payload: kind u8 first, then
  kind-specific fields.  Unsigned values are ULEB128, signed values
  are zigzag varints, strings are str-u8 (u8 byte length + utf8,
  truncated to 255 bytes by the encoder).

Kinds and delta semantics ("deltas saturating vs previous sample of
the same series; first sample vs 0/empty"):

===  ================================================================
1    cpu: ncore u8; per core used_delta ULEB, idle_delta ULEB;
     nfreq u8; per policy khz ULEB (absolute).  Deltas accumulate.
2    threads: pid zigzag i64, nthreads u8; per thread tid ULEB,
     utime_delta ULEB, stime_delta ULEB (per (pid,tid) cumulative).
3    mem: avail/free/swapfree zigzag deltas (kB), cumulative.
4    pressure: mask u8 (bits cpu/mem/io); per present resource
     avg10/60/300 millipercent ULEB and total_us ULEB, both
     absolute (total_us is *not* a delta: in the S20 capture it
     grows by microseconds per batch from a huge first value).
5    kills: oom_kill_delta ULEB, cumulative.
6    gpu: status u8.  0 = unavailable (once, no further fields);
     1 = percent ULEB, busy_ms ULEB (both taken as absolute wire
     values; the capture contains a single status-1 record with
     0/0, so delta-vs-absolute for busy_ms cannot be distinguished
     from it -- see FINDINGS.md).
7    thermal: n u8; per zone idx ULEB, type str-u8, temp_delta
     zigzag i32 (millidegrees C, cumulative per idx).
8    net: n u8; per iface name str-u8, rx/tx bytes+pkts deltas
     ULEB in that order (rx_bytes, tx_bytes, rx_pkts, tx_pkts),
     cumulative per iface name.
9    frag: mask u8 (bits ReasmOKs/ReasmFails/FragOKs/FragFails);
     delta ULEB per present bit, cumulative per counter.
10   proc: started_emitted, started_truncated, ended_emitted,
     ended_truncated ULEB (per-batch counts; first batch is the
     zero baseline), then started_emitted pids (ULEB each), then
     ended_emitted pids (ULEB each).
11   touch: status u8.  0 = unavailable + err_kind u8 (once);
     1 = touch_delta ULEB, cumulative.
12   self: utime_delta ULEB, stime_delta ULEB, rss_kb ULEB
     (absolute), missed_delta ULEB (cumulative), starved u8.
13   perfetto-state: state u8, detail str-u8.
14   meta: model/version/android str-u8 x3 (once, first batch).
===  ================================================================

Unknown kinds never crash the stream: the record is emitted with its
kind number and raw hex, the rest of that batch is skipped (the
format has no record-length field to resync within a batch), and
decoding continues at the next batch header.

Units note: cpu/thread/self time fields are emitted in the wire's
own units (the S20 capture's per-batch cpu deltas sum to ~100/sec
per core, i.e. clock ticks, not ms).  Legacy ``*_ms`` aliases from
the first version of this decoder are kept on cpu/self events so
existing consumers do not break, but the plain names are canonical.
"""

import argparse
import json
import os
import struct
import sys
import time
from typing import Callable, Dict, List, Optional, Tuple, Any, BinaryIO

# Import LZ4 decoder (same directory as this hyphenated script).
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from lz4_block import (  # noqa: E402
    lz4_block_decompress,
    STREAM_MAGIC,
    decode_varint as decode_unsigned_varint,
    decode_zigzag_varint as decode_signed_zigzag_varint,
)

MAGIC_BYTES = struct.pack('>I', STREAM_MAGIC)

# Mapping from kind number to the feed.py event kind name.
KIND_MAP = {
    1: "cpu",
    2: "threads",
    3: "mem",
    4: "pressure",
    5: "kills",
    6: "gpu",
    7: "thermal",
    8: "net",
    9: "frag",
    10: "proc",
    11: "touch",
    12: "self",
    13: "perfetto-state",
    14: "meta",
}

# Pressure mask bits, in wire order.
_PRESSURE_BITS = ((1, "cpu"), (2, "mem"), (4, "io"))
# Frag mask bits, in wire order.
_FRAG_BITS = ("reasm_oks", "reasm_fails", "frag_oks", "frag_fails")
_FRAG_SPEC_NAMES = ("ReasmOKs", "ReasmFails", "FragOKs", "FragFails")


class BudgetMeter:
    """Tracks LIVE WIRE input rate (device->laptop bytes) and warns if over."""

    def __init__(self, max_bits_per_sec: float = 100000):
        self.max_bits_per_sec = max_bits_per_sec
        self.start_time = time.time()
        self.total_bytes = 0
        self.last_warn = 0

    def add_bytes(self, n: int) -> bool:
        """Add n bytes to the meter. Returns True if over budget."""
        self.total_bytes += n
        elapsed = time.time() - self.start_time
        if elapsed <= 0:
            return False
        if elapsed < 2.0:
            return False  # file-mode bursts: wall-clock rate is meaningless
        bits_per_sec = self.total_bytes * 8 / elapsed
        if bits_per_sec > self.max_bits_per_sec:
            if time.time() - self.last_warn > 10:
                self.last_warn = time.time()
                print(f"WARNING: Live wire rate {bits_per_sec/1000:.1f} kbit/s exceeds {self.max_bits_per_sec/1000:.0f} kbit/s limit",
                      file=sys.stderr)
            return True
        return False

    def get_rate_kbit(self) -> float:
        elapsed = time.time() - self.start_time
        if elapsed <= 0:
            return 0
        return self.total_bytes * 8 / elapsed / 1000


class DeltaAccumulator:
    """All reconstructed series state, carried across batches."""

    def __init__(self):
        # 1 cpu: per-core cumulative counters, absolute frequencies (kHz).
        self.cpu_used: Dict[int, int] = {}
        self.cpu_idle: Dict[int, int] = {}
        self.cpu_freqs: List[int] = []
        # 2 threads: (pid, tid) -> (utime, stime) cumulative.
        self.thread_times: Dict[Tuple[int, int], Tuple[int, int]] = {}
        # 3 mem: cumulative kB.
        self.mem_avail: int = 0
        self.mem_free: int = 0
        self.mem_swapfree: int = 0
        # 4 pressure: resource -> last absolute values.
        self.pressure: Dict[str, Dict[str, int]] = {}
        # 5 kills: cumulative oom kills.
        self.oom_kills: int = 0
        # 6 gpu: last absolute values.
        self.gpu_percent: Optional[int] = None
        self.gpu_busy_ms: Optional[int] = None
        self.gpu_available: Optional[bool] = None
        # 7 thermal: idx -> cumulative millidegrees, latest type string.
        self.thermal_temp: Dict[int, int] = {}
        self.thermal_type: Dict[int, str] = {}
        # 8 net: iface -> [rx_bytes, tx_bytes, rx_pkts, tx_pkts] cumulative.
        self.net: Dict[str, List[int]] = {}
        # 9 frag: counter name -> cumulative.
        self.frag: Dict[str, int] = {name: 0 for name in _FRAG_BITS}
        # 10 proc: cumulative per-batch counts.
        self.proc_started_emitted_total: int = 0
        self.proc_started_truncated_total: int = 0
        self.proc_ended_emitted_total: int = 0
        self.proc_ended_truncated_total: int = 0
        # 11 touch: cumulative touches.
        self.touches: int = 0
        self.touch_available: Optional[bool] = None
        # 12 self.
        self.self_utime: int = 0
        self.self_stime: int = 0
        self.self_rss: int = 0
        self.self_missed: int = 0
        self.self_starved: int = 0
        # 14 meta (latest seen).
        self.meta: Dict[str, str] = {}


def _need(data: bytes, pos: int, what: str) -> int:
    if pos >= len(data):
        raise ValueError("Unexpected end of data reading %s at offset %d" % (what, pos))
    return data[pos]


def decode_string(data: bytes, offset: int) -> Tuple[str, int]:
    """Decode a str-u8 (u8 byte length + utf8)."""
    length = _need(data, offset, "string length")
    pos = offset + 1
    if pos + length > len(data):
        raise ValueError(
            "String length %d at offset %d exceeds remaining data (%d bytes)"
            % (length, offset, len(data) - pos))
    return data[pos:pos + length].decode('utf-8', errors='replace'), pos + length


# ---------------------------------------------------------------------------
# Per-kind decoders.  Each returns (record_dict, new_offset).
# ---------------------------------------------------------------------------

def decode_kind_cpu(data: bytes, offset: int, accum: DeltaAccumulator) -> Tuple[Dict, int]:
    """Kind 1: ULEB deltas per core (not zigzag), absolute kHz per policy."""
    pos = offset
    ncore = _need(data, pos, "ncore"); pos += 1
    used, idle, used_delta, idle_delta = [], [], [], []
    for core in range(ncore):
        u, pos = decode_unsigned_varint(data, pos)
        i, pos = decode_unsigned_varint(data, pos)
        accum.cpu_used[core] = accum.cpu_used.get(core, 0) + u
        accum.cpu_idle[core] = accum.cpu_idle.get(core, 0) + i
        used_delta.append(u); idle_delta.append(i)
        used.append(accum.cpu_used[core]); idle.append(accum.cpu_idle[core])
    nfreq = _need(data, pos, "nfreq"); pos += 1
    freqs = []
    for _ in range(nfreq):
        khz, pos = decode_unsigned_varint(data, pos)
        freqs.append(khz)
    accum.cpu_freqs = list(freqs)
    mhz = [f // 1000 for f in freqs]
    return {
        "ncore": ncore,
        "per_core_used": used,
        "per_core_idle": idle,
        # Legacy aliases (first decoder version); wire units, see docstring.
        "per_core_used_ms": list(used),
        "per_core_idle_ms": list(idle),
        "per_core_used_delta": used_delta,
        "per_core_idle_delta": idle_delta,
        "khz": freqs,
        "mhz": mhz,
    }, pos


def decode_kind_threads(data: bytes, offset: int, accum: DeltaAccumulator) -> Tuple[Dict, int]:
    """Kind 2: pid zigzag i64, per thread tid/utime_delta/stime_delta ULEB."""
    pos = offset
    pid, pos = decode_signed_zigzag_varint(data, pos)
    nthreads = _need(data, pos, "nthreads"); pos += 1
    threads = []
    for _ in range(nthreads):
        tid, pos = decode_unsigned_varint(data, pos)
        ut_d, pos = decode_unsigned_varint(data, pos)
        st_d, pos = decode_unsigned_varint(data, pos)
        prev_ut, prev_st = accum.thread_times.get((pid, tid), (0, 0))
        cur = (prev_ut + ut_d, prev_st + st_d)
        accum.thread_times[(pid, tid)] = cur
        threads.append({
            "tid": tid, "utime_delta": ut_d, "stime_delta": st_d,
            "utime": cur[0], "stime": cur[1],
        })
    return {"pid": pid, "nthreads": nthreads, "threads": threads}, pos


def decode_kind_mem(data: bytes, offset: int, accum: DeltaAccumulator) -> Tuple[Dict, int]:
    """Kind 3: avail/free/swapfree zigzag deltas (kB), cumulative."""
    pos = offset
    deltas = []
    for _ in range(3):
        d, pos = decode_signed_zigzag_varint(data, pos)
        deltas.append(d)
    accum.mem_avail += deltas[0]
    accum.mem_free += deltas[1]
    accum.mem_swapfree += deltas[2]
    return {
        "avail_kb": accum.mem_avail,
        "free_kb": accum.mem_free,
        "swapfree_kb": accum.mem_swapfree,
        "avail_delta_kb": deltas[0],
        "free_delta_kb": deltas[1],
        "swapfree_delta_kb": deltas[2],
    }, pos


def decode_kind_pressure(data: bytes, offset: int, accum: DeltaAccumulator) -> Tuple[Dict, int]:
    """Kind 4: mask u8; per present resource 3 avg millipercent + total_us, absolute."""
    pos = offset
    mask = _need(data, pos, "pressure mask"); pos += 1
    rec: Dict[str, Any] = {"mask": mask}
    for bit, name in _PRESSURE_BITS:
        if mask & bit:
            avg10, pos = decode_unsigned_varint(data, pos)
            avg60, pos = decode_unsigned_varint(data, pos)
            avg300, pos = decode_unsigned_varint(data, pos)
            total, pos = decode_unsigned_varint(data, pos)
            values = {
                "avg10_millipercent": avg10,
                "avg60_millipercent": avg60,
                "avg300_millipercent": avg300,
                "total_us": total,
            }
            accum.pressure[name] = dict(values)
            rec[name] = values
    return rec, pos


def decode_kind_kills(data: bytes, offset: int, accum: DeltaAccumulator) -> Tuple[Dict, int]:
    """Kind 5: oom_kill_delta ULEB, cumulative."""
    delta, pos = decode_unsigned_varint(data, offset)
    accum.oom_kills += delta
    return {"oom_kill_delta": delta, "oom_kills": accum.oom_kills}, pos


def decode_kind_gpu(data: bytes, offset: int, accum: DeltaAccumulator) -> Tuple[Dict, int]:
    """Kind 6: status u8; 0 = unavailable once (no more fields),
    1 = percent ULEB, busy_ms ULEB (absolute wire values)."""
    pos = offset
    status = _need(data, pos, "gpu status"); pos += 1
    if status == 0:
        accum.gpu_available = False
        return {"status": 0, "available": False}, pos
    if status == 1:
        percent, pos = decode_unsigned_varint(data, pos)
        busy_ms, pos = decode_unsigned_varint(data, pos)
        accum.gpu_available = True
        accum.gpu_percent = percent
        accum.gpu_busy_ms = busy_ms
        return {"status": 1, "available": True,
                "percent": percent, "busy_ms": busy_ms}, pos
    raise ValueError("Unknown gpu status %d at offset %d" % (status, offset - 1))


def decode_kind_thermal(data: bytes, offset: int, accum: DeltaAccumulator) -> Tuple[Dict, int]:
    """Kind 7: per zone idx ULEB, type str-u8, temp_delta zigzag (millic)."""
    pos = offset
    n = _need(data, pos, "thermal count"); pos += 1
    zones = []
    for _ in range(n):
        idx, pos = decode_unsigned_varint(data, pos)
        typ, pos = decode_string(data, pos)
        delta, pos = decode_signed_zigzag_varint(data, pos)
        accum.thermal_temp[idx] = accum.thermal_temp.get(idx, 0) + delta
        accum.thermal_type[idx] = typ
        zones.append({
            "idx": idx, "type": typ,
            "temp_delta_millic": delta,
            "temp_millic": accum.thermal_temp[idx],
        })
    return {"n": n, "zones": zones}, pos


def decode_kind_net(data: bytes, offset: int, accum: DeltaAccumulator) -> Tuple[Dict, int]:
    """Kind 8: per iface name str-u8, rx/tx bytes+pkts deltas ULEB."""
    pos = offset
    n = _need(data, pos, "net count"); pos += 1
    ifaces = []
    for _ in range(n):
        name, pos = decode_string(data, pos)
        deltas = []
        for _ in range(4):
            d, pos = decode_unsigned_varint(data, pos)
            deltas.append(d)
        cur = accum.net.setdefault(name, [0, 0, 0, 0])
        for i in range(4):
            cur[i] += deltas[i]
        ifaces.append({
            "name": name,
            "rx_bytes_delta": deltas[0], "tx_bytes_delta": deltas[1],
            "rx_pkts_delta": deltas[2], "tx_pkts_delta": deltas[3],
            "rx_bytes": cur[0], "tx_bytes": cur[1],
            "rx_pkts": cur[2], "tx_pkts": cur[3],
        })
    return {"n": n, "ifaces": ifaces}, pos


def decode_kind_frag(data: bytes, offset: int, accum: DeltaAccumulator) -> Tuple[Dict, int]:
    """Kind 9: mask u8; delta ULEB per present counter, cumulative."""
    pos = offset
    mask = _need(data, pos, "frag mask"); pos += 1
    rec: Dict[str, Any] = {"mask": mask}
    for bit, name in enumerate(_FRAG_BITS):
        if mask >> bit & 1:
            delta, pos = decode_unsigned_varint(data, pos)
            accum.frag[name] += delta
            rec[name + "_delta"] = delta
            rec[name] = accum.frag[name]
    return rec, pos


def decode_kind_proc(data: bytes, offset: int, accum: DeltaAccumulator) -> Tuple[Dict, int]:
    """Kind 10: 4 per-batch counts ULEB, then started pids, then ended pids."""
    pos = offset
    started_emitted, pos = decode_unsigned_varint(data, pos)
    started_truncated, pos = decode_unsigned_varint(data, pos)
    ended_emitted, pos = decode_unsigned_varint(data, pos)
    ended_truncated, pos = decode_unsigned_varint(data, pos)
    started_pids = []
    for _ in range(started_emitted):
        pid, pos = decode_unsigned_varint(data, pos)
        started_pids.append(pid)
    ended_pids = []
    for _ in range(ended_emitted):
        pid, pos = decode_unsigned_varint(data, pos)
        ended_pids.append(pid)
    accum.proc_started_emitted_total += started_emitted
    accum.proc_started_truncated_total += started_truncated
    accum.proc_ended_emitted_total += ended_emitted
    accum.proc_ended_truncated_total += ended_truncated
    return {
        "started_emitted": started_emitted,
        "started_truncated": started_truncated,
        "ended_emitted": ended_emitted,
        "ended_truncated": ended_truncated,
        "started_pids": started_pids,
        "ended_pids": ended_pids,
        "started_emitted_total": accum.proc_started_emitted_total,
        "started_truncated_total": accum.proc_started_truncated_total,
        "ended_emitted_total": accum.proc_ended_emitted_total,
        "ended_truncated_total": accum.proc_ended_truncated_total,
    }, pos


def decode_kind_touch(data: bytes, offset: int, accum: DeltaAccumulator) -> Tuple[Dict, int]:
    """Kind 11: status u8; 0 = unavailable + err_kind u8 (once);
    1 = touch_delta ULEB, cumulative."""
    pos = offset
    status = _need(data, pos, "touch status"); pos += 1
    if status == 0:
        err_kind = _need(data, pos, "touch err_kind"); pos += 1
        accum.touch_available = False
        return {"status": 0, "available": False, "err_kind": err_kind}, pos
    if status == 1:
        delta, pos = decode_unsigned_varint(data, pos)
        accum.touch_available = True
        accum.touches += delta
        return {"status": 1, "available": True,
                "touch_delta": delta, "touches": accum.touches}, pos
    raise ValueError("Unknown touch status %d at offset %d" % (status, offset - 1))


def decode_kind_self(data: bytes, offset: int, accum: DeltaAccumulator) -> Tuple[Dict, int]:
    """Kind 12: utime/stime deltas ULEB, rss_kb absolute ULEB,
    missed_delta ULEB, starved u8."""
    pos = offset
    ut_d, pos = decode_unsigned_varint(data, pos)
    st_d, pos = decode_unsigned_varint(data, pos)
    rss, pos = decode_unsigned_varint(data, pos)
    missed_d, pos = decode_unsigned_varint(data, pos)
    starved = _need(data, pos, "starved"); pos += 1
    accum.self_utime += ut_d
    accum.self_stime += st_d
    accum.self_rss = rss
    accum.self_missed += missed_d
    accum.self_starved = starved
    return {
        "utime_delta": ut_d, "stime_delta": st_d,
        "utime": accum.self_utime, "stime": accum.self_stime,
        # Legacy aliases from the first decoder version (wire units).
        "utime_ms": accum.self_utime, "stime_ms": accum.self_stime,
        "rss_kb": accum.self_rss,
        "missed_delta": missed_d, "missed": accum.self_missed,
        "starved": starved,
    }, pos


def decode_kind_perfetto_state(data: bytes, offset: int,
                               accum: DeltaAccumulator) -> Tuple[Dict, int]:
    """Kind 13: state u8, detail str-u8. (No accumulator state.)"""
    pos = offset
    state = _need(data, pos, "perfetto state"); pos += 1
    detail, pos = decode_string(data, pos)
    return {"state": state, "detail": detail}, pos


# Shorter alias.
decode_kind_perfetto = decode_kind_perfetto_state


def decode_kind_meta(data: bytes, offset: int, accum: DeltaAccumulator) -> Tuple[Dict, int]:
    """Kind 14: model/version/android str-u8 x3."""
    pos = offset
    model, pos = decode_string(data, pos)
    version, pos = decode_string(data, pos)
    android, pos = decode_string(data, pos)
    accum.meta = {
        "device_model": model,
        "probe_version": version,
        "android_release": android,
    }
    return dict(accum.meta), pos


_KIND_DECODERS = {
    1: decode_kind_cpu,
    2: decode_kind_threads,
    3: decode_kind_mem,
    4: decode_kind_pressure,
    5: decode_kind_kills,
    6: decode_kind_gpu,
    7: decode_kind_thermal,
    8: decode_kind_net,
    9: decode_kind_frag,
    10: decode_kind_proc,
    11: decode_kind_touch,
    12: decode_kind_self,
    13: decode_kind_perfetto_state,
    14: decode_kind_meta,
}


def decode_record(data: bytes, offset: int, accum: DeltaAccumulator) -> Tuple[Dict, int]:
    """Decode one record. Unknown kinds return kind+raw hex and consume
    the rest of the batch (no record length exists to resync with);
    the caller continues at the next batch, so the stream survives."""
    if offset >= len(data):
        raise ValueError("Unexpected end of data reading kind at offset %d" % offset)
    kind = data[offset]
    pos = offset + 1
    decoder = _KIND_DECODERS.get(kind)
    if decoder is not None:
        result, pos = decoder(data, pos, accum)
    else:
        remaining = data[offset:]
        result = {
            "kind_raw": kind,
            "raw_hex": remaining[:64].hex(),
            "raw_hex_truncated": len(remaining) > 64,
            "TODO": ("Unknown kind %d: remainder of batch skipped "
                     "(no record length to resync within a batch)" % kind),
        }
        pos = len(data)
    result["_kind_number"] = kind
    result["_offset"] = offset
    return result, pos


# ---------------------------------------------------------------------------
# feed.py event conversion.
#
# feed.py's emit(src, kind, text, t=None, own=None, hot=False, **data)
# builds dict(t=round(t,4), src=..., kind=..., text=clean(text)[:600])
# plus optional own/err/hot and the extra data fields, appends one
# JSON line, and finish() later requires e['t'], e['src'], e['kind'],
# e['text'] on every event.  Our events carry exactly those core
# fields (t = ts_mono_ms/1000 provisionally; the collector re-maps
# phone monotonic time onto the laptop clock, see FINDINGS.md), plus
# ts_mono_ms/seq and the decoded fields as extra data, which
# feed.emit(**data) passes through unchanged (None values dropped).
# ---------------------------------------------------------------------------

def convert_to_event(rec: Dict, ts_mono_ms: int, seq: Optional[int] = None,
                     budget: Optional[BudgetMeter] = None,
                     src: str = "probe") -> Dict:
    """Convert a decoded record to a feed.py-compatible event dict.

    ``seq`` is optional for callers that only have a timestamp (older
    callers passed just ``(rec, ts_mono_ms)``); stream processing
    always passes it.  The input record is not mutated.
    """
    rec = dict(rec)
    kind_num = rec.pop("_kind_number", None)
    offset_in_payload = rec.pop("_offset", None)
    kind_name = KIND_MAP.get(kind_num, "unknown_%s" % kind_num)

    event: Dict[str, Any] = {
        "t": ts_mono_ms / 1000.0,
        "ts_mono_ms": ts_mono_ms,
        "src": src,
        "kind": kind_name,
    }
    if seq is not None:
        event["seq"] = seq
    if offset_in_payload is not None:
        event["offset_in_payload"] = offset_in_payload

    hot = False
    if kind_num == 1:
        # Accept legacy records that carry only "mhz" (already MHz) or
        # only "khz"; emit both, correctly scaled (feed.py's sampler
        # stores MHz: khz // 1000).
        khz = rec.get("khz") or [m * 1000 for m in rec.get("mhz", [])]
        mhz = rec.get("mhz") if "mhz" in rec else [f // 1000 for f in khz]
        event["text"] = "CPU %s cores, freq %s MHz" % (
            rec.get("ncore", "?"), "/".join(str(m) for m in mhz) or "?")
        rec["khz"] = khz
        rec["mhz"] = mhz
    elif kind_num == 2:
        event["text"] = "Threads pid %s: %s threads" % (
            rec.get("pid", "?"), rec.get("nthreads", "?"))
    elif kind_num == 3:
        event["text"] = "Memory avail %sKB free %sKB swapfree %sKB" % (
            rec.get("avail_kb", 0), rec.get("free_kb", 0),
            rec.get("swapfree_kb", 0))
    elif kind_num == 4:
        parts = []
        for name in ("cpu", "mem", "io"):
            if name in rec:
                v = rec[name]
                parts.append("%s %.3f%% (total %dus)" % (
                    name, v.get("avg10_millipercent", 0) / 1000.0,
                    v.get("total_us", 0)))
                if name == "cpu" and v.get("avg10_millipercent", 0) >= 90000:
                    hot = True
        event["text"] = "Pressure " + (", ".join(parts) or "none")
    elif kind_num == 5:
        event["text"] = "OOM kills +%s (cumulative %s)" % (
            rec.get("oom_kill_delta", 0), rec.get("oom_kills", 0))
        hot = bool(rec.get("oom_kill_delta"))
    elif kind_num == 6:
        if rec.get("available"):
            event["text"] = "GPU %s%%, busy %sms" % (
                rec.get("percent", 0), rec.get("busy_ms", 0))
            hot = rec.get("percent", 0) >= 100
        else:
            event["text"] = "GPU unavailable"
    elif kind_num == 7:
        zones = rec.get("zones", [])
        if zones:
            hottest = max(zones, key=lambda z: z.get("temp_millic", 0))
            event["text"] = "Thermal %d zones, hottest %s %.1fC" % (
                len(zones), hottest.get("type", "?"),
                hottest.get("temp_millic", 0) / 1000.0)
            hot = hottest.get("temp_millic", 0) >= 90000
        else:
            event["text"] = "Thermal no zones"
    elif kind_num == 8:
        ifaces = rec.get("ifaces", [])
        wlan = next((i for i in ifaces if i.get("name") == "wlan0"), None)
        show = wlan or (ifaces[0] if ifaces else None)
        if show:
            event["text"] = "Net %d ifaces, %s rx %sB tx %sB" % (
                len(ifaces), show.get("name", "?"),
                show.get("rx_bytes", 0), show.get("tx_bytes", 0))
        else:
            event["text"] = "Net no ifaces"
    elif kind_num == 9:
        shown = {spec: rec.get(snake) for snake, spec
                 in zip(_FRAG_BITS, _FRAG_SPEC_NAMES) if snake in rec}
        event["text"] = "Frag " + ", ".join(
            "%s %s" % (k, v) for k, v in shown.items())
        hot = bool(rec.get("reasm_fails_delta"))
    elif kind_num == 10:
        text = "Processes started %s %s, ended %s %s" % (
            rec.get("started_emitted", 0), rec.get("started_pids", []),
            rec.get("ended_emitted", 0), rec.get("ended_pids", []))
        if rec.get("started_truncated") or rec.get("ended_truncated"):
            text += " (truncated: started +%s, ended +%s not listed)" % (
                rec.get("started_truncated", 0), rec.get("ended_truncated", 0))
        event["text"] = text
    elif kind_num == 11:
        if rec.get("available"):
            event["text"] = "Touch +%s (cumulative %s)" % (
                rec.get("touch_delta", 0), rec.get("touches", 0))
        else:
            event["text"] = "Touch unavailable err_kind=%s" % rec.get("err_kind", "?")
    elif kind_num == 12:
        event["text"] = "Self utime %sms stime %sms rss %sKB missed %s starved %s" % (
            rec.get("utime_ms", 0), rec.get("stime_ms", 0),
            rec.get("rss_kb", 0), rec.get("missed", 0),
            rec.get("starved", 0))
        hot = bool(rec.get("starved")) or bool(rec.get("missed_delta"))
    elif kind_num == 13:
        event["text"] = "Perfetto state=%s detail=%s" % (
            rec.get("state", "?"), rec.get("detail", ""))
    elif kind_num == 14:
        event["text"] = "Device %s, probe %s, android %s" % (
            rec.get("device_model", "?"), rec.get("probe_version", "?"),
            rec.get("android_release", "?"))
    elif kind_num is None or "TODO" in rec:
        event["text"] = rec.get("TODO", "Unknown kind %s" % kind_num)
        hot = True
    else:
        event["text"] = "Record kind %s" % kind_num
        hot = True

    if hot:
        event["hot"] = True
    # Copy remaining decoded fields through as feed.py **data.
    for k, v in rec.items():
        if k not in event:
            event[k] = v
    return event


# ---------------------------------------------------------------------------
# Stream processing.
# ---------------------------------------------------------------------------

def _read_exact(stream: BinaryIO, n: int) -> bytes:
    chunks = []
    remaining = n
    while remaining > 0:
        chunk = stream.read(remaining)
        if not chunk:
            break
        chunks.append(chunk)
        remaining -= len(chunk)
    return b''.join(chunks)


def process_stream(stream: BinaryIO, budget: Optional[BudgetMeter] = None,
                   errors: Optional[List[Dict]] = None,
                   on_event: Optional[Callable[[Dict], None]] = None,
                   src: str = "probe") -> List[Dict]:
    """Decode a whole probe stream; returns feed.py-compatible events.

    Never raises for a bad batch/record after the first header: the
    problem is appended to ``errors`` (if given) with batch offset,
    seq, and decompressed-payload offset, and decoding continues at
    the next batch.  A wrong magic in the very first header raises
    ValueError (that is not a probe stream at all).  ``on_event``, if
    given, is called with each event as it is produced (live mode).
    """
    events: List[Dict] = []
    accum = DeltaAccumulator()
    last_seq: Optional[int] = None
    stream_offset = 0
    first_header = True

    def note_error(stage, message, seq=None, ts_mono_ms=None,
                   batch_offset=None, offset_in_payload=None):
        entry = {
            "stage": stage,
            "error": str(message),
            "batch_offset": batch_offset,
            "seq": seq,
            "ts_mono_ms": ts_mono_ms,
            "offset_in_payload": offset_in_payload,
        }
        if errors is not None:
            errors.append(entry)
        print("Warning: %s at batch offset %s seq %s payload offset %s: %s"
              % (stage, batch_offset, seq, offset_in_payload, message),
              file=sys.stderr)
        return entry

    def emit(event: Dict):
        events.append(event)
        if on_event is not None:
            on_event(event)

    while True:
        batch_offset = stream_offset
        header = _read_exact(stream, 20)
        stream_offset += len(header)
        if len(header) == 0:
            break
        if len(header) < 20:
            note_error("header", "Truncated batch header (%d of 20 bytes)"
                       % len(header), batch_offset=batch_offset)
            break
        magic, seq, ts_mono_ms, payload_len = struct.unpack('>IIQI', header)
        if magic != STREAM_MAGIC:
            note_error("magic", "Invalid magic %08x (expected %08x)"
                       % (magic, STREAM_MAGIC), seq=seq,
                       ts_mono_ms=ts_mono_ms, batch_offset=batch_offset)
            if first_header:
                raise ValueError(
                    "Invalid magic %08x, expected %08x" % (magic, STREAM_MAGIC))
            break
        first_header = False

        # Sequence-gap detection (u32 wrapping).  The gap event is
        # emitted before this batch's records, once the batch has
        # actually been decompressed.
        pending_gap = None
        if last_seq is not None:
            expected_seq = (last_seq + 1) & 0xFFFFFFFF
            if seq != expected_seq:
                missing = (seq - expected_seq) & 0xFFFFFFFF
                pending_gap = {
                    "t": ts_mono_ms / 1000.0,
                    "ts_mono_ms": ts_mono_ms,
                    "src": src,
                    "kind": "gap",
                    "text": ("Sequence gap: %d batch(es) missing before "
                             "seq %d (expected %d)" % (missing, seq, expected_seq)),
                    "seq": expected_seq,
                    "got_seq": seq,
                    "missing": missing,
                    "hot": True,
                }
        last_seq = seq

        payload = _read_exact(stream, payload_len)
        stream_offset += len(payload)
        if budget is not None:
            # Budget is the LIVE WIRE rate (device->laptop bytes), not the
            # expanded JSONL output size.
            budget.add_bytes(20 + len(payload))
        if len(payload) < payload_len:
            note_error("payload", "Truncated payload (%d of %d bytes)"
                       % (len(payload), payload_len), seq=seq,
                       ts_mono_ms=ts_mono_ms, batch_offset=batch_offset)
            break

        try:
            decompressed = lz4_block_decompress(payload)
        except Exception as e:
            note_error("lz4", e, seq=seq, ts_mono_ms=ts_mono_ms,
                       batch_offset=batch_offset)
            continue

        if pending_gap is not None:
            emit(pending_gap)

        offset = 0
        while offset < len(decompressed):
            rec_start = offset
            try:
                rec, offset = decode_record(decompressed, offset, accum)
            except Exception as e:
                note_error("record", e, seq=seq, ts_mono_ms=ts_mono_ms,
                           batch_offset=batch_offset,
                           offset_in_payload=rec_start)
                break
            emit(convert_to_event(rec, ts_mono_ms, seq, src=src))

    return events


# ---------------------------------------------------------------------------
# Ring file parsing.
#
# The live capture is a plain stream; a *ring* file (as produced when
# the probe keeps a circular buffer on device) is not attested in the
# attached data, so this supports the synthetic format the test suite
# has always used: a 20-byte header
#   magic BE u32 | version BE u32 | capacity BE u32 |
#   write_pos BE u32 | wrap_count BE u32
# followed by ordinary batches.  A 20-byte header is only treated as
# a ring header when another batch magic follows it at offset 20
# *and* it cannot be a plausible first batch header (its would-be
# payload_len field is < 4 -- too small to hold even the LE size --
# or its would-be ts_hi/capacity fields look like a ring capacity).
# Plain streams (including s20-probe-live.bin) parse as streams.
# ---------------------------------------------------------------------------

class RingFileParser:
    """Parses batches from a stream-format or synthetic-ring byte string,
    carrying one DeltaAccumulator across all batches."""

    def __init__(self, data: bytes):
        self.data = data
        self.pos = 0
        self.accum = DeltaAccumulator()
        self.errors: List[Dict] = []

    def parse_header(self) -> Dict:
        """Classify the bytes: 'stream', 'ring', 'unknown', or 'empty'."""
        if len(self.data) < 20:
            return {"format": "empty"}
        magic = struct.unpack('>I', self.data[0:4])[0]
        if magic != STREAM_MAGIC:
            return {"format": "unknown", "magic": magic}
        words = struct.unpack('>IIIII', self.data[:20])
        _, version_or_seq, capacity_or_ts_hi, write_pos_or_ts_lo, wrap_or_len = words
        magic_at_20 = self.data[20:24] == MAGIC_BYTES
        capacity_like = (
            capacity_or_ts_hi >= 1024
            and capacity_or_ts_hi & (capacity_or_ts_hi - 1) == 0
            and write_pos_or_ts_lo <= capacity_or_ts_hi
            and version_or_seq <= 2)
        # A header-only file cannot be a valid batch either (its
        # payload_len field would be < 4), so treat exactly-20-bytes
        # ring-shaped headers as ring headers too.
        header_only = len(self.data) == 20
        if (magic_at_20 or header_only) and (wrap_or_len < 4 or capacity_like):
            return {
                "format": "ring",
                "magic": magic,
                "version": version_or_seq,
                "capacity": capacity_or_ts_hi,
                "write_pos": write_pos_or_ts_lo,
                "wrap_count": wrap_or_len,
            }
        return {"format": "stream", "magic": magic}

    def parse_records(self) -> List[Dict]:
        """Parse all batches; returns [{'ts_mono_ms','seq','records'}]."""
        records = []
        header = self.parse_header()
        if header.get("format") == "ring":
            self.pos = 20
        elif header.get("format") == "unknown":
            idx = self.data.find(MAGIC_BYTES)
            if idx < 0:
                return records
            self.pos = idx
        else:
            self.pos = 0

        while self.pos < len(self.data):
            start = self.pos
            try:
                batch = self.parse_batch()
            except Exception as e:
                entry = {"stage": "batch", "error": str(e),
                         "batch_offset": start, "seq": None,
                         "ts_mono_ms": None, "offset_in_payload": None}
                self.errors.append(entry)
                print("Warning: batch at offset %d: %s" % (start, e),
                      file=sys.stderr)
                nxt = self.data.find(MAGIC_BYTES, start + 1)
                if nxt < 0:
                    break
                self.pos = nxt
                continue
            if batch is None:
                break
            records.append(batch)
        return records

    def parse_batch(self) -> Optional[Dict]:
        """Parse one batch at self.pos (header + LZ4 payload + records)."""
        if self.pos + 20 > len(self.data):
            return None
        magic, seq, ts_mono_ms, payload_len = struct.unpack(
            '>IIQI', self.data[self.pos:self.pos + 20])
        if magic != STREAM_MAGIC:
            raise ValueError("Invalid magic %08x at offset %d"
                             % (magic, self.pos))
        payload_start = self.pos + 20
        payload_end = payload_start + payload_len
        if payload_end > len(self.data):
            raise ValueError(
                "Payload at offset %d extends beyond data (%d > %d)"
                % (payload_start, payload_end, len(self.data)))
        payload = self.data[payload_start:payload_end]
        self.pos = payload_end

        decompressed = lz4_block_decompress(payload)  # may raise; caller resyncs

        records = []
        offset = 0
        while offset < len(decompressed):
            rec_start = offset
            try:
                rec, offset = decode_record(decompressed, offset, self.accum)
            except Exception as e:
                self.errors.append({
                    "stage": "record", "error": str(e),
                    "batch_offset": payload_start - 20, "seq": seq,
                    "ts_mono_ms": ts_mono_ms,
                    "offset_in_payload": rec_start,
                })
                print("Warning: record at payload offset %d (seq %d): %s"
                      % (rec_start, seq, e), file=sys.stderr)
                break
            records.append(rec)

        return {
            "ts_mono_ms": ts_mono_ms,
            "seq": seq,
            "records": records,
        }


# ---------------------------------------------------------------------------
# Modes / CLI.
# ---------------------------------------------------------------------------

def emit_rate_warning(record_count: int) -> Dict:
    """Emit a rate limit warning record."""
    return {
        "t": time.time(),
        "src": "forwarder",
        "kind": "rate_warning",
        "text": f"Output rate exceeded 100 kbit/s limit, {record_count} records dropped",
        "hot": True,
    }


def _print_event(event: Dict):
    print(json.dumps(event, ensure_ascii=False), flush=True)


def _report_errors(errors: List[Dict]):
    for entry in errors:
        print("DECODER_ERROR %s" % json.dumps(entry, ensure_ascii=False),
              file=sys.stderr)
    if errors:
        print("DECODER_ERRORS %d error(s); see warnings above" % len(errors),
              file=sys.stderr)


def run_live_mode(serial: Optional[str], probe_path: Optional[str],
                  src: str = "probe"):
    """Run in live mode, reading from device via ADB or a file path,
    printing one feed.py-compatible JSON line per event as decoded."""
    budget = BudgetMeter()
    errors: List[Dict] = []

    if probe_path:
        with open(probe_path, 'rb') as f:
            process_stream(f, budget, errors=errors, on_event=_print_event,
                           src=src)
    elif serial:
        import subprocess
        proc = subprocess.Popen(
            ['adb', '-s', serial, 'exec-out', '/data/local/tmp/es-probe', 'run'],
            stdout=subprocess.PIPE, stderr=subprocess.PIPE)
        try:
            process_stream(proc.stdout, budget, errors=errors,
                           on_event=_print_event, src=src)
        except KeyboardInterrupt:
            proc.terminate()
        finally:
            proc.wait()
    else:
        print("Error: must specify --serial or --file", file=sys.stderr)
        sys.exit(1)
    _report_errors(errors)


def run_ring_mode(ring_path: str, src: str = "probe"):
    """Run in ring file mode: parse batches, print feed.py events."""
    with open(ring_path, 'rb') as f:
        data = f.read()
    parser = RingFileParser(data)
    for batch in parser.parse_records():
        for rec in batch.get("records", []):
            _print_event(convert_to_event(
                rec, batch["ts_mono_ms"], batch["seq"], src=src))
    _report_errors(parser.errors)


def run_perfetto_mode(perfetto_path: str, src: str = "probe"):
    """CLI helper: report on a perfetto trace file (feed-shaped event).
    (Kind-13 perfetto-state *records* arrive inside the probe stream;
    this mode is a standalone file check kept from the first version.)
    """
    if not os.path.exists(perfetto_path):
        print(json.dumps({
            "t": time.time(), "src": src, "kind": "perfetto-state",
            "text": "Perfetto trace not found: %s" % perfetto_path,
            "state": "error", "path": perfetto_path,
            "error": "File not found", "hot": True,
        }, ensure_ascii=False), file=sys.stderr)
        sys.exit(1)
    stat = os.stat(perfetto_path)
    _print_event({
        "t": time.time(), "src": src, "kind": "perfetto-state",
        "text": "Perfetto trace %s: %d bytes" % (perfetto_path, stat.st_size),
        "state": "complete", "path": perfetto_path, "bytes": stat.st_size,
    })


def main():
    parser = argparse.ArgumentParser(
        description="ES Probe Stream Decoder and Forwarder",
        formatter_class=argparse.RawDescriptionHelpFormatter
    )

    # Input mode options
    group = parser.add_mutually_exclusive_group(required=True)
    group.add_argument('--file', '--file-path', dest='probe_path', metavar='PATH',
                      help='Read probe stream from file')
    group.add_argument('--serial', metavar='SERIAL',
                      help='Read probe stream from device via ADB')
    group.add_argument('--ring', metavar='PATH',
                      help='Parse ring buffer file (or a plain stream file)')
    group.add_argument('--perfetto', metavar='PATH',
                      help='Verify perfetto trace and emit status')
    parser.add_argument('--src', default='probe', metavar='NAME',
                        help="feed.py source name for decoded events "
                             "(default 'probe'; use the phone name, "
                             "e.g. S20, when feeding the collector)")

    args = parser.parse_args()

    if args.probe_path:
        run_live_mode(None, args.probe_path, src=args.src)
    elif args.serial:
        run_live_mode(args.serial, None, src=args.src)
    elif args.ring:
        run_ring_mode(args.ring, src=args.src)
    elif args.perfetto:
        run_perfetto_mode(args.perfetto, src=args.src)


if __name__ == '__main__':
    main()
