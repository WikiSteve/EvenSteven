"""Unit + end-to-end conformance tests for scripts/es-remote-conformance.py (#489).

The runner file has no .py suffix, so it is loaded from its path with
importlib.machinery.SourceFileLoader (see _load_runner below).

Coverage
--------
* RFC 8032 section 7.1 Ed25519 TEST1/TEST2/TEST3: sign + verify + pubkey.
* Canonical signing bytes: independently rebuilt with struct.pack and compared.
* percentile_nearest_rank known values (incl. unsorted input, p0/p100, empty).
* normalize_response_bytes: requestId/timestamp/capturedAtMs stripping vs. a
  genuine content difference still being detected.
* frame_payload and Conn.recv_frame/send_frame against a socketpair with
  chunked writes, oversized headers (zero-OOM, body not consumed), truncation
  and clean EOF.
* A threaded fake server on 127.0.0.1:0 that mirrors the Kotlin #489 pipeline
  (frame cap, strict envelope JSON, Ed25519 over canonical bytes, auth, skew,
  emergency, nonce replay, requestId idempotency/cache, malformed JSON, the
  session.status / seen.get actions, oversize close, partial frames).
* End-to-end: runner.run_battery() against the fake (in-process, no subprocess)
  with no FAILs and only the documented disabled-marker SKIP, plus a full
  runner.main() CLI invocation (also in-process) that writes JSON + markdown.

Run from the repository root:
    python3 -m unittest scripts.test_es_remote_conformance -v

Stdlib only.  The fake server is a test double: it is not the Kotlin server
(see FINDINGS.md for fidelity limits).
"""

from __future__ import annotations

import base64
import contextlib
import io
import importlib.machinery
import importlib.util
import json
import os
import socket
import struct
import tempfile
import threading
import time
import types
import unittest
import uuid
from collections import Counter

HERE = os.path.dirname(os.path.abspath(__file__))
REPO_ROOT = os.path.dirname(HERE)


# ---------------------------------------------------------------------------
# Runner import (no .py suffix)
# ---------------------------------------------------------------------------

def _load_runner():
    """Load scripts/es-remote-conformance.py as a module from its path."""
    candidates = []
    env_path = os.environ.get("ES_REMOTE_CONFORMANCE_RUNNER")
    if env_path:
        candidates.append(env_path)
    candidates.append(os.path.join(HERE, "es-remote-conformance.py"))
    candidates.append(os.path.join(REPO_ROOT, "es-remote-conformance.py"))
    last_error = None
    for path in candidates:
        if not os.path.isfile(path):
            continue
        loader = importlib.machinery.SourceFileLoader(
            "es_remote_conformance_under_test", os.path.abspath(path)
        )
        spec = importlib.util.spec_from_loader(loader.name, loader)
        module = importlib.util.module_from_spec(spec)
        try:
            loader.exec_module(module)
        except Exception as exc:  # pragma: no cover - broken runner
            last_error = exc
            continue
        return module, os.path.abspath(path)
    raise RuntimeError(
        "could not import the conformance runner; looked in: %r (last error: %r)"
        % (candidates, last_error)
    )


RUNNER, RUNNER_PATH = _load_runner()


# ---------------------------------------------------------------------------
# RFC 8032 section 7.1 Ed25519 test vectors (TEST1/TEST2/TEST3)
# ---------------------------------------------------------------------------

RFC8032_ED25519_VECTORS = (
    {
        "name": "TEST1",
        "seed": bytes.fromhex(
            "9d61b19deffd5a60ba844af492ec2cc4"
            "4449c5697b326919703bac031cae7f60"
        ),
        "public": bytes.fromhex(
            "d75a980182b10ab7d54bfed3c964073a"
            "0ee172f3daa62325af021a68f707511a"
        ),
        "message": b"",
        "signature": bytes.fromhex(
            "e5564300c360ac729086e2cc806e828a"
            "84877f1eb8e5d974d873e06522490155"
            "5fb8821590a33bacc61e39701cf9b46b"
            "d25bf5f0595bbe24655141438e7a100b"
        ),
    },
    {
        "name": "TEST2",
        "seed": bytes.fromhex(
            "4ccd089b28ff96da9db6c346ec114e0f"
            "5b8a319f35aba624da8cf6ed4fb8a6fb"
        ),
        "public": bytes.fromhex(
            "3d4017c3e843895a92b70aa74d1b7ebc"
            "9c982ccf2ec4968cc0cd55f12af4660c"
        ),
        "message": b"r",  # RFC 8032 TEST2 message is the single byte 0x72
        "signature": bytes.fromhex(
            "92a009a9f0d4cab8720e820b5f642540"
            "a2b27b5416503f8fb3762223ebdb69da"
            "085ac1e43e15996e458f3613d0f11d8c"
            "387b2eaeb4302aeeb00d291612bb0c00"
        ),
    },
    {
        "name": "TEST3",
        "seed": bytes.fromhex(
            "c5aa8df43f9f837bedb7442f31dcb7b1"
            "66d38535076f094b85ce3a2e0b4458f7"
        ),
        "public": bytes.fromhex(
            "fc51cd8e6218a1a38da47ed00230f058"
            "0816ed13ba3303ac5deb911548908025"
        ),
        "message": bytes.fromhex("af82"),
        "signature": bytes.fromhex(
            "6291d657deec24024827e69c3abe01a3"
            "0ce548a284743a445e3680d7db5ac3ac"
            "18ff9b538d16f290ae67f760984dc659"
            "4a7c15e9716ed28dc027beceea1ec40a"
        ),
    },
)


# ---------------------------------------------------------------------------
# Helpers
# ---------------------------------------------------------------------------

def _golden_canonical(
    request_id: str,
    timestamp_ms,
    nonce: str,
    key_id: str,
    action: str,
    target_number,
    payload_canonical_json: str,
) -> bytes:
    """Independent construction of the Kotlin canonicalSigningPayload().

    BE32 field count, then BE32(utf8 length)+utf8 for each signed field, in
    SIGN_FIELDS order.  targetNumber null/None -> empty string.  Built here
    with plain struct.pack, not by calling the runner.
    """
    values = (
        request_id,
        str(timestamp_ms),
        nonce,
        key_id,
        action,
        "" if target_number is None else target_number,
        payload_canonical_json,
    )
    out = bytearray(struct.pack(">I", len(values)))
    for value in values:
        raw = value.encode("utf-8")
        out += struct.pack(">I", len(raw))
        out += raw
    return bytes(out)


def _recv_exact(sock: socket.socket, n: int) -> bytes:
    buf = bytearray()
    while len(buf) < n:
        chunk = sock.recv(n - len(buf))
        if not chunk:
            raise AssertionError("unexpected EOF after %d/%d bytes" % (len(buf), n))
        buf += chunk
    return bytes(buf)


def _conn_on(sock: socket.socket, timeout: float = 3.0) -> "RUNNER.Conn":  # type: ignore[name-defined]
    """Build a Conn around an existing socket (e.g. a socketpair end).

    Conn.__init__ opens a TCP connection, so for socketpair tests we bypass it
    and bind the already-connected socket directly.  All the read logic under
    test (_recv_exact/recv_frame/try_recv_frame) is identical.
    """
    conn = object.__new__(RUNNER.Conn)
    conn.sock = sock
    conn.host = "socketpair"
    conn.port = 0
    conn.timeout = timeout
    sock.settimeout(timeout)  # fail fast instead of hanging a broken test
    return conn


# ---------------------------------------------------------------------------
# Ed25519 RFC 8032 vectors
# ---------------------------------------------------------------------------

class TestEd25519Rfc8032(unittest.TestCase):
    def _check_vector(self, vector):
        seed = vector["seed"]
        public = vector["public"]
        message = vector["message"]
        signature = vector["signature"]

        derived = RUNNER.ed25519_public_from_seed(seed)
        self.assertEqual(len(derived), 32, vector["name"])
        self.assertEqual(derived, public, "%s public key mismatch" % vector["name"])

        signed = RUNNER.ed25519_sign(seed, message)
        self.assertEqual(len(signed), 64, vector["name"])
        self.assertEqual(signed, signature, "%s signature mismatch" % vector["name"])
        self.assertTrue(
            RUNNER.ed25519_verify(public, message, signature),
            "%s verify failed" % vector["name"],
        )

    def test_test1_sign_and_verify(self):
        self._check_vector(RFC8032_ED25519_VECTORS[0])

    def test_test2_sign_and_verify(self):
        self._check_vector(RFC8032_ED25519_VECTORS[1])

    def test_test3_sign_and_verify(self):
        self._check_vector(RFC8032_ED25519_VECTORS[2])

    def test_tampered_signature_rejected(self):
        vector = RFC8032_ED25519_VECTORS[1]
        bad = bytearray(vector["signature"])
        bad[0] ^= 0x01
        self.assertFalse(
            RUNNER.ed25519_verify(vector["public"], vector["message"], bytes(bad))
        )

    def test_wrong_public_key_rejected(self):
        vector = RFC8032_ED25519_VECTORS[2]
        other = bytes(32)  # all-zero point decoding is invalid/never verifies
        self.assertFalse(
            RUNNER.ed25519_verify(other, vector["message"], vector["signature"])
        )

    def test_bad_lengths_return_false_not_raise(self):
        vector = RFC8032_ED25519_VECTORS[0]
        self.assertFalse(RUNNER.ed25519_verify(vector["public"], b"", b"short"))
        self.assertFalse(
            RUNNER.ed25519_verify(b"short", vector["message"], vector["signature"])
        )
        # S >= L (non-canonical high scalar) must be rejected, not raise.
        high_s = b"\xff" * 32
        self.assertFalse(
            RUNNER.ed25519_verify(
                vector["public"], vector["message"], vector["signature"][:32] + high_s
            )
        )

    def test_seed_length_validation(self):
        with self.assertRaises(ValueError):
            RUNNER.ed25519_sign(b"short", b"message")
        with self.assertRaises(ValueError):
            RUNNER.ed25519_public_from_seed(b"short")


# ---------------------------------------------------------------------------
# Canonical signing bytes golden (independent struct.pack construction)
# ---------------------------------------------------------------------------

class TestCanonicalSigningBytesGolden(unittest.TestCase):
    def test_fixed_vector_matches_independent_construction(self):
        fields = (
            "req-0001-000000000000-0001",
            1723456789012,
            "nonce-abc",
            "test-key",
            "session.status",
            "+15551234567",
            '{"a":1,"b":"two"}',
        )
        expected = _golden_canonical(*fields)
        actual = RUNNER.canonical_signing_bytes(*fields)
        self.assertEqual(actual, expected)
        # Sanity: the golden has the 7-field BE32 header and plausible length.
        self.assertEqual(struct.unpack(">I", expected[:4])[0], 7)
        self.assertGreater(len(expected), 4)

    def test_target_number_none_is_empty_string(self):
        base = (
            "rid",
            1234567890,
            "nonce",
            "key",
            "dial",
            None,
            "{}",
        )
        self.assertEqual(
            RUNNER.canonical_signing_bytes(*base),
            _golden_canonical(*base),
        )
        with_target = list(base)
        with_target[5] = ""
        self.assertEqual(
            RUNNER.canonical_signing_bytes(*base),
            _golden_canonical(*with_target),
        )

    def test_unicode_lengths_are_utf8_bytes_not_chars(self):
        # "héllo ☃" is 11 characters but more than 11 UTF-8 bytes; a golden
        # that used len(str) would produce a different frame.
        payload = '{"text":"héllo ☃"}'
        fields = ("rid-unicode", 42, "nonce-ü", "key-☃", "action", None, payload)
        expected = _golden_canonical(*fields)
        actual = RUNNER.canonical_signing_bytes(*fields)
        self.assertEqual(actual, expected)
        # Explicitly prove the byte length used for the last field is UTF-8 len.
        last = payload.encode("utf-8")
        self.assertNotEqual(len(last), len(payload))
        self.assertIn(struct.pack(">I", len(last)), actual)

    def test_any_field_change_changes_bytes(self):
        base = ("rid", 1, "nonce", "key", "action", "target", "{}")
        original = RUNNER.canonical_signing_bytes(*base)
        mutated = [
            ("rid2", 1, "nonce", "key", "action", "target", "{}"),
            ("rid", 2, "nonce", "key", "action", "target", "{}"),
            ("rid", 1, "nonce2", "key", "action", "target", "{}"),
            ("rid", 1, "nonce", "key2", "action", "target", "{}"),
            ("rid", 1, "nonce", "key", "action2", "target", "{}"),
            ("rid", 1, "nonce", "key", "action", "target2", "{}"),
            ("rid", 1, "nonce", "key", "action", "target", '{"x":1}'),
        ]
        for values in mutated:
            self.assertNotEqual(
                RUNNER.canonical_signing_bytes(*values),
                original,
                "mutation did not change canonical bytes: %r" % (values,),
            )

    def test_field_count_and_order_constants(self):
        self.assertEqual(RUNNER.FIELD_COUNT, 7)
        self.assertEqual(len(RUNNER.SIGN_FIELDS), 7)
        self.assertEqual(
            RUNNER.SIGN_FIELDS,
            (
                "requestId",
                "timestampMs",
                "nonce",
                "keyId",
                "action",
                "targetNumber",
                "payloadCanonicalJson",
            ),
        )


# ---------------------------------------------------------------------------
# percentile_nearest_rank
# ---------------------------------------------------------------------------

class TestPercentileNearestRank(unittest.TestCase):
    def test_known_values_n4(self):
        values = [1, 2, 3, 4]
        self.assertEqual(RUNNER.percentile_nearest_rank(values, 0), 1)
        self.assertEqual(RUNNER.percentile_nearest_rank(values, 10), 1)
        self.assertEqual(RUNNER.percentile_nearest_rank(values, 50), 2)
        self.assertEqual(RUNNER.percentile_nearest_rank(values, 95), 4)
        self.assertEqual(RUNNER.percentile_nearest_rank(values, 100), 4)

    def test_unsorted_input_is_sorted(self):
        self.assertEqual(
            RUNNER.percentile_nearest_rank([4, 1, 3, 2], 50),
            RUNNER.percentile_nearest_rank([1, 2, 3, 4], 50),
        )
        self.assertEqual(RUNNER.percentile_nearest_rank([4, 1, 3, 2], 95), 4)

    def test_known_values_n100_p95(self):
        values = list(range(1, 101))  # 1..100
        # rank = ceil(0.95*100) = 95 -> values[94] == 95
        self.assertEqual(RUNNER.percentile_nearest_rank(values, 95), 95)
        self.assertEqual(RUNNER.percentile_nearest_rank(values, 50), 50)
        self.assertEqual(RUNNER.percentile_nearest_rank(values, 100), 100)
        self.assertEqual(RUNNER.percentile_nearest_rank(values, 0), 1)

    def test_single_sample(self):
        self.assertEqual(RUNNER.percentile_nearest_rank([7], 50), 7)
        self.assertEqual(RUNNER.percentile_nearest_rank([7], 0), 7)
        self.assertEqual(RUNNER.percentile_nearest_rank([7], 100), 7)

    def test_out_of_range_p_is_clamped(self):
        values = [3, 1, 2]
        self.assertEqual(RUNNER.percentile_nearest_rank(values, -1), 1)
        self.assertEqual(RUNNER.percentile_nearest_rank(values, 101), 3)

    def test_empty_sample_raises(self):
        with self.assertRaises(ValueError):
            RUNNER.percentile_nearest_rank([], 50)


# ---------------------------------------------------------------------------
# normalize_response_bytes
# ---------------------------------------------------------------------------

class TestNormalizeResponseBytes(unittest.TestCase):
    def test_request_id_and_timestamps_stripped_equal(self):
        first = b'{"v":1,"requestId":"aaa-1","result":{"capturedAtMs":111,' \
                b'"timestampMs":222,"items":[{"requestId":"nested-1","active":true}]}}'
        second = b'{"requestId":"bbb-2","v":1,' \
                b'"result":{"items":[{"requestId":"nested-2","active":true}],' \
                b'"timestampMs":333,"capturedAtMs":444}}'
        self.assertEqual(
            RUNNER.normalize_response_bytes(first),
            RUNNER.normalize_response_bytes(second),
        )

    def test_real_content_difference_detected(self):
        first = b'{"v":1,"requestId":"a","result":{"active":true,"idleTimeoutSec":300}}'
        second = b'{"v":1,"requestId":"b","result":{"active":false,"idleTimeoutSec":300}}'
        self.assertNotEqual(
            RUNNER.normalize_response_bytes(first),
            RUNNER.normalize_response_bytes(second),
        )

    def test_non_timestamp_field_difference_detected(self):
        first = b'{"v":1,"requestId":"a","result":{"idleTimeoutSec":300}}'
        second = b'{"v":1,"requestId":"b","result":{"idleTimeoutSec":301}}'
        self.assertNotEqual(
            RUNNER.normalize_response_bytes(first),
            RUNNER.normalize_response_bytes(second),
        )

    def test_unparseable_is_signaled_distinctly(self):
        normalized = RUNNER.normalize_response_bytes(b"not json at all")
        self.assertTrue(normalized.startswith("<UNPARSEABLE:"), normalized)

    def test_key_order_does_not_matter(self):
        first = b'{"v":1,"requestId":"a","result":{"x":1,"y":2}}'
        second = b'{"result":{"y":2,"x":1},"requestId":"b","v":1}'
        self.assertEqual(
            RUNNER.normalize_response_bytes(first),
            RUNNER.normalize_response_bytes(second),
        )

    def test_raw_normalization_strips_request_id_and_captured_at(self):
        first = b'{"v":1,"requestId":"aaa","result":{"capturedAtMs":111,"active":true}}'
        second = b'{"v":1,"requestId":"bbb","result":{"capturedAtMs":222,"active":true}}'
        self.assertEqual(
            RUNNER.normalize_raw_response_text(first),
            RUNNER.normalize_raw_response_text(second),
        )

    def test_raw_normalization_keeps_real_differences_and_key_order(self):
        base = b'{"v":1,"requestId":"aaa","result":{"active":true}}'
        value_diff = b'{"v":1,"requestId":"aaa","result":{"active":false}}'
        order_diff = b'{"requestId":"aaa","v":1,"result":{"active":true}}'
        self.assertNotEqual(
            RUNNER.normalize_raw_response_text(base),
            RUNNER.normalize_raw_response_text(value_diff),
        )
        # Deliberately textual: key order is a real raw-byte difference.
        self.assertNotEqual(
            RUNNER.normalize_raw_response_text(base),
            RUNNER.normalize_raw_response_text(order_diff),
        )

    def test_response_screen_from_result_or_error(self):
        self.assertEqual(
            RUNNER.response_screen({"result": {"screen": "main"}}), "main"
        )
        self.assertEqual(
            RUNNER.response_screen(
                {"error": {"code": "X", "message": "m", "screen": "call"}}
            ),
            "call",
        )
        self.assertIsNone(
            RUNNER.response_screen(
                {"error": {"code": "X", "message": "m"}}
            )
        )
        self.assertIsNone(RUNNER.response_screen(None))


# ---------------------------------------------------------------------------
# frame_payload / Conn over a socketpair with chunked writes
# ---------------------------------------------------------------------------

class TestFrameAndConnSocketpair(unittest.TestCase):
    def test_frame_payload_be32(self):
        payload = b"hello"
        framed = RUNNER.frame_payload(payload)
        self.assertEqual(framed, struct.pack(">I", len(payload)) + payload)
        self.assertEqual(struct.unpack(">I", framed[:4])[0], len(payload))

    def test_frame_payload_zero_length(self):
        self.assertEqual(RUNNER.frame_payload(b""), struct.pack(">I", 0))

    def test_recv_frame_chunked_writes(self):
        first, second = socket.socketpair()
        try:
            frame = RUNNER.frame_payload(b'{"chunked":true}')

            def writer():
                for chunk in (frame[:1], frame[1:8], frame[8:25], frame[25:]):
                    second.sendall(chunk)
                    time.sleep(0.02)

            thread = threading.Thread(target=writer, daemon=True)
            thread.start()
            conn = _conn_on(first)
            try:
                self.assertEqual(conn.recv_frame(), b'{"chunked":true}')
            finally:
                conn.close()
            thread.join(2.0)
            self.assertFalse(thread.is_alive(), "writer thread did not finish")
        finally:
            first.close()
            second.close()

    def test_recv_frame_split_header_and_payload(self):
        first, second = socket.socketpair()
        try:
            frame = RUNNER.frame_payload(b"0123456789abcdef")
            # Header in two writes, payload in three writes, with gaps.
            second.sendall(frame[:2])
            time.sleep(0.02)
            second.sendall(frame[2:6])
            time.sleep(0.02)
            second.sendall(frame[6:12])
            time.sleep(0.02)
            second.sendall(frame[12:])
            conn = _conn_on(first)
            try:
                self.assertEqual(conn.recv_frame(), b"0123456789abcdef")
            finally:
                conn.close()
        finally:
            first.close()
            second.close()

    def test_recv_frame_zero_length_payload(self):
        first, second = socket.socketpair()
        try:
            second.sendall(struct.pack(">I", 0))
            conn = _conn_on(first)
            try:
                self.assertEqual(conn.recv_frame(), b"")
            finally:
                conn.close()
        finally:
            first.close()
            second.close()

    def test_recv_frame_oversize_does_not_read_body(self):
        first, second = socket.socketpair()
        try:
            first.settimeout(5)
            declared = RUNNER.MAX_FRAME_BYTES + 1
            body = b"BODY-MUST-NOT-BE-CONSUMED"
            second.sendall(struct.pack(">I", declared) + body)
            conn = _conn_on(first)
            try:
                with self.assertRaises(RUNNER.FrameTooLarge) as ctx:
                    conn.recv_frame()
                self.assertEqual(ctx.exception.declared, declared)
                # The body must still be sitting unread in first's receive
                # buffer: the Kotlin codec rejects the header before
                # allocating/reading. (Read from `first`, the receiving
                # end wrapped by conn - reading `second` would block.)
                self.assertEqual(_recv_exact(first, len(body)), body)
            finally:
                conn.close()
        finally:
            first.close()
            second.close()

    def test_recv_frame_truncated_frame_eof(self):
        first, second = socket.socketpair()
        try:
            second.sendall(struct.pack(">I", 100) + b"x" * 30)
            second.shutdown(socket.SHUT_WR)
            conn = _conn_on(first)
            try:
                with self.assertRaises(RUNNER.ConnClosed):
                    conn.recv_frame()
            finally:
                conn.close()
        finally:
            first.close()
            second.close()

    def test_recv_frame_clean_eof_at_boundary(self):
        first, second = socket.socketpair()
        try:
            second.shutdown(socket.SHUT_WR)
            conn = _conn_on(first)
            try:
                with self.assertRaises(RUNNER.ConnClosed):
                    conn.recv_frame()
            finally:
                conn.close()
        finally:
            first.close()
            second.close()

    def test_try_recv_frame_returns_none_on_oversize_and_close(self):
        first, second = socket.socketpair()
        try:
            second.sendall(struct.pack(">I", 0x7FFFFFFF))
            conn = _conn_on(first)
            try:
                self.assertIsNone(conn.try_recv_frame())
            finally:
                conn.close()

            second2, first2 = socket.socketpair()
            try:
                # EOF for the reader on first2 comes from shutting down
                # the WRITE side of its peer (second2), not its own.
                second2.shutdown(socket.SHUT_WR)
                conn2 = _conn_on(first2)
                try:
                    self.assertIsNone(conn2.try_recv_frame())
                finally:
                    conn2.close()
            finally:
                second2.close()
        finally:
            first.close()
            second.close()

    def test_send_frame_matches_frame_payload(self):
        first, second = socket.socketpair()
        try:
            conn = _conn_on(first)
            try:
                payload = b"send-by-frame"
                conn.send_frame(payload)
            finally:
                conn.close()
            self.assertEqual(_recv_exact(second, 4), struct.pack(">I", len(payload)))
            self.assertEqual(_recv_exact(second, len(payload)), payload)
        finally:
            first.close()
            second.close()


# ---------------------------------------------------------------------------
# Schema module/path resolution (real remote_api_schema + api-schema.json)
# ---------------------------------------------------------------------------

class SchemaModuleResolution(unittest.TestCase):
    def _assert_real(self, schema_path):
        validator, info = RUNNER.load_schema_module(schema_path)
        self.assertIsNotNone(validator, info)
        self.assertIsInstance(validator, RUNNER.ExternalValidator)
        self.assertEqual(info["api"], "SchemaValidator")
        self.assertTrue(
            info["modulePath"].endswith(os.path.join("scripts", "remote_api_schema.py")),
            info["modulePath"],
        )
        self.assertTrue(
            info["schemaPath"].endswith(
                os.path.join("docs", "remote-api", "api-schema.json")
            ),
            info["schemaPath"],
        )
        good = {"v": 1, "requestId": str(uuid.uuid4()), "result": {}}
        self.assertEqual(validator.validate(good, "wireResponse"), [])
        bad = {"v": 1, "requestId": "req-1", "result": {}}
        self.assertTrue(validator.validate(bad, "wireResponse"))

    def test_default_when_schema_omitted(self):
        self._assert_real(None)

    def test_accepts_api_schema_json_path(self):
        self._assert_real(
            os.path.join(REPO_ROOT, "docs", "remote-api", "api-schema.json")
        )

    def test_accepts_directory(self):
        self._assert_real(REPO_ROOT)

    def test_accepts_schema_module_path(self):
        self._assert_real(os.path.join(HERE, "remote_api_schema.py"))

    def test_directory_with_only_api_schema_json(self):
        with tempfile.TemporaryDirectory() as td:
            with open(
                os.path.join(REPO_ROOT, "docs", "remote-api", "api-schema.json"),
                encoding="utf-8",
            ) as f:
                doc = json.load(f)
            schema_copy = os.path.join(td, "api-schema.json")
            with open(schema_copy, "w", encoding="utf-8") as f:
                json.dump(doc, f)
            validator, info = RUNNER.load_schema_module(td)
            self.assertIsInstance(validator, RUNNER.ExternalValidator, info)
            self.assertEqual(info["schemaPath"], schema_copy)

    def test_missing_path_is_reported_not_raised(self):
        validator, info = RUNNER.load_schema_module("/nonexistent/schema-dir")
        self.assertIsNone(validator)
        self.assertIn("does not exist", info["error"])


class LegacyStubValidatorSupport(unittest.TestCase):
    def test_stub_module_level_validate_still_supported(self):
        with tempfile.TemporaryDirectory() as td:
            path = os.path.join(td, "remote_api_schema.py")
            with open(path, "w", encoding="utf-8") as f:
                f.write(STUB_SCHEMA_SOURCE)
            mod, info = RUNNER.load_schema_module(path)
            self.assertIsNotNone(mod, info)
            self.assertEqual(info["api"], "module.validate")
            self.assertIn("legacy", info["error"])
            ok, detail = RUNNER.external_validate(
                mod, {"v": 1, "requestId": "any", "result": {}}, "wireResponse"
            )
            self.assertTrue(ok, detail)
            ok, _detail = RUNNER.external_validate(mod, {"v": 2}, "wireResponse")
            self.assertFalse(ok)


# ---------------------------------------------------------------------------
# Fake server mirroring the Kotlin #489 pipeline
# ---------------------------------------------------------------------------

MALFORMED_RESPONSE = (
    b'{"v":1,"requestId":null,'
    b'"error":{"code":"INVALID_PAYLOAD","message":"malformed"}}'
)

SESSION_STATUS_RESULT = {
    "active": True,
    "controllerLabel": "fake",
    "transport": "loopback",
    "idleTimeoutSec": 300,
}


def _no_duplicate_object_pairs(pairs):
    obj = {}
    for key, value in pairs:
        if key in obj:
            raise ValueError("duplicate JSON key: %s" % key)
        obj[key] = value
    return obj


class FakeServer:
    """Threaded TCP fake for the EvenSteven #489 remote-control wire protocol.

    Deliberately mirrors RemoteControlPipeline / RemoteControlEnvelopeGuard /
    RemoteControlFrameCodec / RemoteControlStubHandler semantics that the
    conformance battery exercises:

      * BE32 frame, 1 MiB cap enforced before reading the body (close conn,
        no allocation, body left unread);
      * strict JSON envelope decode (unknown keys/types/duplicates/malformed ->
        INVALID_PAYLOAD with requestId null, exactly like the Kotlin decoder);
      * guard order: structural -> skew -> emergency -> idempotency -> nonce
        replay -> signature -> dispatch;
      * Ed25519 verification with runner.ed25519_verify over
        runner.canonical_signing_bytes (RFC 8032);
      * requestId ledger: identical fingerprint -> cached response bytes,
        different fingerprint -> IDEMPOTENCY_CONFLICT;
      * nonce replay -> REPLAY_REFUSED; unknown key/bad signature ->
        AUTH_REFUSED.

    The handler is intentionally tiny: session.status returns the fixed result
    from the task; seen.get returns a minimal dict with a live capturedAtMs;
    other actions are unsupported (the Kotlin W1 stub returns UNSUPPORTED_ACTION
    for seen.get, but the task requires this fake to implement seen.get).
    """

    def __init__(
        self,
        runner,
        key: dict,
        *,
        skew_ms: int = 60_000,
        max_frame: int = 1_048_576,
        key_id: str = "test-key",
    ):
        self.runner = runner
        self.key_id = key_id
        self.seed = key["seed"]
        self.public_key = runner.ed25519_public_from_seed(self.seed)
        self.skew_ms = int(skew_ms)
        self.max_frame = int(max_frame)
        self._keys = {key_id: self.public_key}
        self._lock = threading.Lock()
        self._nonces = set()          # (keyId, nonce)
        self._ledger = {}             # requestId -> {"fingerprint":..., "response": bytes}
        self.dispatch_counts = Counter()
        self.request_count = 0
        self._stopping = threading.Event()
        self._listener = None
        self._accept_thread = None
        self._clients = set()
        self._clients_lock = threading.Lock()
        self.host = "127.0.0.1"
        self.port = None

    # -- lifecycle ---------------------------------------------------------

    def start(self):
        listener = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        listener.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        listener.bind((self.host, 0))
        listener.listen(128)
        listener.settimeout(0.2)
        self._listener = listener
        self.port = listener.getsockname()[1]
        self._accept_thread = threading.Thread(
            target=self._accept_loop, name="fake-rc-accept", daemon=True
        )
        self._accept_thread.start()
        return self

    def stop(self):
        self._stopping.set()
        if self._listener is not None:
            try:
                self._listener.close()
            except OSError:
                pass
            self._listener = None
        with self._clients_lock:
            clients = list(self._clients)
            self._clients.clear()
        for sock in clients:
            try:
                sock.close()
            except OSError:
                pass
        if self._accept_thread is not None:
            self._accept_thread.join(timeout=2.0)
            self._accept_thread = None

    def __enter__(self):
        return self.start()

    def __exit__(self, exc_type, exc, tb):
        self.stop()
        return False

    # -- server internals ---------------------------------------------------

    def _accept_loop(self):
        while not self._stopping.is_set():
            try:
                client, _addr = self._listener.accept()
            except socket.timeout:
                continue
            except OSError:
                break
            with self._clients_lock:
                self._clients.add(client)
            thread = threading.Thread(
                target=self._handle_client,
                args=(client,),
                name="fake-rc-conn",
                daemon=True,
            )
            thread.start()

    @staticmethod
    def _read_exact(sock: socket.socket, n: int):
        """Read exactly n bytes; return None on EOF (clean or truncated)."""
        buf = bytearray()
        while len(buf) < n:
            chunk = sock.recv(n - len(buf))
            if not chunk:
                return None
            buf += chunk
        return bytes(buf)

    def _handle_client(self, conn: socket.socket):
        try:
            while not self._stopping.is_set():
                header = self._read_exact(conn, 4)
                if header is None:
                    break
                (declared,) = struct.unpack(">I", header)
                if declared == 0:
                    # Kotlin readFrame returns EmptyFrame and the loop breaks.
                    break
                if declared > self.max_frame:
                    # Zero-OOM guard: reject before allocating/reading body.
                    break
                payload = self._read_exact(conn, declared)
                if payload is None:
                    break
                response = self._handle_request(payload)
                if response is None:
                    break
                try:
                    conn.sendall(self.runner.frame_payload(response))
                except OSError:
                    break
        finally:
            try:
                conn.close()
            except OSError:
                pass
            with self._clients_lock:
                self._clients.discard(conn)

    # -- request handling ---------------------------------------------------

    @staticmethod
    def _decode_envelope(obj):
        """Strict envelope decode mirroring RemoteControlEnvelopeJson.decode.

        Returns a dict or None.  Kotlin rejects unknown keys, wrong types,
        duplicate keys, v != 1 and trailing/garbage JSON with a null envelope
        (INVALID_PAYLOAD / malformed).
        """
        if not isinstance(obj, dict):
            return None
        allowed = {
            "v",
            "requestId",
            "timestampMs",
            "nonce",
            "keyId",
            "action",
            "targetNumber",
            "payloadCanonicalJson",
            "signatureBase64",
        }
        if not set(obj.keys()) <= allowed:
            return None
        required = {
            "v",
            "requestId",
            "timestampMs",
            "nonce",
            "keyId",
            "action",
            "payloadCanonicalJson",
            "signatureBase64",
        }
        if not required <= set(obj.keys()):
            return None
        if obj["v"] != 1:
            return None
        if not isinstance(obj["requestId"], str):
            return None
        if not isinstance(obj["nonce"], str):
            return None
        if not isinstance(obj["keyId"], str):
            return None
        if not isinstance(obj["action"], str):
            return None
        if not isinstance(obj["payloadCanonicalJson"], str):
            return None
        if not isinstance(obj["signatureBase64"], str):
            return None
        # bool is a subclass of int in Python; Kotlin would reject true here.
        if isinstance(obj["timestampMs"], bool) or not isinstance(
            obj["timestampMs"], int
        ):
            return None
        target = obj.get("targetNumber")
        if target is not None and not isinstance(target, str):
            return None
        return obj

    @staticmethod
    def _fingerprint(envelope):
        return (
            envelope["action"],
            envelope.get("targetNumber") or "",
            envelope["payloadCanonicalJson"],
        )

    def _result_response(self, request_id, result):
        obj = {"v": 1, "requestId": request_id, "result": result}
        return json.dumps(
            obj, separators=(",", ":"), ensure_ascii=False
        ).encode("utf-8")

    def _error_response(self, request_id, code, message):
        obj = {
            "v": 1,
            "requestId": request_id,
            "error": {"code": code, "message": message},
        }
        return json.dumps(
            obj, separators=(",", ":"), ensure_ascii=False
        ).encode("utf-8")

    def _dispatch(self, envelope):
        action = envelope["action"]
        if action == "session.status":
            self.dispatch_counts["session.status"] += 1
            return dict(SESSION_STATUS_RESULT)
        if action == "seen.get":
            # Minimal result that validates against the real seenTree schema
            # (required: v/revision/screen/dialogStack/nodes/call/accounts).
            # capturedAtMs is the only volatile field; the runner's
            # normalize_response_bytes/normalize_raw_response_text strip it.
            self.dispatch_counts["seen.get"] += 1
            return {
                "v": 1,
                "revision": "fake-rev-1",
                "screen": "main",
                "dialogStack": [],
                "nodes": [],
                "call": {},
                "accounts": [],
                "capturedAtMs": int(time.time() * 1000),
            }
        if action == "dial":
            self.dispatch_counts["dial"] += 1
            return {"dialed": True, "targetNumber": envelope.get("targetNumber") or ""}
        return None

    def _handle_request(self, payload: bytes):
        self.request_count += 1
        try:
            text = payload.decode("utf-8")  # strict; invalid UTF-8 raises
            obj = json.loads(text, object_pairs_hook=_no_duplicate_object_pairs)
        except Exception:
            # Malformed JSON / invalid UTF-8 / duplicate keys: id is null.
            return MALFORMED_RESPONSE

        envelope = self._decode_envelope(obj)
        if envelope is None:
            return MALFORMED_RESPONSE

        request_id = envelope["requestId"]

        # Structural validation (Kotlin validateStructure) -> INVALID_PAYLOAD.
        if (
            not request_id.strip()
            or not envelope["keyId"].strip()
            or not envelope["action"].strip()
            or not envelope["signatureBase64"].strip()
        ):
            return self._error_response(request_id, "INVALID_PAYLOAD", "malformed")

        now = int(time.time() * 1000)

        # Guard order mirrors RemoteControlEnvelopeGuard.evaluate:
        # skew -> emergency -> idempotency -> nonce replay -> signature.
        if abs(now - envelope["timestampMs"]) > self.skew_ms:
            return self._error_response(
                request_id, "STALE_TIMESTAMP", "timestamp_skew"
            )

        if self.runner.is_emergency_target(envelope.get("targetNumber")):
            return self._error_response(
                request_id, "EMERGENCY_NUMBER_BLOCKED", "emergency_number"
            )

        fingerprint = self._fingerprint(envelope)
        nonce_key = (envelope["keyId"], envelope["nonce"])

        with self._lock:
            existing = self._ledger.get(request_id)
            if existing is not None:
                if existing["fingerprint"] == fingerprint:
                    # Byte-identical cached response (case i).
                    return existing["response"]
                return self._error_response(
                    request_id, "IDEMPOTENCY_CONFLICT", "idempotency_conflict"
                )
            if nonce_key in self._nonces:
                return self._error_response(
                    request_id, "REPLAY_REFUSED", "nonce_replay"
                )

            public_key = self._keys.get(envelope["keyId"])
            signing = self.runner.canonical_signing_bytes(
                request_id,
                envelope["timestampMs"],
                envelope["nonce"],
                envelope["keyId"],
                envelope["action"],
                envelope.get("targetNumber"),
                envelope["payloadCanonicalJson"],
            )
            try:
                signature = self.runner.b64d_flex(envelope["signatureBase64"])
            except Exception:
                signature = b""
            if public_key is None or not self.runner.ed25519_verify(
                public_key, signing, signature
            ):
                return self._error_response(request_id, "AUTH_REFUSED", "invalid_signature")

            result = self._dispatch(envelope)
            if result is None:
                response = self._error_response(
                    request_id, "UNSUPPORTED_ACTION", "unsupported action"
                )
            else:
                response = self._result_response(request_id, result)

            # Reserve nonce and the idempotency ledger entry after a verified
            # request (mirrors the Kotlin guard), then cache the response.
            self._nonces.add(nonce_key)
            self._ledger[request_id] = {
                "fingerprint": fingerprint,
                "response": response,
            }
            return response


# ---------------------------------------------------------------------------
# Fake server unit tests
# ---------------------------------------------------------------------------

class FakeServerTest(unittest.TestCase):
    def setUp(self):
        self.seed = bytes(range(32))
        self.key = {
            "keyId": "test-key",
            "label": "fake-test",
            "seed": self.seed,
            "publicKey": RUNNER.ed25519_public_from_seed(self.seed),
        }
        self.server = FakeServer(RUNNER, self.key).start()
        self.addCleanup(self.server.stop)

    # -- helpers ------------------------------------------------------------

    def _request(self, action, **env_kw):
        frame = RUNNER.signed_frame(self.key, action, **env_kw)
        with RUNNER.Conn(self.server.host, self.server.port, timeout=5.0) as conn:
            conn.send_raw(frame)
            raw = conn.recv_frame()
        obj, err = RUNNER.parse_response(raw)
        self.assertIsNone(err, "unparseable response: %r" % (raw,))
        if "request_id" in env_kw:
            self.assertEqual(obj.get("requestId"), env_kw["request_id"])
        return obj, raw

    def _raw_request(self, payload: bytes):
        with RUNNER.Conn(self.server.host, self.server.port, timeout=5.0) as conn:
            conn.send_raw(RUNNER.frame_payload(payload))
            raw = conn.recv_frame()
        obj, err = RUNNER.parse_response(raw)
        self.assertIsNone(err, "unparseable response: %r" % (raw,))
        return obj, raw

    # -- keying -------------------------------------------------------------

    def test_key_pair_from_fixed_seed(self):
        self.assertEqual(self.server.key_id, "test-key")
        self.assertEqual(
            self.server.public_key,
            RUNNER.ed25519_public_from_seed(bytes(range(32))),
        )
        # A normal request with that key works, proving the fake is configured
        # with the task's fixed test keypair.
        obj, _ = self._request("session.status")
        self.assertIn("result", obj)

    def test_wrong_key_signature_rejected(self):
        other_seed = bytes(range(1, 33))
        other_key = {
            "keyId": "test-key",
            "label": "wrong-key",
            "seed": other_seed,
            "publicKey": RUNNER.ed25519_public_from_seed(other_seed),
        }
        frame = RUNNER.signed_frame(other_key, "session.status")
        with RUNNER.Conn(self.server.host, self.server.port, timeout=5.0) as conn:
            conn.send_raw(frame)
            raw = conn.recv_frame()
        obj, _ = RUNNER.parse_response(raw)
        self.assertEqual(obj["error"]["code"], "AUTH_REFUSED")

    # -- auth ---------------------------------------------------------------

    def test_unknown_keyid_auth_refused(self):
        obj, _ = self._request(
            "session.status",
            request_id="rid-unknown-key-%d" % os.getpid(),
            key_id_override="unknown-key-%d" % os.getpid(),
        )
        self.assertEqual(obj["error"]["code"], "AUTH_REFUSED")

    def test_bad_signature_auth_refused(self):
        obj, _ = self._request(
            "session.status",
            request_id="rid-bad-sig-%d" % os.getpid(),
            tamper_signature=True,
        )
        self.assertEqual(obj["error"]["code"], "AUTH_REFUSED")

    # -- timestamp skew -----------------------------------------------------

    def test_skew_beyond_60s_stale(self):
        now = int(time.time() * 1000)
        # Margins comfortably beyond 60s: a +60_001 delta shrinks below
        # the threshold by the time the server processes it (race).
        for delta in (-120_001, 120_001, -300_000, 300_000):
            obj, _ = self._request(
                "session.status", timestamp_ms=now + delta
            )
            self.assertEqual(
                obj["error"]["code"],
                "STALE_TIMESTAMP",
                "delta=%d" % delta,
            )

    def test_skew_within_60s_accepted(self):
        now = int(time.time() * 1000)
        for delta in (-55_000, 55_000):
            obj, _ = self._request("session.status", timestamp_ms=now + delta)
            self.assertIn("result", obj, "delta=%d" % delta)

    # -- emergency ----------------------------------------------------------

    def test_emergency_targets_blocked(self):
        variants = [
            "911",
            "tel:911",
            "+911",
            "9-1-1",
            "112",
            "999",
            "urn:service:sos",
            "911,pause",
        ]
        for variant in variants:
            self.assertTrue(
                RUNNER.is_emergency_target(variant),
                "test premise: %r should be emergency per runner" % variant,
            )
            obj, _ = self._request(
                "dial",
                target_number=variant,
                request_id="rid-emergency-%d-%s" % (os.getpid(), variant),
            )
            self.assertEqual(
                obj["error"]["code"],
                "EMERGENCY_NUMBER_BLOCKED",
                "variant=%r" % variant,
            )

    def test_non_emergency_long_number_not_blocked(self):
        # 911 followed by all digits is not an emergency base + non-digit tail.
        self.assertFalse(RUNNER.is_emergency_target("9115550100"))
        obj, _ = self._request("dial", target_number="9115550100")
        self.assertIn("result", obj)

    # -- replay / idempotency ----------------------------------------------

    def test_nonce_replay_with_fresh_request_id(self):
        shared_nonce = "shared-nonce-%d" % os.getpid()
        first, _ = self._request(
            "session.status",
            request_id="rid-first-%d" % os.getpid(),
            nonce=shared_nonce,
        )
        self.assertIn("result", first)
        dispatches_after_first = self.server.dispatch_counts["session.status"]

        second, _ = self._request(
            "session.status",
            request_id="rid-second-%d" % os.getpid(),
            nonce=shared_nonce,
        )
        self.assertEqual(second["error"]["code"], "REPLAY_REFUSED")
        self.assertEqual(
            self.server.dispatch_counts["session.status"],
            dispatches_after_first,
            "replay must not dispatch",
        )

    def test_identical_envelope_retry_returns_cached_bytes(self):
        request_id = "rid-identical-%d" % os.getpid()
        frame = RUNNER.signed_frame(
            self.key,
            "session.status",
            request_id=request_id,
            nonce="nonce-identical-%d" % os.getpid(),
        )
        with RUNNER.Conn(self.server.host, self.server.port, timeout=5.0) as conn:
            conn.send_raw(frame)
            first = conn.recv_frame()
        dispatches_after_first = self.server.dispatch_counts["session.status"]

        with RUNNER.Conn(self.server.host, self.server.port, timeout=5.0) as conn:
            conn.send_raw(frame)
            second = conn.recv_frame()

        self.assertEqual(first, second)
        self.assertEqual(
            self.server.dispatch_counts["session.status"],
            dispatches_after_first,
            "identical retry must be served from cache, not re-dispatched",
        )

    def test_same_request_id_different_payload_conflict(self):
        request_id = "rid-conflict-%d" % os.getpid()
        first, _ = self._request(
            "session.status",
            request_id=request_id,
            nonce="nonce-conflict-1-%d" % os.getpid(),
            payload='{"seq":1}',
        )
        self.assertIn("result", first)
        second, _ = self._request(
            "session.status",
            request_id=request_id,
            nonce="nonce-conflict-2-%d" % os.getpid(),
            payload='{"seq":2}',
        )
        self.assertEqual(second["error"]["code"], "IDEMPOTENCY_CONFLICT")

    # -- malformed JSON -----------------------------------------------------

    def test_malformed_json_exact_response(self):
        obj, raw = self._raw_request(b"{not valid json")
        self.assertEqual(raw, MALFORMED_RESPONSE)
        self.assertEqual(obj["requestId"], None)
        self.assertEqual(obj["error"]["code"], "INVALID_PAYLOAD")
        self.assertEqual(obj["error"]["message"], "malformed")

    def test_invalid_utf8_exact_response(self):
        obj, raw = self._raw_request(b"\xff\xfe\x00\x01this-is-not-json")
        self.assertEqual(raw, MALFORMED_RESPONSE)
        self.assertIsNone(obj["requestId"])

    def test_unknown_key_malformed(self):
        # Kotlin's decoder rejects unknown keys (id null, INVALID_PAYLOAD).
        envelope = RUNNER.build_signed_envelope(
            self.key, "session.status", request_id="rid-unknown-key-%d" % os.getpid()
        )
        envelope["unexpectedField"] = "x"
        obj, raw = self._raw_request(RUNNER.encode_envelope(envelope))
        self.assertEqual(raw, MALFORMED_RESPONSE)
        self.assertIsNone(obj["requestId"])

    # -- actions ------------------------------------------------------------

    def test_session_status_result_shape(self):
        obj, _ = self._request(
            "session.status", request_id="rid-status-%d" % os.getpid()
        )
        self.assertEqual(obj["v"], 1)
        self.assertEqual(obj["requestId"], "rid-status-%d" % os.getpid())
        self.assertEqual(obj["result"], SESSION_STATUS_RESULT)
        self.assertEqual(
            set(obj["result"].keys()),
            {"active", "controllerLabel", "transport", "idleTimeoutSec"},
        )

    def test_seen_get_result_is_valid_seen_tree(self):
        obj, _ = self._request(
            "seen.get", request_id=str(uuid.uuid4())
        )
        self.assertIn("result", obj)
        result = obj["result"]
        self.assertIsInstance(result, dict)
        for required in ("v", "revision", "screen", "dialogStack", "nodes",
                         "call", "accounts"):
            self.assertIn(required, result)
        self.assertEqual(result["v"], 1)
        self.assertIsInstance(result["capturedAtMs"], int)

    # -- oversize / partial frames ------------------------------------------

    def test_oversize_header_closes_conn_and_server_alive(self):
        for declared in (0x7FFFFFFF, RUNNER.MAX_FRAME_BYTES + 1):
            with RUNNER.Conn(self.server.host, self.server.port, timeout=5.0) as conn:
                conn.send_raw(struct.pack(">I", declared))
                conn.sock.shutdown(socket.SHUT_WR)
                with self.assertRaises(RUNNER.ConnClosed):
                    conn.recv_frame()
        # Server must still serve new connections.
        obj, _ = self._request("session.status")
        self.assertIn("result", obj)

    def test_partial_frame_drip_handled(self):
        frame = RUNNER.signed_frame(
            self.key, "session.status", request_id="rid-drip-%d" % os.getpid()
        )
        chunks = [frame[:3], frame[3:11], frame[11:40], frame[40:]]
        with RUNNER.Conn(self.server.host, self.server.port, timeout=5.0) as conn:
            for chunk in chunks:
                conn.send_raw(chunk)
                time.sleep(0.01)
            raw = conn.recv_frame()
        obj, err = RUNNER.parse_response(raw)
        self.assertIsNone(err)
        self.assertIn("result", obj)
        self.assertEqual(obj["result"], SESSION_STATUS_RESULT)


# ---------------------------------------------------------------------------
# End-to-end battery against the fake (in-process run_battery)
# ---------------------------------------------------------------------------

# Stand-in for scripts/remote_api_schema.py (PR #502 schema) so the runner's
# optional schema cases exercise their external path instead of SKIPping.
# The runner loads this file with --schema and calls validate(obj, schema_name).
STUB_SCHEMA_SOURCE = '''
ERROR_CODES = {
    "AUTH_REFUSED", "REPLAY_REFUSED", "STALE_TIMESTAMP", "IDEMPOTENCY_CONFLICT",
    "REF_NOT_FOUND", "NOT_VISIBLE", "NOT_ENABLED", "EMERGENCY_NUMBER_BLOCKED",
    "INVALID_PAYLOAD", "UNSUPPORTED_ACTION", "SESSION_IDLE_CLOSED", "INTERNAL",
}


def _wire_response_problems(obj):
    if not isinstance(obj, dict):
        return ["not an object"]
    if obj.get("v") != 1:
        return ["v != 1"]
    if "requestId" not in obj:
        return ["missing requestId"]
    has_result = "result" in obj
    has_error = "error" in obj
    if has_result == has_error:
        return ["exactly one of result/error required"]
    if has_error:
        err = obj["error"]
        if not isinstance(err, dict):
            return ["error is not an object"]
        if err.get("code") not in ERROR_CODES:
            return ["error.code not in enum"]
        if "message" not in err:
            return ["error.message missing"]
    return []


def validate(obj, schema_name=""):
    """Minimal structural stand-in; returns [] when valid."""
    if schema_name == "wireResponse":
        return _wire_response_problems(obj)
    if schema_name == "errorBody":
        if not isinstance(obj, dict):
            return ["not an object"]
        problems = []
        if obj.get("code") not in ERROR_CODES:
            problems.append("code not in enum")
        if "message" not in obj:
            problems.append("message missing")
        return problems
    if schema_name == "sessionStatus":
        if not isinstance(obj, dict):
            return ["not an object"]
        problems = []
        if not isinstance(obj.get("active"), bool):
            problems.append("active must be bool")
        if not isinstance(obj.get("controllerLabel"), str):
            problems.append("controllerLabel must be string")
        if not isinstance(obj.get("transport"), str):
            problems.append("transport must be string")
        if not isinstance(obj.get("idleTimeoutSec"), int):
            problems.append("idleTimeoutSec must be int")
        return problems
    if schema_name == "seenTree":
        return [] if isinstance(obj, dict) else ["seenTree not an object"]
    return []
'''


class EndToEndBatteryAgainstFake(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.seed = bytes(range(32))
        cls.key = {
            "keyId": "test-key",
            "label": "fake-e2e",
            "seed": cls.seed,
            "publicKey": RUNNER.ed25519_public_from_seed(cls.seed),
        }
        cls.server = FakeServer(RUNNER, cls.key).start()
        cls.addClassCleanup(cls.server.stop)

        cls._tmp = tempfile.TemporaryDirectory()
        cls.addClassCleanup(cls._tmp.cleanup)
        cls.tmpdir = cls._tmp.name

        cls.key_path = os.path.join(cls.tmpdir, "key.json")
        with open(cls.key_path, "w", encoding="utf-8") as f:
            json.dump(
                {
                    "keyId": "test-key",
                    "label": "fake-e2e",
                    "seedHex": cls.seed.hex(),
                    "publicKeyBase64Url": base64.urlsafe_b64encode(
                        cls.key["publicKey"]
                    ).rstrip(b"=").decode("ascii"),
                },
                f,
            )

        cls.schema_path = os.path.join(HERE, "remote_api_schema.py")

        # Exercise the real key loader (seedHex + publicKeyBase64Url).
        cls.loaded_key = RUNNER.load_key_file(cls.key_path)
        cls.args = RUNNER.build_arg_parser().parse_args(
            [
                "--target",
                "fake-e2e",
                "--host",
                "127.0.0.1",
                "--port",
                str(cls.server.port),
                "--key",
                cls.key_path,
                "--schema",
                cls.schema_path,
                "--out",
                os.path.join(cls.tmpdir, "battery.json"),
                "--markdown",
                os.path.join(cls.tmpdir, "battery.md"),
                "--seen-repeat",
                "50",
                "--timeout",
                "10",
                # Safe here: target is the in-process fake server, which
                # cannot place a real call. Live targets default-skip.
                "--allow-emergency-probe",
            ]
        )
        cls.args._mode = "host"  # main() sets this; run_battery reads it

        # Load through the runner's own resolver: this is the REAL
        # remote_api_schema.py (SchemaValidator API), with api-schema.json
        # found under docs/remote-api/ relative to the repo root.
        schema_mod, schema_info = RUNNER.load_schema_module(cls.schema_path)
        assert schema_mod is not None, schema_info

        cls.result = RUNNER.run_battery(
            "127.0.0.1",
            cls.server.port,
            cls.loaded_key,
            schema_mod,
            schema_info,
            cls.args,
        )

    def test_battery_no_failures_and_only_documented_skip(self):
        summary = self.result["summary"]
        self.assertEqual(summary["fail"], 0, "battery FAILs: %r" % (
            [c for c in self.result["cases"] if c["status"] == "fail"],
        ))
        skip_ids = [c["id"] for c in self.result["cases"] if c["status"] == "skip"]
        device_skip_ids = [
            cid for cid, _cat, _name, _fn in RUNNER.REGISTRY if cid.startswith("w6")
        ]
        self.assertEqual(
            skip_ids, ["p"] + device_skip_ids, "unexpected skips: %r" % skip_ids
        )
        expected_pass = {
            cid for cid, _cat, _name, _fn in RUNNER.REGISTRY
        } - {"p"} - set(device_skip_ids)
        actual_pass = {c["id"] for c in self.result["cases"] if c["status"] == "pass"}
        self.assertEqual(actual_pass, expected_pass)
        # The non-device SKIP must be the documented disabled-marker case.
        skip_case = next(c for c in self.result["cases"] if c["id"] == "p")
        self.assertIn("disabled", skip_case["detail"].lower())
        self.assertEqual(skip_case["category"], 4)
        # Device-only skips name the W6 harness requirement and send nothing.
        for cid in device_skip_ids:
            case = next(c for c in self.result["cases"] if c["id"] == cid)
            self.assertIn("W6 device harness", case["detail"])
            self.assertIsNone(case["requestId"])

    def test_summary_counts_consistent(self):
        result = self.result
        summary = result["summary"]
        cases = result["cases"]
        self.assertEqual(summary["total"], len(cases))
        self.assertEqual(
            summary["total"], summary["pass"] + summary["fail"] + summary["skip"]
        )
        counted = Counter(c["status"] for c in cases)
        self.assertEqual(summary["pass"], counted.get("pass", 0))
        self.assertEqual(summary["fail"], counted.get("fail", 0))
        self.assertEqual(summary["skip"], counted.get("skip", 0))
        self.assertEqual(summary["total"], len(RUNNER.REGISTRY))
        self.assertEqual(summary["total"], 29)

    def test_json_result_structure_keys(self):
        result = self.result
        for key in (
            "target",
            "mode",
            "host",
            "port",
            "startedAtMs",
            "durationMs",
            "summary",
            "latency",
            "schema",
            "key",
            "cases",
        ):
            self.assertIn(key, result, "missing top-level key %r" % key)
        self.assertEqual(result["target"], "fake-e2e")
        self.assertEqual(result["mode"], "host")
        self.assertEqual(result["host"], "127.0.0.1")
        self.assertEqual(result["port"], self.server.port)
        self.assertIsInstance(result["startedAtMs"], int)
        self.assertIsInstance(result["durationMs"], (int, float))
        self.assertGreaterEqual(result["durationMs"], 0)
        self.assertEqual(
            set(result["summary"]), {"total", "pass", "fail", "skip"}
        )
        self.assertTrue(result["schema"]["moduleLoaded"])
        self.assertEqual(result["key"]["keyId"], "test-key")
        self.assertIs(result["key"]["publicKeyMatchesProvided"], True)

        required_case_keys = {
            "id",
            "category",
            "name",
            "status",
            "detail",
            "durationMs",
            "requestId",
            "errorCode",
            "screen",
        }
        self.assertEqual(len(result["cases"]), len(RUNNER.REGISTRY))
        for case in result["cases"]:
            self.assertEqual(set(case), required_case_keys, case["id"])
            self.assertIn(case["status"], ("pass", "fail", "skip"))
            self.assertIsInstance(case["detail"], str)
            self.assertIsInstance(case["durationMs"], (int, float))
            self.assertGreaterEqual(case["durationMs"], 0)
            self.assertIn(case["category"], (1, 4, 6))

        # Latency summaries from BOTH determinism cases (d1 and d2).
        latency = result["latency"]
        self.assertIsNotNone(latency)
        self.assertEqual(set(latency), {"d1", "d2"})
        self.assertEqual(latency["d1"]["action"], "session.status")
        self.assertEqual(latency["d1"]["samples"], 50)
        self.assertEqual(latency["d2"]["action"], "seen.get")
        self.assertEqual(latency["d2"]["samples"], 50)
        for entry in latency.values():
            self.assertIn("p50Ms", entry)
            self.assertIn("p95Ms", entry)
            self.assertIn("nearest-rank", entry["method"])
        self.assertEqual(
            result["schema"]["info"]["api"], "SchemaValidator"
        )
        self.assertTrue(
            result["schema"]["info"]["schemaPath"].endswith("api-schema.json")
        )

    def test_markdown_contains_target_and_pass_rows(self):
        markdown = RUNNER.render_markdown(self.result)
        self.assertIn("# es-remote conformance matrix: fake-e2e", markdown)
        self.assertIn("fake-e2e", markdown)
        self.assertNotIn("| FAIL |", markdown)
        pass_rows = 0
        for case in self.result["cases"]:
            label = "%s %s" % (case["id"], case["name"])
            row = "| fake-e2e | %s | %s |" % (
                label,
                case["status"].upper(),
            )
            self.assertIn(row, markdown, "missing markdown row: %r" % row)
            if case["status"] == "pass":
                pass_rows += 1
        self.assertEqual(pass_rows, self.result["summary"]["pass"])
        self.assertIn("| SKIP |", markdown)
        self.assertIn("p robust.disabled-marker-skip", markdown)
        self.assertIn("| requestId | errorCode | screen | detail |", markdown)
        self.assertIn("w6a device.restart-mid-request-no-double-action", markdown)

    def test_determinism_cases_pass_with_normalization(self):
        by_id = {c["id"]: c for c in self.result["cases"]}
        self.assertIn("normalized-equal", by_id["d1"]["detail"])
        self.assertIn("normalized-equal", by_id["d2"]["detail"])
        self.assertEqual(by_id["d1"]["category"], 6)
        self.assertEqual(by_id["d2"]["category"], 6)

    def test_robustness_cases_pass_against_faithful_fake(self):
        by_id = {c["id"]: c for c in self.result["cases"]}
        for cid in (
            "a", "b", "c", "d", "e", "f", "g", "h", "i",
            "j", "k", "l", "m", "n", "o", "q", "r", "u", "v",
        ):
            self.assertEqual(by_id[cid]["status"], "pass", cid)

    def test_schema_cases_pass_with_real_validator(self):
        by_id = {c["id"]: c for c in self.result["cases"]}
        for cid in ("s1", "s2", "s3"):
            self.assertEqual(
                by_id[cid]["status"], "pass", (cid, by_id[cid]["detail"])
            )
            self.assertIn("external validate", by_id[cid]["detail"])
        self.assertEqual(self.result["schema"]["info"]["api"], "SchemaValidator")

    def test_request_ids_are_uuid4_everywhere(self):
        seen = 0
        for case in self.result["cases"]:
            rid = case["requestId"]
            if rid is None:
                continue
            parsed = uuid.UUID(rid)  # raises if not a uuid
            self.assertEqual(parsed.version, 4, (case["id"], rid))
            seen += 1
        self.assertGreater(seen, 0)

    def test_traceability_fields_recorded(self):
        by_id = {c["id"]: c for c in self.result["cases"]}
        for case in self.result["cases"]:
            self.assertIn("requestId", case)
            self.assertIn("errorCode", case)
            self.assertIn("screen", case)
            if case["errorCode"] is not None:
                self.assertIn(case["errorCode"], RUNNER.ERROR_CODES)
            if case["id"] in ("s2", "d2"):
                # seen.get results carry a screen in the (now valid) seenTree.
                self.assertEqual(case["screen"], "main")
            else:
                # No other fake response carries a screen value.
                self.assertIsNone(case["screen"], case["id"])
        self.assertEqual(by_id["c"]["errorCode"], "AUTH_REFUSED")
        self.assertEqual(by_id["a"]["errorCode"], "INVALID_PAYLOAD")
        self.assertEqual(by_id["b"]["errorCode"], "INVALID_PAYLOAD")
        self.assertIsNone(by_id["p"]["requestId"])
        for cid in ("w6a", "w6b", "w6c", "w6d"):
            self.assertIsNone(by_id[cid]["requestId"])
            self.assertIsNone(by_id[cid]["errorCode"])



class _ScriptedConn:
    """Minimal Conn double: returns one scripted response, records sends."""

    def __init__(self, response=None):
        self.response = response
        self.sent = []

    def send_raw(self, data):
        self.sent.append(data)

    def send_frame(self, payload):
        self.sent.append(payload)

    def try_recv_frame(self, max_len=None):
        return self.response

    def recv_frame(self, max_len=None):
        if self.response is None:
            raise RUNNER.ConnClosed("scripted close")
        return self.response

    def close(self):
        pass


def _ctx_for_scripted(conn, schema_mod=None):
    args = RUNNER.build_arg_parser().parse_args([
        "--target", "scripted",
        "--host", "127.0.0.1",
        "--port", "1",
        "--key", "unused",
        "--out", "/tmp/out.json",
        "--markdown", "/tmp/out.md",
        "--seen-repeat", "1",
        "--timeout", "1",
    ])
    ctx = RUNNER.Ctx(
        "127.0.0.1", 1, {"keyId": "k", "seed": bytes(32)}, schema_mod, {}, args
    )
    ctx.connect = lambda: conn
    ctx.assert_alive = lambda: (True, "scripted alive")
    return ctx


def _success_response_payload():
    # Conn.recv_frame returns the frame PAYLOAD; the scripted double does too.
    return json.dumps(
        {"v": 1, "requestId": str(uuid.uuid4()), "result": {"active": True}}
    ).encode("utf-8")


def _error_response_payload(code):
    return json.dumps(
        {"v": 1, "requestId": None, "error": {"code": code, "message": "m"}}
    ).encode("utf-8")


class CaseTighteningRules(unittest.TestCase):
    """a/b/k must FAIL on a success result, PASS only on error/close."""

    def test_case_a_fails_on_success_result(self):
        ctx = _ctx_for_scripted(_ScriptedConn(_success_response_payload()))
        status, detail = RUNNER.case_a(ctx)
        self.assertEqual(status, "fail")
        self.assertIn("success result", detail)

    def test_case_b_fails_on_success_result(self):
        ctx = _ctx_for_scripted(_ScriptedConn(_success_response_payload()))
        status, detail = RUNNER.case_b(ctx)
        self.assertEqual(status, "fail")
        self.assertIn("success result", detail)

    def test_case_a_passes_on_invalid_payload(self):
        ctx = _ctx_for_scripted(_ScriptedConn(_error_response_payload("INVALID_PAYLOAD")))
        status, detail = RUNNER.case_a(ctx)
        self.assertEqual(status, "pass", detail)

    def test_case_a_passes_on_close(self):
        ctx = _ctx_for_scripted(_ScriptedConn(None))
        status, detail = RUNNER.case_a(ctx)
        self.assertEqual(status, "pass", detail)

    def test_case_a_fails_on_other_error_code(self):
        ctx = _ctx_for_scripted(_ScriptedConn(_error_response_payload("AUTH_REFUSED")))
        status, detail = RUNNER.case_a(ctx)
        self.assertEqual(status, "fail")
        self.assertIn("INVALID_PAYLOAD", detail)

    def test_case_k_fails_on_success_result(self):
        ctx = _ctx_for_scripted(_ScriptedConn(_success_response_payload()))
        status, detail = RUNNER.case_k(ctx)
        self.assertEqual(status, "fail")
        self.assertIn("normal result", detail)

    def test_case_k_passes_on_close(self):
        ctx = _ctx_for_scripted(_ScriptedConn(None))
        status, detail = RUNNER.case_k(ctx)
        self.assertEqual(status, "pass", detail)


class EveryResponseValidation(unittest.TestCase):
    """A schema-invalid response from the fake must turn its case into FAIL."""

    def test_extra_top_level_key_makes_battery_case_fail(self):
        seed = bytes(range(32))
        key = {
            "keyId": "test-key",
            "label": "mutated-fake",
            "seed": seed,
            "publicKey": RUNNER.ed25519_public_from_seed(seed),
        }
        server = FakeServer(RUNNER, key).start()
        self.addCleanup(server.stop)

        def bad_result_response(request_id, result):
            obj = {
                "v": 1,
                "requestId": request_id,
                "result": result,
                "unexpectedExtra": True,
            }
            return json.dumps(obj, separators=(",", ":")).encode("utf-8")

        server._result_response = bad_result_response

        with tempfile.TemporaryDirectory() as td:
            args = RUNNER.build_arg_parser().parse_args([
                "--target", "mutated",
                "--host", "127.0.0.1",
                "--port", str(server.port),
                "--key", "unused-in-run_battery",
                "--schema", os.path.join(HERE, "remote_api_schema.py"),
                "--out", os.path.join(td, "out.json"),
                "--markdown", os.path.join(td, "out.md"),
                "--seen-repeat", "3",
                "--timeout", "5",
                "--allow-emergency-probe",
            ])
            args._mode = "host"
            validator, info = RUNNER.load_schema_module(args.schema)
            self.assertIsNotNone(validator, info)
            result = RUNNER.run_battery(
                "127.0.0.1", server.port, key, validator, info, args
            )

        by_id = {c["id"]: c for c in result["cases"]}
        self.assertEqual(by_id["s1"]["status"], "fail", by_id["s1"])
        self.assertIn("unexpectedExtra", by_id["s1"]["detail"])
        self.assertIn("additional property", by_id["s1"]["detail"])
        # session.status is also used by the liveness/robustness checks, so
        # those cases fail too - proving validation applies to ALL responses,
        # not only the s1-s3 schema cases.
        self.assertEqual(by_id["n"]["status"], "fail", by_id["n"])
        self.assertIn("unexpectedExtra", by_id["n"]["detail"])


class RunnerCliInProcessAgainstFake(unittest.TestCase):
    """Full runner.main() CLI path, invoked in-process (no subprocess)."""

    @classmethod
    def setUpClass(cls):
        cls.seed = bytes(range(32))
        cls.key = {
            "keyId": "test-key",
            "label": "fake-cli",
            "seed": cls.seed,
            "publicKey": RUNNER.ed25519_public_from_seed(cls.seed),
        }
        cls.server = FakeServer(RUNNER, cls.key).start()
        cls.addClassCleanup(cls.server.stop)

        cls._tmp = tempfile.TemporaryDirectory()
        cls.addClassCleanup(cls._tmp.cleanup)
        cls.tmpdir = cls._tmp.name

        cls.key_path = os.path.join(cls.tmpdir, "key.json")
        with open(cls.key_path, "w", encoding="utf-8") as f:
            json.dump(
                {
                    "keyId": "test-key",
                    "label": "fake-cli",
                    "seedHex": cls.seed.hex(),
                    "publicKeyBase64Url": base64.urlsafe_b64encode(
                        cls.key["publicKey"]
                    ).rstrip(b"=").decode("ascii"),
                },
                f,
            )
        cls.schema_path = os.path.join(HERE, "remote_api_schema.py")
        cls.out_path = os.path.join(cls.tmpdir, "cli.json")
        cls.md_path = os.path.join(cls.tmpdir, "cli.md")

    def test_cli_main_in_process_exit_zero_and_outputs(self):
        stdout = io.StringIO()
        stderr = io.StringIO()
        argv = [
            "--target",
            "fake-cli",
            "--host",
            "127.0.0.1",
            "--port",
            str(self.server.port),
            "--key",
            self.key_path,
            "--schema",
            self.schema_path,
            "--out",
            self.out_path,
            "--markdown",
            self.md_path,
            "--seen-repeat",
            "5",
            "--timeout",
            "10",
            "--allow-emergency-probe",  # fake server only; see E2E note
        ]
        with contextlib.redirect_stdout(stdout), contextlib.redirect_stderr(stderr):
            rc = RUNNER.main(argv)

        self.assertEqual(rc, 0, "runner.main rc=%d stderr=%s" % (rc, stderr.getvalue()))
        self.assertIn("FAIL=0", stdout.getvalue())
        self.assertTrue(os.path.isfile(self.out_path))
        self.assertTrue(os.path.isfile(self.md_path))

        with open(self.out_path, encoding="utf-8") as f:
            result = json.load(f)
        self.assertEqual(result["summary"]["total"], 29)
        self.assertEqual(result["summary"]["fail"], 0)
        self.assertEqual(result["summary"]["skip"], 5)
        self.assertEqual(
            {c["id"] for c in result["cases"] if c["status"] == "skip"},
            {"p", "w6a", "w6b", "w6c", "w6d"},
        )
        self.assertEqual(result["target"], "fake-cli")

        markdown = open(self.md_path, encoding="utf-8").read()
        self.assertIn("# es-remote conformance matrix: fake-cli", markdown)
        self.assertIn("fake-cli", markdown)
        self.assertIn("| PASS |", markdown)
        self.assertNotIn("| FAIL |", markdown)


if __name__ == "__main__":
    unittest.main(verbosity=2)