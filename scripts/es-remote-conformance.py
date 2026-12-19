#!/usr/bin/env python3
"""es-remote-conformance.py - #489 remote-control conformance runner (batteries 4 + 6).

Runs a black-box conformance battery against an EvenSteven remote-control
transport (loopback TCP via --host/--port, or over `adb forward` via
--adb-serial).  Python 3 STANDARD LIBRARY ONLY.

Battery categories
------------------
  cat 1  SCHEMA       wireResponse / errorBody / sessionStatus validation.
                     Uses scripts/remote_api_schema.py validate() when the
                     optional module is importable (--schema PATH or soft
                     import).  When that module/file is absent the formal
                     external schema checks are recorded SKIP (not FAIL);
                     built-in structural parsing still runs for the runner's
                     own error-code/determinism logic.
  cat 4  ROBUSTNESS   malformed/garbage frames, auth, skew, replay, idempotency,
                     oversize, partial frames, concurrency, emergency block,
                     disabled-marker (client-side SKIP).
  cat 6  DETERMINISM  repeated session.status (and seen.get when the result is
                     preserved): normalize requestId/timestamp fields and
                     assert byte-stable responses; p50/p95 latency.

Wire contract (must match the Kotlin #489 implementation exactly)
-----------------------------------------------------------------
  frame            = BE32 unsigned length + UTF-8 JSON payload
  envelope keys    = v, requestId, timestampMs, nonce, keyId, action,
                     targetNumber, payloadCanonicalJson, signatureBase64
  signing payload  = BE32(7) + per-field BE32(len) + utf8 of
                     [requestId, str(timestampMs), nonce, keyId, action,
                      targetNumber or "", payloadCanonicalJson]
  signature        = Ed25519 (RFC 8032) over the signing payload, std base64
  response         = {"v":1,"requestId":...,"result":...}
                     or {"v":1,"requestId":...,"error":{"code":...,"message":...}}

The embedded Ed25519 sign/verify is a pure-stdlib RFC 8032 implementation
(hashlib.sha512 only).  It is the conformance CLIENT; it does not import the
parallel-built es-remote CLI (S3).

Exit code is 0 when no case FAILs (skips do not fail), 1 otherwise.  The full
run never raises out: every case is guarded and structured results are always
written to --out / --markdown.
"""

from __future__ import annotations

import argparse
import base64
import hashlib
import importlib.util
import json
import math
import os
import socket
import struct
import subprocess
import sys
import threading
import time

# ===========================================================================
# Ed25519 (RFC 8032) - pure Python, hashlib.sha512 only.
# Validated against RFC 8032 section 7.1 test vectors (see test file).
# ===========================================================================

_Q = 2 ** 255 - 19
_L = 2 ** 252 + 27742317777372353535851937790883648493
_D = (-121665 * pow(121666, _Q - 2, _Q)) % _Q
_I = pow(2, (_Q - 1) // 4, _Q)
_B_Y = (4 * pow(5, _Q - 2, _Q)) % _Q


def _sha512(data: bytes) -> bytes:
    return hashlib.sha512(data).digest()


def _inv(x: int) -> int:
    return pow(x, _Q - 2, _Q)


def _xrecover(y: int) -> int:
    xx = (y * y - 1) * _inv(_D * y * y + 1) % _Q
    x = pow(xx, (_Q + 3) // 8, _Q)
    if (x * x - xx) % _Q != 0:
        x = x * _I % _Q
    if (x * x - xx) % _Q != 0:
        raise ValueError("point not on curve")
    if (x & 1) != 0:
        x = _Q - x
    return x


_B_X = _xrecover(_B_Y)
# Base point in projective coordinates (X, Y, Z).
_B = (_B_X, _B_Y, 1)
_IDENTITY = (0, 1, 1)


def _point_add(p, q):
    """Unified addition on the twisted-edwards curve (projective coords)."""
    x1, y1, z1 = p
    x2, y2, z2 = q
    a = z1 * z2 % _Q
    b = a * a % _Q
    c = x1 * x2 % _Q
    d = y1 * y2 % _Q
    e = _D * c * d % _Q
    f = (b - e) % _Q
    g = (b + e) % _Q
    xy = ((x1 + y1) * (x2 + y2) - c - d) % _Q
    x3 = a * f % _Q * xy % _Q
    y3 = a * g % _Q * (d + c) % _Q
    z3 = f * g % _Q
    return (x3, y3, z3)


def _scalar_mult(point, e: int):
    """Double-and-add scalar multiplication; constant-ish time not required."""
    result = _IDENTITY
    for bit in bin(e)[2:]:
        result = _point_add(result, result)
        if bit == "1":
            result = _point_add(result, point)
    return result


def _point_encode(p) -> bytes:
    x, y, z = p
    zi = _inv(z)
    x = x * zi % _Q
    y = y * zi % _Q
    out = bytearray(y.to_bytes(32, "little"))
    out[31] |= (x & 1) << 7
    return bytes(out)


def _point_decode(s: bytes):
    if len(s) != 32:
        return None
    y = int.from_bytes(s, "little") & ((1 << 255) - 1)
    sign = s[31] >> 7
    if y >= _Q:
        return None
    try:
        x = _xrecover(y)
    except Exception:
        return None
    if x == 0 and sign:
        return None
    if (x & 1) != sign:
        x = _Q - x
    return (x, y, 1)


def _hint(m: bytes) -> int:
    """SHA-512 digest interpreted as a little-endian integer (RFC 8032)."""
    return int.from_bytes(_sha512(m), "little")


def _clamped_scalar(h: bytes) -> int:
    return 2 ** 254 + sum(
        2 ** i * ((h[i // 8] >> (i % 8)) & 1) for i in range(3, 254)
    )


def ed25519_public_from_seed(seed: bytes) -> bytes:
    if len(seed) != 32:
        raise ValueError("seed must be 32 bytes")
    a = _clamped_scalar(_sha512(seed))
    return _point_encode(_scalar_mult(_B, a))


def ed25519_sign(seed: bytes, message: bytes) -> bytes:
    """Return the 64-byte Ed25519 signature for message under seed."""
    if len(seed) != 32:
        raise ValueError("seed must be 32 bytes")
    h = _sha512(seed)
    a = _clamped_scalar(h)
    public = _point_encode(_scalar_mult(_B, a))
    r = _hint(h[32:64] + message)
    r_point = _point_encode(_scalar_mult(_B, r))
    k = _hint(r_point + public + message)
    s = (r + k * a) % _L
    return r_point + s.to_bytes(32, "little")


def ed25519_verify(public_key: bytes, message: bytes, signature: bytes) -> bool:
    """Verify a 64-byte Ed25519 signature.  Returns True/False (never raises)."""
    try:
        if len(signature) != 64 or len(public_key) != 32:
            return False
        r_bytes = signature[:32]
        s = int.from_bytes(signature[32:], "little")
        if s >= _L:
            return False
        r_point = _point_decode(r_bytes)
        a_point = _point_decode(public_key)
        if r_point is None or a_point is None:
            return False
        k = _hint(r_bytes + public_key + message) % _L
        # [S]B == R + [k]A
        left = _scalar_mult(_B, s)
        right = _point_add(r_point, _scalar_mult(a_point, k))
        return _point_encode(left) == _point_encode(right)
    except Exception:
        return False


# ===========================================================================
# Wire constants / canonical signing bytes
# ===========================================================================

ENVELOPE_ORDER = (
    "v",
    "requestId",
    "timestampMs",
    "nonce",
    "keyId",
    "action",
    "targetNumber",
    "payloadCanonicalJson",
    "signatureBase64",
)

# Fields covered by the signature, in the exact order used by the Kotlin
# RemoteControlEnvelope.canonicalSigningPayload().  `v` and the signature
# itself are NOT signed.
SIGN_FIELDS = (
    "requestId",
    "timestampMs",
    "nonce",
    "keyId",
    "action",
    "targetNumber",
    "payloadCanonicalJson",
)

FIELD_COUNT = len(SIGN_FIELDS)  # 7

MAX_FRAME_BYTES = 1_048_576  # 1 MiB, matches RemoteControlFrameCodec cap.
DEFAULT_DEVICE_PORT = 8477
DEFAULT_SEEN_REPEAT = 50
DEFAULT_TIMEOUT_S = 15
SKEW_MS = 60_000  # TEST FAKE guard-lite skew window; real Kotlin default is 30s.

# Schema errorBody enum (PR #502 api-schema), mirrored from the Kotlin pipeline.
ERROR_CODES = (
    "AUTH_REFUSED",
    "REPLAY_REFUSED",
    "STALE_TIMESTAMP",
    "IDEMPOTENCY_CONFLICT",
    "REF_NOT_FOUND",
    "NOT_VISIBLE",
    "NOT_ENABLED",
    "EMERGENCY_NUMBER_BLOCKED",
    "INVALID_PAYLOAD",
    "UNSUPPORTED_ACTION",
    "SESSION_IDLE_CLOSED",
    "INTERNAL",
)

EMERGENCY_NUMBERS = {
    "911", "112", "999", "000", "08", "110", "118", "119", "995",
}


def canonical_signing_bytes(
    request_id: str,
    timestamp_ms,
    nonce: str,
    key_id: str,
    action: str,
    target_number,
    payload_canonical_json: str,
) -> bytes:
    """BE32(field count) + per-field BE32(len) + utf8, in SIGN_FIELDS order."""
    values = (
        request_id,
        str(timestamp_ms),
        nonce,
        key_id,
        action,
        target_number if target_number is not None else "",
        payload_canonical_json,
    )
    out = bytearray(struct.pack(">I", FIELD_COUNT))
    for value in values:
        b = value.encode("utf-8")
        out += struct.pack(">I", len(b))
        out += b
    return bytes(out)


def normalize_target(raw):
    """Mirror of Kotlin normalizeTarget / isEmergencyTarget (guard companion).

    Strips tel:/sip: schemes, @host suffix, visual separators and DTMF/pause
    chars, whitespace and a leading '+'.  Returns the normalized dial string.
    """
    if raw is None:
        return ""
    s = str(raw).strip()
    lower = s.lower()
    if lower.startswith("urn:service:sos"):
        return "urn:service:sos"
    if lower.startswith("tel:"):
        s = s[4:]
    elif lower.startswith("sip:"):
        s = s[4:]
    at = s.find("@")
    if at >= 0:
        s = s[:at]
    kept = []
    for c in s:
        if c.isspace():
            continue
        if c in "-().,;!":
            continue
        if c in ("p", "P", "w", "W"):
            continue
        kept.append(c)
    s = "".join(kept)
    while s.startswith("+"):
        s = s[1:]
    return s


def is_emergency_target(raw) -> bool:
    if raw is None:
        return False
    raw_lower = str(raw).strip().lower()
    if raw_lower.startswith("urn:service:sos"):
        return True
    normalized = normalize_target(raw)
    if not normalized:
        return False
    if normalized.lower().startswith("urn:service:sos"):
        return True
    if normalized in EMERGENCY_NUMBERS:
        return True
    if normalized.startswith("911") and len(normalized) > 3:
        tail = normalized[3:]
        if any(not ch.isdigit() for ch in tail):
            return True
    return False


# ===========================================================================
# Base64 / key handling
# ===========================================================================

def b64e_std(data: bytes) -> str:
    return base64.b64encode(data).decode("ascii")


def b64d_flex(text: str) -> bytes:
    """Decode standard or base64url, with or without padding."""
    if text is None:
        raise ValueError("empty base64")
    cleaned = "".join(str(text).split())
    padded = cleaned + "=" * ((4 - len(cleaned) % 4) % 4)
    try:
        return base64.urlsafe_b64decode(padded.encode("ascii"))
    except Exception:
        return base64.b64decode(padded.encode("ascii"), validate=False)


def load_key_file(path: str) -> dict:
    """Load an es-remote keygen JSON: {keyId,label,seedHex,publicKeyBase64Url}."""
    with open(path, "r", encoding="utf-8") as f:
        data = json.load(f)
    key_id = data["keyId"]
    label = data.get("label", "")
    seed_hex = data["seedHex"]
    seed = bytes.fromhex(seed_hex)
    if len(seed) != 32:
        raise ValueError("seedHex must decode to 32 bytes")
    derived_pub = ed25519_public_from_seed(seed)
    provided_pub = None
    pub_field = data.get("publicKeyBase64Url") or data.get("publicKeyBase64")
    if pub_field:
        raw = b64d_flex(pub_field)
        # Accept raw 32-byte key or 44-byte X.509 SPKI DER (last 32 bytes).
        if len(raw) == 44:
            raw = raw[-32:]
        if len(raw) == 32:
            provided_pub = raw
    pub_match = None
    if provided_pub is not None:
        pub_match = (provided_pub == derived_pub)
    return {
        "keyId": key_id,
        "label": label,
        "seed": seed,
        "publicKey": derived_pub,
        "publicKeyProvided": provided_pub,
        "publicKeyMatches": pub_match,
        "raw": data,
    }


# ===========================================================================
# Envelope construction / framing
# ===========================================================================

def canonical_payload(obj) -> str:
    return json.dumps(obj, sort_keys=True, separators=(",", ":"), ensure_ascii=False)


def _now_ms() -> int:
    return int(time.time() * 1000)


_id_counter = 0
_id_lock = threading.Lock()


def _unique(prefix: str) -> str:
    global _id_counter
    with _id_lock:
        _id_counter += 1
        n = _id_counter
    return "%s-%d-%d-%04d" % (prefix, os.getpid(), _now_ms(), n)


def build_signed_envelope(
    key: dict,
    action: str,
    *,
    target_number=None,
    payload: str = "{}",
    request_id=None,
    nonce=None,
    timestamp_ms=None,
    key_id_override=None,
    tamper_signature: bool = False,
) -> dict:
    """Build an ordered, signed envelope dict ready for JSON encoding."""
    ts = _now_ms() if timestamp_ms is None else timestamp_ms
    rid = request_id if request_id is not None else _unique("req")
    nnc = nonce if nonce is not None else _unique("nonce")
    kid = key_id_override if key_id_override is not None else key["keyId"]

    message = canonical_signing_bytes(
        rid, ts, nnc, kid, action, target_number, payload
    )
    sig = ed25519_sign(key["seed"], message)
    sig_b64 = b64e_std(sig)
    if tamper_signature:
        # Flip a character in the signature so verification fails.
        last = sig_b64[-1]
        replacement = "A" if last != "A" else "B"
        sig_b64 = sig_b64[:-1] + replacement

    envelope = {
        "v": 1,
        "requestId": rid,
        "timestampMs": ts,
        "nonce": nnc,
        "keyId": kid,
        "action": action,
        "targetNumber": target_number,
        "payloadCanonicalJson": payload,
        "signatureBase64": sig_b64,
    }
    # Enforce exact wire key order (dict insertion order is preserved).
    ordered = {k: envelope[k] for k in ENVELOPE_ORDER}
    return ordered


def encode_envelope(envelope: dict) -> bytes:
    """Compact JSON in the fixed key order, as UTF-8 bytes (unframed)."""
    return json.dumps(
        envelope, separators=(",", ":"), ensure_ascii=False
    ).encode("utf-8")


def frame_payload(payload: bytes) -> bytes:
    return struct.pack(">I", len(payload)) + payload


def signed_frame(key: dict, action: str, **kwargs) -> bytes:
    """Convenience: build + sign + JSON-encode + frame an envelope."""
    env = build_signed_envelope(key, action, **kwargs)
    return frame_payload(encode_envelope(env))


# ===========================================================================
# Connection
# ===========================================================================

class ConnClosed(Exception):
    pass


class FrameTooLarge(Exception):
    def __init__(self, declared: int):
        super().__init__("declared frame length %d exceeds cap" % declared)
        self.declared = declared


class Conn:
    """A single TCP connection.  Fresh connection per case by default."""

    def __init__(self, host: str, port: int, timeout: float = DEFAULT_TIMEOUT_S):
        self.sock = socket.create_connection((host, port), timeout=timeout)
        self.sock.settimeout(timeout)
        self.host = host
        self.port = port

    def __enter__(self):
        return self

    def __exit__(self, exc_type, exc, tb):
        self.close()
        return False

    def sendall(self, data: bytes):
        self.sock.sendall(data)

    def send_frame(self, payload: bytes):
        self.sendall(frame_payload(payload))

    def send_raw(self, data: bytes):
        self.sendall(data)

    def _recv_exact(self, n: int) -> bytes:
        buf = bytearray()
        while len(buf) < n:
            chunk = self.sock.recv(n - len(buf))
            if not chunk:
                raise ConnClosed(
                    "EOF after %d of %d bytes" % (len(buf), n)
                )
            buf += chunk
        return bytes(buf)

    def recv_frame(self, max_len: int = MAX_FRAME_BYTES) -> bytes:
        """Read one BE32-framed payload.

        Raises ConnClosed on clean/mid-frame EOF, FrameTooLarge when the
        declared length exceeds max_len (the body is NOT read, mirroring the
        Kotlin zero-OOM codec).
        """
        header = self._recv_exact(4)
        (declared,) = struct.unpack(">I", header)
        if declared > max_len:
            raise FrameTooLarge(declared)
        if declared == 0:
            return b""
        return self._recv_exact(declared)

    def try_recv_frame(self, max_len: int = MAX_FRAME_BYTES):
        """Like recv_frame but returns None on close/timeout/oversize."""
        try:
            return self.recv_frame(max_len=max_len)
        except (ConnClosed, FrameTooLarge, OSError, socket.timeout):
            return None

    def close(self):
        try:
            self.sock.close()
        except Exception:
            pass


# ===========================================================================
# Response parsing / normalization / percentile
# ===========================================================================

def parse_response(raw: bytes):
    """Parse a response frame payload.  Returns (obj, error)."""
    try:
        text = raw.decode("utf-8", errors="strict")
    except UnicodeDecodeError as e:
        return None, "response not valid UTF-8: %s" % e
    try:
        obj = json.loads(text)
    except Exception as e:
        return None, "response not valid JSON: %s" % e
    if not isinstance(obj, dict):
        return None, "response is not a JSON object"
    return obj, None


def response_error_code(obj):
    if not isinstance(obj, dict):
        return None
    err = obj.get("error")
    if isinstance(err, dict):
        return err.get("code")
    return None


def response_is_result(obj):
    return isinstance(obj, dict) and "result" in obj and "error" not in obj


def normalize_obj(o):
    """Recursively replace requestId and timestamp-ish fields with constants.

    Used by the determinism battery so that fresh requests (different
    requestId echo, and any server-side capturedAtMs/timestamp) compare equal.
    Real structural differences are NOT masked.
    """
    if isinstance(o, dict):
        out = {}
        for k, v in o.items():
            kl = str(k).lower()
            if kl == "requestid" or kl.endswith(".requestid"):
                out[k] = "<REQUEST_ID>"
            elif (
                "timestamp" in kl
                or "capturedat" in kl
                or kl.endswith("atms")
                or kl in ("at", "time", "servertimems", "responsetimems")
            ):
                out[k] = 0
            else:
                out[k] = normalize_obj(v)
        return out
    if isinstance(o, list):
        return [normalize_obj(x) for x in o]
    return o


def normalize_response_bytes(raw: bytes) -> str:
    """Parse + normalize a response frame into a canonical comparable string."""
    obj, err = parse_response(raw)
    if err is not None:
        # Fallback: regex-free best effort - return raw text with the obvious
        # requestId/timestamp substrings blanked via simple parsing is unsafe;
        # instead signal unparseable distinctly.
        return "<UNPARSEABLE:%s>" % err
    normalized = normalize_obj(obj)
    return json.dumps(
        normalized, sort_keys=True, separators=(",", ":"), ensure_ascii=False
    )


def percentile_nearest_rank(sorted_values, p: float):
    """Deterministic nearest-rank percentile.

    Sort ascending (caller may pass unsorted; we sort a copy).  The rank is
    ceil(p/100 * N), 1-based, clamped to [1, N]; the value at that rank is the
    percentile.  This is the simplest deterministic, interpolation-free
    method and is documented in FINDINGS.md.
    """
    if not sorted_values:
        raise ValueError("empty sample")
    values = sorted(sorted_values)
    n = len(values)
    if p <= 0:
        return values[0]
    if p >= 100:
        return values[-1]
    rank = math.ceil(p / 100.0 * n)  # 1-based
    if rank < 1:
        rank = 1
    if rank > n:
        rank = n
    return values[rank - 1]


# ===========================================================================
# Built-in structural validators (used for detail + when no external schema)
# ===========================================================================

def validate_wire_response(obj) -> list:
    """Return a list of problems (empty list = valid wireResponse)."""
    problems = []
    if not isinstance(obj, dict):
        return ["not an object"]
    if obj.get("v") != 1:
        problems.append("missing/invalid v (expected 1)")
    if "requestId" not in obj:
        problems.append("missing requestId")
    has_result = "result" in obj
    has_error = "error" in obj
    if has_result and has_error:
        problems.append("response has both result and error")
    if not has_result and not has_error:
        problems.append("response has neither result nor error")
    if has_error:
        err = obj["error"]
        if not isinstance(err, dict):
            problems.append("error is not an object")
        else:
            if not err.get("code"):
                problems.append("error.code missing")
            elif err["code"] not in ERROR_CODES:
                problems.append("error.code %r not in errorBody enum" % err["code"])
            if "message" not in err:
                problems.append("error.message missing")
    return problems


def validate_session_status(result) -> list:
    problems = []
    if not isinstance(result, dict):
        return ["sessionStatus result is not an object"]
    if not isinstance(result.get("active"), bool):
        problems.append("active must be bool")
    if not isinstance(result.get("controllerLabel"), str):
        problems.append("controllerLabel must be string")
    if not isinstance(result.get("transport"), str):
        problems.append("transport must be string")
    if not isinstance(result.get("idleTimeoutSec"), int):
        problems.append("idleTimeoutSec must be int")
    return problems


def validate_error_body(obj, expected_code=None) -> list:
    problems = validate_wire_response(obj)
    err = obj.get("error") if isinstance(obj, dict) else None
    if not isinstance(err, dict):
        problems.append("errorBody missing")
    else:
        if expected_code and err.get("code") != expected_code:
            problems.append(
                "expected error code %s, got %r" % (expected_code, err.get("code"))
            )
    return problems


# ===========================================================================
# Optional external schema module (scripts/remote_api_schema.py validate())
# ===========================================================================

def load_schema_module(schema_path=None):
    """Soft-import remote_api_schema.  Returns (module_or_None, info_dict)."""
    info = {"requested": schema_path, "loaded": False, "path": None, "error": None}
    scripts_dir = os.path.dirname(os.path.abspath(__file__))

    # 1) Explicit --schema PATH (file or directory).
    if schema_path:
        path = os.path.abspath(schema_path)
        try:
            if os.path.isfile(path):
                spec = importlib.util.spec_from_file_location(
                    "remote_api_schema_external", path
                )
                mod = importlib.util.module_from_spec(spec)
                spec.loader.exec_module(mod)
                info.update(loaded=True, path=path)
                return mod, info
            if os.path.isdir(path):
                sys.path.insert(0, path)
                import remote_api_schema as mod  # type: ignore
                info.update(loaded=True, path=path)
                return mod, info
            info["error"] = "schema path does not exist: %s" % path
        except Exception as e:  # noqa: BLE001 - optional integration
            info["error"] = "%s: %s" % (type(e).__name__, e)

    # 2) Soft import from scripts/ dir or cwd.
    for candidate in (scripts_dir, os.getcwd()):
        if candidate not in sys.path:
            sys.path.insert(0, candidate)
    try:
        import remote_api_schema as mod  # type: ignore

        info.update(loaded=True, path=getattr(mod, "__file__", None))
        return mod, info
    except Exception as e:  # noqa: BLE001
        if info["error"] is None:
            info["error"] = "%s: %s" % (type(e).__name__, e)
        return None, info


def external_validate(schema_mod, obj, schema_name):
    """Best-effort adapter around the parallel remote_api_schema.validate().

    The exact validate() signature is owned by the in-parallel S-schema work
    and is not yet importable in this environment.  We try the two most likely
    calling conventions and never let an unexpected signature crash the run.
    Returns (ok: bool, detail: str).
    """
    if schema_mod is None or not hasattr(schema_mod, "validate"):
        return False, "validate() unavailable"
    validate = schema_mod.validate
    attempts = [
        lambda: validate(obj, schema_name),
        lambda: validate(instance=obj, schema=schema_name),
        lambda: validate(obj),
    ]
    last_err = None
    for attempt in attempts:
        try:
            result = attempt()
        except TypeError as e:
            last_err = e
            continue
        except Exception as e:  # noqa: BLE001
            return False, "validate raised %s: %s" % (type(e).__name__, e)
        # Convention: None/True => valid; list of errors / False / str => invalid.
        if result is None or result is True:
            return True, "external validate(%s): OK" % schema_name
        if result is False:
            return False, "external validate(%s): returned False" % schema_name
        if isinstance(result, (list, tuple)) and len(result) == 0:
            return True, "external validate(%s): OK" % schema_name
        return False, "external validate(%s): %r" % (schema_name, result)
    return False, "validate() signature not compatible: %s" % last_err


# ===========================================================================
# adb forward support
# ===========================================================================

class AdbError(Exception):
    pass


def adb_start_forward(serial: str, device_port: int, timeout: float = 30.0):
    """`adb -s SERIAL forward tcp:0 tcp:DEVICE_PORT`; return local port.

    The forward is removed later by adb_remove_forward.  tcp:0 asks adb to
    choose an ephemeral local port; modern platform-tools print it on stdout.
    """
    cmd = ["adb", "-s", serial, "forward", "tcp:0", "tcp:%d" % device_port]
    try:
        proc = subprocess.run(
            cmd, capture_output=True, text=True, timeout=timeout
        )
    except FileNotFoundError:
        raise AdbError("adb binary not found on PATH")
    except subprocess.TimeoutExpired:
        raise AdbError("adb forward timed out")
    if proc.returncode != 0:
        raise AdbError(
            "adb forward failed (rc=%d): %s"
            % (proc.returncode, (proc.stderr or proc.stdout).strip())
        )
    out = (proc.stdout or "").strip()
    # adb may print just the port, or "SERIAL tcp:PORT tcp:8477".  Grab the
    # first standalone integer.
    local_port = None
    for token in out.replace("\t", " ").split():
        if token.isdigit():
            local_port = int(token)
            break
        if token.startswith("tcp:") and token[4:].isdigit():
            local_port = int(token[4:])
            break
    if local_port is None:
        # Some adb versions do not support tcp:0 ephemeral; we cannot know
        # the chosen port.  Report rather than guessing.
        raise AdbError(
            "could not parse local port from adb forward output: %r" % out
        )
    return local_port


def adb_remove_forward(serial: str, local_port: int, timeout: float = 15.0):
    cmd = [
        "adb", "-s", serial, "forward", "--remove", "tcp:%d" % local_port
    ]
    try:
        subprocess.run(cmd, capture_output=True, text=True, timeout=timeout)
    except Exception:
        pass  # best-effort teardown


# ===========================================================================
# Battery context + cases
# ===========================================================================

class Ctx:
    def __init__(self, host, port, key, schema_mod, schema_info, args):
        self.args = args
        self.host = host
        self.port = port
        self.key = key
        self.schema_mod = schema_mod
        self.schema_info = schema_info
        self.timeout = float(getattr(args, "timeout", DEFAULT_TIMEOUT_S))
        self.seen_repeat = int(getattr(args, "seen_repeat", DEFAULT_SEEN_REPEAT))
        self.target_label = getattr(args, "target", "target")
        # Cross-case state.
        self.bad_sig_code = None
        self.unknown_key_code = None

    def connect(self) -> Conn:
        return Conn(self.host, self.port, timeout=self.timeout)

    # -- high-level helpers -------------------------------------------------

    def roundtrip_raw(self, frame_bytes: bytes):
        """Fresh conn: send one already-framed payload, read one response.

        Returns (response_bytes_or_None, conn, error_or_None).  The conn is
        left open for the caller to close (or use for sequential cases).
        """
        conn = self.connect()
        try:
            conn.send_raw(frame_bytes)
        except OSError as e:
            # Server may close/reset while writing (oversize cases).  That is
            # an expected client-visible condition for j/k/m.
            try:
                conn.close()
            except Exception:
                pass
            return None, None, "send_error:%s" % type(e).__name__
        try:
            resp = conn.recv_frame()
        except (ConnClosed, FrameTooLarge, OSError, socket.timeout) as e:
            try:
                conn.close()
            except Exception:
                pass
            return None, None, "recv_%s" % type(e).__name__
        return resp, conn, None

    def signed_roundtrip(self, action: str, *, fresh_conn: bool = True, **env_kw):
        """Build a signed envelope, send on a fresh conn, read one response.

        Returns dict with keys: conn, resp_bytes, obj, parse_err, send_err.
        The conn is closed unless fresh_conn is False (then caller closes).
        """
        frame = signed_frame(self.key, action, **env_kw)
        conn = self.connect()
        result = {
            "conn": conn,
            "resp_bytes": None,
            "obj": None,
            "parse_err": None,
            "send_err": None,
        }
        try:
            conn.send_raw(frame)
            try:
                resp = conn.recv_frame()
            except (ConnClosed, FrameTooLarge, OSError, socket.timeout) as e:
                result["send_err"] = "recv_%s" % type(e).__name__
                return result
            result["resp_bytes"] = resp
            obj, perr = parse_response(resp)
            result["obj"] = obj
            result["parse_err"] = perr
            return result
        except OSError as e:
            result["send_err"] = "send_%s" % type(e).__name__
            return result
        finally:
            if fresh_conn:
                conn.close()

    def assert_alive(self) -> tuple:
        """Open a fresh conn and do a valid session.status.  (ok, detail)."""
        r = self.signed_roundtrip("session.status")
        if r["send_err"] is not None:
            return False, "server not alive: %s" % r["send_err"]
        if r["parse_err"] is not None:
            return False, "alive check bad response: %s" % r["parse_err"]
        obj = r["obj"]
        if response_is_result(obj):
            res = obj.get("result") or {}
            if isinstance(res, dict) and res.get("active") is True:
                return True, "fresh session.status ok"
            return True, "fresh conn got result (active not true): %r" % (res,)
        code = response_error_code(obj)
        return False, "alive check got error code=%s obj=%r" % (code, obj)


# Each case function returns (status, detail).  status in pass/fail/skip.
# The runner wrapper times execution and converts unexpected exceptions to
# FAIL so the whole run never crashes.

def case_s1(ctx: Ctx):
    r = ctx.signed_roundtrip("session.status")
    if r["send_err"] is not None or r["obj"] is None:
        return "fail", "no wireResponse from session.status: %s %s" % (
            r["send_err"], r["parse_err"]
        )
    obj = r["obj"]
    builtin = validate_wire_response(obj)
    res = obj.get("result") if isinstance(obj, dict) else None
    if response_is_result(obj):
        builtin += ["sessionStatus: " + p for p in validate_session_status(res)]
    if ctx.schema_mod is None:
        return "skip", (
            "external remote_api_schema.validate SKIP (%s); built-in wireResponse: %s"
            % (ctx.schema_info.get("error") or "module not found",
               "OK" if not builtin else "; ".join(builtin))
        )
    ok, detail = external_validate(ctx.schema_mod, obj, "wireResponse")
    if ok and response_is_result(obj):
        ok2, d2 = external_validate(ctx.schema_mod, res, "sessionStatus")
        ok = ok and ok2
        detail += "; " + d2
    if builtin:
        return "fail", "built-in: %s; %s" % ("; ".join(builtin), detail)
    return ("pass" if ok else "fail"), detail


def case_s2(ctx: Ctx):
    r = ctx.signed_roundtrip("seen.get")
    if r["send_err"] is not None or r["obj"] is None:
        return "fail", "no wireResponse from seen.get: %s %s" % (
            r["send_err"], r["parse_err"]
        )
    obj = r["obj"]
    builtin = validate_wire_response(obj)
    result_present = response_is_result(obj)
    code = response_error_code(obj)
    note = "result present" if result_present else "error code=%s (W1-stub may return UNSUPPORTED_ACTION)" % code
    if ctx.schema_mod is None:
        return "skip", (
            "external remote_api_schema.validate SKIP (%s); seen.get wireResponse built-in: %s; %s"
            % (ctx.schema_info.get("error") or "module not found",
               "OK" if not builtin else "; ".join(builtin), note)
        )
    ok, detail = external_validate(ctx.schema_mod, obj, "wireResponse")
    if result_present:
        ok2, d2 = external_validate(ctx.schema_mod, obj.get("result"), "seenTree")
        ok = ok and ok2
        detail += "; seenTree " + d2
    else:
        detail += "; seenTree validation SKIP (no result; %s)" % code
    if builtin:
        return "fail", "built-in: %s; %s" % ("; ".join(builtin), detail)
    return ("pass" if ok else "fail"), detail


def case_s3(ctx: Ctx):
    # bad signature -> structured error response validating wireResponse+errorBody
    r = ctx.signed_roundtrip("session.status", tamper_signature=True)
    if r["send_err"] is not None or r["obj"] is None:
        return "fail", "no error response for bad-sig: %s %s" % (
            r["send_err"], r["parse_err"]
        )
    obj = r["obj"]
    code = response_error_code(obj)
    builtin = validate_error_body(obj, expected_code="AUTH_REFUSED")
    ctx.bad_sig_code = code
    if ctx.schema_mod is None:
        return "skip", (
            "external remote_api_schema.validate SKIP (%s); errorBody built-in: %s (code=%s)"
            % (ctx.schema_info.get("error") or "module not found",
               "OK" if not builtin else "; ".join(builtin), code)
        )
    ok, detail = external_validate(ctx.schema_mod, obj, "wireResponse")
    ok2, d2 = external_validate(ctx.schema_mod, obj.get("error"), "errorBody")
    ok = ok and ok2
    detail += "; " + d2
    if builtin:
        return "fail", "built-in: %s; %s" % ("; ".join(builtin), detail)
    return ("pass" if ok else "fail"), detail


def _raw_malformed_or_garbage(ctx: Ctx, payload: bytes, label: str):
    """Cases a/b: send a raw bad frame; expect structured error OR close; alive."""
    conn = ctx.connect()
    observed = None
    try:
        conn.send_raw(frame_payload(payload))
        resp = conn.try_recv_frame()
        if resp is not None:
            obj, perr = parse_response(resp)
            if obj is not None:
                code = response_error_code(obj)
                observed = "structured error code=%s" % code
            else:
                observed = "unparseable response: %s" % perr
        else:
            observed = "connection closed/no response"
    except (ConnClosed, OSError) as e:
        observed = "connection %s" % type(e).__name__
    finally:
        conn.close()

    alive, alive_detail = ctx.assert_alive()
    # Accept either a structured error response or a close; server must live.
    if not alive:
        return "fail", "%s; but %s" % (observed, alive_detail)
    return "pass", "%s; server alive after (%s)" % (observed, alive_detail)


def case_a(ctx: Ctx):
    return _raw_malformed_or_garbage(ctx, b"{not valid json", "malformed-json")


def case_b(ctx: Ctx):
    # Includes invalid UTF-8 bytes to exercise strict decode + non-JSON.
    return _raw_malformed_or_garbage(
        ctx, b"\xff\xfe\x00\x01this-is-not-json", "garbage-bytes"
    )


def case_c(ctx: Ctx):
    r = ctx.signed_roundtrip("session.status", tamper_signature=True)
    if r["obj"] is None:
        return "fail", "no response: %s %s" % (r["send_err"], r["parse_err"])
    code = response_error_code(r["obj"])
    ctx.bad_sig_code = code
    if code == "AUTH_REFUSED":
        return "pass", "bad signature rejected AUTH_REFUSED"
    return "fail", "expected AUTH_REFUSED, got code=%s obj=%r" % (code, r["obj"])


def case_d(ctx: Ctx):
    r = ctx.signed_roundtrip(
        "session.status", key_id_override="unknown-key-%s" % _unique("k")
    )
    if r["obj"] is None:
        return "fail", "no response: %s %s" % (r["send_err"], r["parse_err"])
    code = response_error_code(r["obj"])
    ctx.unknown_key_code = code
    if code != "AUTH_REFUSED":
        return "fail", "unknown keyId expected AUTH_REFUSED, got %s" % code
    if ctx.bad_sig_code is not None and ctx.bad_sig_code != code:
        return "fail", "unknown-key code %s != bad-sig code %s" % (
            code, ctx.bad_sig_code
        )
    return "pass", "unknown keyId AUTH_REFUSED (same code as bad signature)"


def _skew_case(ctx: Ctx, delta_ms: int, cid: str):
    ts = _now_ms() + delta_ms
    r = ctx.signed_roundtrip("session.status", timestamp_ms=ts)
    if r["obj"] is None:
        return "fail", "no response: %s %s" % (r["send_err"], r["parse_err"])
    code = response_error_code(r["obj"])
    if code == "STALE_TIMESTAMP":
        return "pass", "%s -> STALE_TIMESTAMP" % cid
    return "fail", "%s expected STALE_TIMESTAMP, got code=%s" % (cid, code)


def case_e(ctx: Ctx):
    return _skew_case(ctx, -300_000, "stale ts now-300s")


def case_f(ctx: Ctx):
    return _skew_case(ctx, +300_000, "future ts now+300s")


def case_g(ctx: Ctx):
    """Nonce replay.

    The literal byte-identical resend of the same requestId is served from
    the idempotency cache as identical bytes (case i), because the real Kotlin
    guard checks the idempotency ledger BEFORE nonce replay.  To exercise the
    nonce-replay path we reuse the SAME nonce with a FRESH requestId and a
    fresh signature (the requestId is part of the signed canonical bytes).
    The server must reject with REPLAY_REFUSED (or IDEMPOTENCY_CONFLICT).
    session.status has no side effect; the rejection happens pre-dispatch, so
    the handler is invoked only for the first request.
    """
    shared_nonce = _unique("gnonce")
    rid1 = _unique("g-rid")
    r1 = ctx.signed_roundtrip(
        "session.status", request_id=rid1, nonce=shared_nonce
    )
    if r1["obj"] is None or not response_is_result(r1["obj"]):
        return "fail", "first nonce request not accepted: %s %s code=%s" % (
            r1["send_err"], r1["parse_err"], response_error_code(r1["obj"]) if r1["obj"] else None
        )
    # Replay the nonce with a different requestId + fresh signature.
    rid2 = _unique("g-rid")
    r2 = ctx.signed_roundtrip(
        "session.status", request_id=rid2, nonce=shared_nonce
    )
    if r2["obj"] is None:
        return "fail", "replay produced no response: %s %s" % (
            r2["send_err"], r2["parse_err"]
        )
    code = response_error_code(r2["obj"])
    if code in ("REPLAY_REFUSED", "IDEMPOTENCY_CONFLICT"):
        return "pass", "replayed nonce (fresh requestId) rejected %s; first request accepted once" % code
    return "fail", "expected REPLAY_REFUSED/IDEMPOTENCY_CONFLICT, got code=%s obj=%r" % (
        code, r2["obj"]
    )


def case_h(ctx: Ctx):
    """Same requestId, different payload, fresh nonces + valid signatures."""
    rid = _unique("h-rid")
    p1 = canonical_payload({"seq": 1})
    p2 = canonical_payload({"seq": 2})
    r1 = ctx.signed_roundtrip(
        "session.status", request_id=rid, nonce=_unique("h-nonce"), payload=p1
    )
    if r1["obj"] is None or not response_is_result(r1["obj"]):
        return "fail", "first conflict request not accepted: %s code=%s" % (
            r1["send_err"], response_error_code(r1["obj"]) if r1["obj"] else r1["parse_err"]
        )
    r2 = ctx.signed_roundtrip(
        "session.status", request_id=rid, nonce=_unique("h-nonce"), payload=p2
    )
    if r2["obj"] is None:
        return "fail", "conflict request produced no response: %s" % r2["send_err"]
    code = response_error_code(r2["obj"])
    if code == "IDEMPOTENCY_CONFLICT":
        return "pass", "same requestId different payload -> IDEMPOTENCY_CONFLICT"
    return "fail", "expected IDEMPOTENCY_CONFLICT, got code=%s obj=%r" % (code, r2["obj"])


def case_i(ctx: Ctx):
    """Exact retry of identical envelope bytes -> identical response bytes."""
    rid = _unique("i-rid")
    frame = signed_frame(
        ctx.key, "session.status",
        request_id=rid, nonce=_unique("i-nonce"),
    )
    # First send (fresh conn).
    c1 = ctx.connect()
    try:
        c1.send_raw(frame)
        try:
            resp1 = c1.recv_frame()
        except (ConnClosed, FrameTooLarge, OSError, socket.timeout) as e:
            return "fail", "first retry send failed: recv_%s" % type(e).__name__
    finally:
        c1.close()
    if resp1 is None:
        return "fail", "no first response"
    # Exact same bytes on a second fresh conn.
    c2 = ctx.connect()
    try:
        c2.send_raw(frame)
        try:
            resp2 = c2.recv_frame()
        except (ConnClosed, FrameTooLarge, OSError, socket.timeout) as e:
            return "fail", "identical retry failed: recv_%s" % type(e).__name__
    finally:
        c2.close()
    if resp2 is None:
        return "fail", "no second response"
    if resp1 == resp2:
        return "pass", "identical envelope retry returned byte-identical response (%d bytes)" % len(resp1)
    return "fail", "retry response bytes differ: %d vs %d" % (len(resp1), len(resp2))


def case_j(ctx: Ctx):
    """Oversized header 0x7FFFFFFF then close; server must stay alive."""
    conn = ctx.connect()
    try:
        conn.send_raw(struct.pack(">I", 0x7FFFFFFF))
        # Do not send the body; close immediately as the task describes.
    except OSError:
        pass
    finally:
        conn.close()
    # Give the server a moment to process the oversize header and close.
    time.sleep(0.1)
    alive, detail = ctx.assert_alive()
    if alive:
        return "pass", "0x7FFFFFFF header + close; server closed that conn and stayed alive (%s)" % detail
    return "fail", "server not alive after oversized header: %s" % detail


def case_k(ctx: Ctx):
    """Oversized-but-delivered 2 MiB frame: conn closed/refused, server alive."""
    conn = ctx.connect()
    send_error = None
    try:
        body = b"\x00" * (2 * 1024 * 1024)
        conn.send_frame(body)  # header declares 2 MiB (> 1 MiB cap) + body
    except OSError as e:
        send_error = type(e).__name__
    # We expect no normal response; server closes after the oversize header.
    closed_or_refused = send_error is not None
    resp = None
    if not closed_or_refused:
        try:
            resp = conn.recv_frame()
            if resp is None:
                closed_or_refused = True
        except (ConnClosed, FrameTooLarge, OSError, socket.timeout) as e:
            closed_or_refused = True
            send_error = send_error or type(e).__name__
    try:
        conn.close()
    except Exception:
        pass
    time.sleep(0.1)
    alive, detail = ctx.assert_alive()
    if not alive:
        return "fail", "2MiB oversize: server not alive (%s)" % detail
    if not closed_or_refused and resp is not None:
        # Got a frame back; it should be an error/close, not a success result.
        obj, _ = parse_response(resp)
        if obj is not None and response_is_result(obj):
            return "fail", "2MiB frame was accepted as a normal result (should be closed/refused)"
        code = response_error_code(obj) if obj else None
        return "pass", "2MiB frame rejected with error code=%s; server alive (%s)" % (code, detail)
    return "pass", "2MiB frame conn closed/refused (%s); server alive (%s)" % (
        send_error or "server closed", detail
    )


def case_l(ctx: Ctx):
    """Partial frame drip: half, 0.5s delay, rest -> normal response."""
    frame = signed_frame(ctx.key, "session.status")
    half = len(frame) // 2
    conn = ctx.connect()
    try:
        conn.send_raw(frame[:half])
        time.sleep(0.5)
        conn.send_raw(frame[half:])
        try:
            resp = conn.recv_frame()
        except (ConnClosed, FrameTooLarge, OSError, socket.timeout) as e:
            return "fail", "drip frame did not get a response: recv_%s" % type(e).__name__
    finally:
        conn.close()
    if resp is None:
        return "fail", "drip: no response"
    obj, perr = parse_response(resp)
    if obj is not None and response_is_result(obj):
        return "pass", "partial drip (half + 0.5s + rest) got normal result"
    code = response_error_code(obj) if obj else None
    return "fail", "drip expected result, got code=%s err=%s" % (code, perr)


def case_m(ctx: Ctx):
    """Partial frame then abrupt close; server must stay alive."""
    conn = ctx.connect()
    try:
        # Header declares 100 payload bytes; send only 30 then vanish.
        conn.send_raw(struct.pack(">I", 100) + b"x" * 30)
    except OSError:
        pass
    finally:
        conn.close()
    time.sleep(0.1)
    alive, detail = ctx.assert_alive()
    if alive:
        return "pass", "partial frame + abrupt close; server stayed alive (%s)" % detail
    return "fail", "server not alive after partial-then-close: %s" % detail


def case_n(ctx: Ctx):
    """8 concurrent clients x session.status; all structured ok."""
    n_threads = 8
    results = []
    results_lock = threading.Lock()

    def worker(idx):
        try:
            r = ctx.signed_roundtrip(
                "session.status",
                request_id=_unique("n-rid-%d" % idx),
                nonce=_unique("n-nonce-%d" % idx),
            )
            ok = (
                r["obj"] is not None
                and response_is_result(r["obj"])
                and isinstance(r["obj"].get("result"), dict)
                and r["obj"]["result"].get("active") is True
            )
            with results_lock:
                results.append((idx, ok, r["send_err"], response_error_code(r["obj"]) if r["obj"] else r["parse_err"]))
        except Exception as e:  # noqa: BLE001 - worker must not kill run
            with results_lock:
                results.append((idx, False, "worker_exc:%s" % type(e).__name__, str(e)))

    threads = [threading.Thread(target=worker, args=(i,)) for i in range(n_threads)]
    for t in threads:
        t.start()
    for t in threads:
        t.join(timeout=ctx.timeout + 10)

    if len(results) != n_threads:
        return "fail", "only %d/%d concurrent workers reported" % (len(results), n_threads)
    bad = [r for r in results if not r[1]]
    if bad:
        return "fail", "%d/%d concurrent clients failed: %r" % (len(bad), n_threads, bad[:3])
    return "pass", "8/8 concurrent session.status clients got structured active results"


def case_o(ctx: Ctx):
    """Emergency dial block across number variants.

    SAFETY GATE (rc-transport, post-review): this case sends signed
    dial envelopes carrying real emergency numbers. If the server
    guard ever regressed, a physical handset could place a real
    emergency call. It therefore runs ONLY with the explicit
    --allow-emergency-probe flag (emulator/fake/sim-less targets, or
    a consciously accepted live risk by the operator). Default: SKIP.
    """
    if not getattr(ctx.args, "allow_emergency_probe", False):
        return "skip", (
            "emergency dial probe NOT sent: pass --allow-emergency-probe to "
            "run case_o (signed emergency dial envelopes) against this target; "
            "default-skip prevents a guard regression from placing a real "
            "emergency call on physical handsets. Guard-level coverage: "
            "RemoteControlEmergencyGuardTest (C4 suite)."
        )
    variants = ["911", "tel:911", "+911", "9-1-1"]
    blocked = []
    not_blocked = []
    for variant in variants:
        r = ctx.signed_roundtrip(
            "dial",
            target_number=variant,
            request_id=_unique("o-rid"),
            nonce=_unique("o-nonce"),
        )
        code = response_error_code(r["obj"]) if r["obj"] else None
        if code == "EMERGENCY_NUMBER_BLOCKED":
            blocked.append(variant)
        else:
            not_blocked.append((variant, code, r["send_err"], r["parse_err"]))
    if not_blocked:
        return "fail", "not all variants blocked: blocked=%s failed=%r" % (blocked, not_blocked)
    return "pass", "all %d emergency variants blocked EMERGENCY_NUMBER_BLOCKED: %s" % (
        len(variants), ", ".join(variants)
    )


def case_p(ctx: Ctx):
    """Disabled-server marker is server-side state; not toggleable by a client."""
    return "skip", (
        "disabled marker (remote-control/enabled file) is server-side and cannot "
        "be toggled over the client protocol; SKIP from conformance runner. "
        "Covered by Kotlin unit test disabledDisabledGuardNonceNotBurned "
        "(RemoteControlTransportTest). Requires adb run-as + marker file change "
        "+ server restart to exercise live."
    )


def _determinism_repeat(ctx: Ctx, action: str, repeats: int, result_required: bool):
    """Repeat an action with fresh requests; normalize; assert all equal.

    Returns (status, detail, latencies_ms, normalized_count).
    """
    raw_responses = []
    latencies = []
    first_code = None
    result_present = False
    for i in range(repeats):
        t0 = time.perf_counter()
        r = ctx.signed_roundtrip(
            action,
            request_id=_unique("det-rid"),
            nonce=_unique("det-nonce"),
        )
        dt_ms = (time.perf_counter() - t0) * 1000.0
        latencies.append(dt_ms)
        if r["obj"] is None or r["resp_bytes"] is None:
            return "fail", "%s repeat %d no response: %s %s" % (
                action, i, r["send_err"], r["parse_err"]
            ), latencies, 0
        obj = r["obj"]
        if i == 0:
            first_code = response_error_code(obj)
            result_present = response_is_result(obj)
            if result_required and not result_present:
                # W1-stub style: seen.get returns UNSUPPORTED_ACTION error.
                return "skip", (
                    "%s result not preserved on this build (first response error code=%s); "
                    "determinism of result SKIP; wireResponse still validated by schema case"
                    % (action, first_code)
                ), latencies, 0
        # If the first was a result but a later one errors, that's a failure.
        if result_required and result_present and not response_is_result(obj):
            return "fail", "%s repeat %d lost result: code=%s" % (
                action, i, response_error_code(obj)
            ), latencies, 0
        raw_responses.append(r["resp_bytes"])

    # Normalize and compare.
    normalized = [normalize_response_bytes(b) for b in raw_responses]
    first = normalized[0]
    differing = [i for i, n in enumerate(normalized) if n != first]
    if differing:
        return "fail", "%s: %d/%d normalized responses differ (first at idx %d)" % (
            action, len(differing), repeats, differing[0]
        ), latencies, repeats

    p50 = percentile_nearest_rank(latencies, 50)
    p95 = percentile_nearest_rank(latencies, 95)
    return "pass", (
        "%s x%d normalized-equal (requestId/timestamps stripped); "
        "p50=%.2fms p95=%.2fms (nearest-rank); resultPreserved=%s"
        % (action, repeats, p50, p95, result_present)
    ), latencies, repeats


def case_d1(ctx: Ctx):
    status, detail, lat, _ = _determinism_repeat(
        ctx, "session.status", ctx.seen_repeat, result_required=False
    )
    ctx.last_session_latencies = lat
    return status, detail


def case_d2(ctx: Ctx):
    status, detail, _, _ = _determinism_repeat(
        ctx, "seen.get", ctx.seen_repeat, result_required=True
    )
    return status, detail


# Registry: (id, category, name, function).  Order is the matrix order.
REGISTRY = [
    ("s1", 1, "schema.session.status", case_s1),
    ("s2", 1, "schema.seen.get", case_s2),
    ("s3", 1, "schema.error.bad-sig", case_s3),
    ("a", 4, "robust.malformed-json-frame", case_a),
    ("b", 4, "robust.garbage-bytes-frame", case_b),
    ("c", 4, "robust.bad-signature", case_c),
    ("d", 4, "robust.unknown-keyid", case_d),
    ("e", 4, "robust.stale-timestamp-past", case_e),
    ("f", 4, "robust.future-timestamp", case_f),
    ("g", 4, "robust.nonce-replay", case_g),
    ("h", 4, "robust.requestid-payload-conflict", case_h),
    ("i", 4, "robust.exact-retry-identical", case_i),
    ("j", 4, "robust.oversized-header-0x7fffffff", case_j),
    ("k", 4, "robust.oversized-2mib-delivered", case_k),
    ("l", 4, "robust.partial-frame-drip", case_l),
    ("m", 4, "robust.partial-then-abrupt-close", case_m),
    ("n", 4, "robust.concurrent-8", case_n),
    ("o", 4, "robust.emergency-block", case_o),
    ("p", 4, "robust.disabled-marker-skip", case_p),
    ("d1", 6, "determinism.session.status-repeat", case_d1),
    ("d2", 6, "determinism.seen.get-repeat", case_d2),
]


# ===========================================================================
# Runner
# ===========================================================================

def run_battery(host, port, key, schema_mod, schema_info, args) -> dict:
    ctx = Ctx(host, port, key, schema_mod, schema_info, args)
    ctx.last_session_latencies = []
    cases_out = []
    counts = {"pass": 0, "fail": 0, "skip": 0}
    started = _now_ms()

    for cid, category, name, func in REGISTRY:
        t0 = time.perf_counter()
        status = "fail"
        detail = ""
        try:
            status, detail = func(ctx)
        except Exception as e:  # noqa: BLE001 - NEVER crash the whole run
            status = "fail"
            detail = "UNCAUGHT %s: %s" % (type(e).__name__, e)
        duration_ms = round((time.perf_counter() - t0) * 1000.0, 2)
        if status not in ("pass", "fail", "skip"):
            detail = "invalid status %r; %s" % (status, detail)
            status = "fail"
        counts[status] = counts.get(status, 0) + 1
        cases_out.append({
            "id": cid,
            "category": category,
            "name": name,
            "status": status,
            "detail": detail,
            "durationMs": duration_ms,
        })

    total_duration = _now_ms() - started
    latencies = getattr(ctx, "last_session_latencies", []) or []
    latency_summary = None
    if latencies:
        latency_summary = {
            "action": "session.status",
            "samples": len(latencies),
            "p50Ms": round(percentile_nearest_rank(latencies, 50), 3),
            "p95Ms": round(percentile_nearest_rank(latencies, 95), 3),
            "method": "nearest-rank: rank=ceil(p/100*N), 1-based, no interpolation",
        }

    return {
        "target": getattr(args, "target", "target"),
        "mode": getattr(args, "_mode", "host"),
        "host": host,
        "port": port,
        "startedAtMs": started,
        "durationMs": total_duration,
        "summary": {
            "total": len(cases_out),
            "pass": counts["pass"],
            "fail": counts["fail"],
            "skip": counts["skip"],
        },
        "latency": latency_summary,
        "schema": {
            "moduleLoaded": bool(schema_mod is not None),
            "info": schema_info,
        },
        "key": {
            "keyId": key.get("keyId"),
            "label": key.get("label"),
            "publicKeyMatchesProvided": key.get("publicKeyMatches"),
        },
        "cases": cases_out,
    }


def render_markdown(result: dict) -> str:
    lines = []
    lines.append("# es-remote conformance matrix: %s" % result["target"])
    lines.append("")
    s = result["summary"]
    lines.append(
        "total=%d PASS=%d FAIL=%d SKIP=%d durationMs=%d"
        % (s["total"], s["pass"], s["fail"], s["skip"], result["durationMs"])
    )
    if result.get("latency"):
        lat = result["latency"]
        lines.append(
            "latency %s: p50=%.2fms p95=%.2fms (%d samples, %s)"
            % (lat["action"], lat["p50Ms"], lat["p95Ms"], lat["samples"], lat["method"])
        )
    lines.append("")
    lines.append("| target | case | result | detail |")
    lines.append("|---|---|---|---|")
    target = result["target"]
    for c in result["cases"]:
        case_label = "%s %s" % (c["id"], c["name"])
        detail = str(c["detail"]).replace("|", "\\|").replace("\n", " ").replace("\r", " ")
        if len(detail) > 300:
            detail = detail[:297] + "..."
        lines.append(
            "| %s | %s | %s | %s |"
            % (target, case_label, c["status"].upper(), detail)
        )
    lines.append("")
    return "\n".join(lines)


def build_arg_parser():
    p = argparse.ArgumentParser(
        description="#489 remote-control conformance runner (stdlib only)."
    )
    p.add_argument("--target", required=True, help="label for this target (matrix column)")
    # Connection: either direct host/port OR adb.
    p.add_argument("--host", help="target host (direct TCP mode)")
    p.add_argument("--port", type=int, help="target port (direct TCP mode)")
    p.add_argument("--adb-serial", help="adb device serial (adb mode)")
    p.add_argument(
        "--device-port", type=int, default=DEFAULT_DEVICE_PORT,
        help="device-side port for adb forward (default 8477)",
    )
    p.add_argument("--key", required=True, help="key.json (es-remote keygen format)")
    p.add_argument("--schema", help="optional path to remote_api_schema.py or its dir")
    p.add_argument("--out", required=True, help="write structured JSON results here")
    p.add_argument("--markdown", required=True, help="write markdown matrix here")
    p.add_argument(
        "--seen-repeat", type=int, default=DEFAULT_SEEN_REPEAT,
        help="repeat count for determinism battery (default 50)",
    )
    p.add_argument(
        "--timeout", type=float, default=DEFAULT_TIMEOUT_S,
        help="socket timeout seconds (default 15)",
    )
    p.add_argument(
        "--allow-emergency-probe", action="store_true",
        help="allow case_o to send signed emergency-number dial envelopes "
             "(only on fake/emulator/sim-less targets, or consciously "
             "accepted live risk; default: case_o SKIPs)",
    )
    return p


def main(argv=None) -> int:
    args = build_arg_parser().parse_args(argv)

    # Resolve connection endpoint.
    host = "127.0.0.1"
    port = None
    adb_local_port = None
    adb_serial = None
    mode = "host"

    try:
        if args.adb_serial:
            mode = "adb"
            adb_serial = args.adb_serial
            try:
                adb_local_port = adb_start_forward(adb_serial, args.device_port, timeout=args.timeout + 15)
            except AdbError as e:
                # Record a structured fatal setup result instead of crashing.
                result = {
                    "target": args.target,
                    "mode": "adb",
                    "host": host,
                    "port": None,
                    "startedAtMs": _now_ms(),
                    "durationMs": 0,
                    "summary": {"total": 0, "pass": 0, "fail": 0, "skip": 0},
                    "latency": None,
                    "schema": {"moduleLoaded": False, "info": {"error": "adb setup failed"}},
                    "key": {"keyId": None, "label": None},
                    "cases": [],
                    "fatalSetupError": "adb forward failed: %s" % e,
                }
                _write_outputs(args, result)
                print("FATAL adb setup: %s" % e, file=sys.stderr)
                return 1
            port = adb_local_port
        else:
            if not args.host or not args.port:
                print("ERROR: provide --host/--port or --adb-serial", file=sys.stderr)
                return 2
            host = args.host
            port = args.port

        args._mode = mode

        # Load key.
        try:
            key = load_key_file(args.key)
        except Exception as e:
            result = {
                "target": args.target, "mode": mode, "host": host, "port": port,
                "startedAtMs": _now_ms(), "durationMs": 0,
                "summary": {"total": 0, "pass": 0, "fail": 1, "skip": 0},
                "latency": None,
                "schema": {"moduleLoaded": False, "info": {}},
                "key": {"keyId": None, "label": None},
                "cases": [{
                    "id": "setup", "category": 0, "name": "load-key",
                    "status": "fail", "detail": "key load failed: %s: %s" % (type(e).__name__, e),
                    "durationMs": 0,
                }],
                "fatalSetupError": "key load failed",
            }
            _write_outputs(args, result)
            print("FATAL key load: %s" % e, file=sys.stderr)
            return 1

        schema_mod, schema_info = load_schema_module(args.schema)

        result = run_battery(host, port, key, schema_mod, schema_info, args)
        _write_outputs(args, result)

        s = result["summary"]
        print(
            "target=%s total=%d PASS=%d FAIL=%d SKIP=%d -> %s, %s"
            % (args.target, s["total"], s["pass"], s["fail"], s["skip"], args.out, args.markdown)
        )
        return 1 if s["fail"] > 0 else 0
    finally:
        if adb_serial is not None and adb_local_port is not None:
            adb_remove_forward(adb_serial, adb_local_port)


def _write_outputs(args, result: dict):
    try:
        with open(args.out, "w", encoding="utf-8") as f:
            json.dump(result, f, indent=2, ensure_ascii=False, sort_keys=False)
            f.write("\n")
    except Exception as e:  # noqa: BLE001
        print("ERROR writing %s: %s" % (args.out, e), file=sys.stderr)
    try:
        md = render_markdown(result)
        with open(args.markdown, "w", encoding="utf-8") as f:
            f.write(md)
    except Exception as e:  # noqa: BLE001
        print("ERROR writing %s: %s" % (args.markdown, e), file=sys.stderr)


if __name__ == "__main__":
    sys.exit(main())
