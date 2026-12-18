#!/usr/bin/env python3
"""Unittest for scripts/es-remote (stdlib only)."""

from __future__ import annotations

import base64
import importlib.util
import io
import json
import os
import socket
import struct
import subprocess
import tempfile
import threading
import unittest
from pathlib import Path
import sys

SCRIPT = Path(__file__).resolve().parent / "es-remote"


def load_es_remote():
    spec = importlib.util.spec_from_loader(
        "es_remote", loader=None, origin=str(SCRIPT)
    )
    # spec_from_loader with loader None can't exec; use SourceFileLoader.
    from importlib.machinery import SourceFileLoader

    loader = SourceFileLoader("es_remote_under_test", str(SCRIPT))
    spec = importlib.util.spec_from_loader("es_remote_under_test", loader)
    mod = importlib.util.module_from_spec(spec)
    loader.exec_module(mod)
    return mod


M = load_es_remote()

# RFC 8032 test vectors (Section 7.1)
RFC8032_TEST1 = {
    "name": "TEST 1",
    "seed": bytes.fromhex("9d61b19deffd5a60ba844af492ec2cc44449c5697b326919703bac031cae7f60"),
    "pub": bytes.fromhex("d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511a"),
    "msg": b"",
    "sig": bytes.fromhex(
        "e5564300c360ac729086e2cc806e828a"
        "84877f1eb8e5d974d873e06522490155"
        "5fb8821590a33bacc61e39701cf9b46bd"
        "25bf5f0595bbe24655141438e7a100b"
    ),
}
RFC8032_TEST2 = {
    "name": "TEST 2",
    "seed": bytes.fromhex("4ccd089b28ff96da9db6c346ec114e0f5b8a319f35aba624da8cf6ed4fb8a6fb"),
    "pub": bytes.fromhex("3d4017c3e843895a92b70aa74d1b7ebc9c982ccf2ec4968cc0cd55f12af4660c"),
    "msg": bytes.fromhex("72"),
    "sig": bytes.fromhex(
        "92a009a9f0d4cab8720e820b5f642540"
        "a2b27b5416503f8fb3762223ebdb69da"
        "085ac1e43e15996e458f3613d0f11d8c"
        "387b2eaeb4302aeeb00d291612bb0c00"
    ),
}


class TestEd25519RFC8032(unittest.TestCase):
    def test_test1_sign_verify(self):
        v = RFC8032_TEST1
        pub = M.ed25519_public_from_seed(v["seed"])
        self.assertEqual(v["pub"], pub)
        sig = M.ed25519_sign(v["seed"], v["msg"])
        self.assertEqual(v["sig"], sig)
        self.assertTrue(M.ed25519_verify(sig, v["msg"], pub))

    def test_test2_sign_verify(self):
        v = RFC8032_TEST2
        pub = M.ed25519_public_from_seed(v["seed"])
        self.assertEqual(v["pub"], pub)
        sig = M.ed25519_sign(v["seed"], v["msg"])
        self.assertEqual(v["sig"], sig)
        self.assertTrue(M.ed25519_verify(sig, v["msg"], pub))

    def test_tamper_one_byte_fails(self):
        v = RFC8032_TEST1
        sig = bytearray(M.ed25519_sign(v["seed"], v["msg"]))
        sig[10] ^= 0x01
        self.assertFalse(M.ed25519_verify(bytes(sig), v["msg"], v["pub"]))

    def test_wrong_message_fails(self):
        v = RFC8032_TEST1
        sig = M.ed25519_sign(v["seed"], v["msg"])
        self.assertFalse(M.ed25519_verify(sig, b"x", v["pub"]))

    def test_wrong_pub_fails(self):
        v = RFC8032_TEST1
        sig = M.ed25519_sign(v["seed"], v["msg"])
        bad_pub = bytearray(v["pub"])
        bad_pub[0] ^= 0x01
        self.assertFalse(M.ed25519_verify(sig, v["msg"], bytes(bad_pub)))


class TestCanonicalPayload(unittest.TestCase):
    def test_golden_independent_struct_pack(self):
        # Construct expected bytes INDEPENDENTLY (no call to canonical_signing_payload
        # internals beyond the spec): BE32 count + BE32(len)+utf8 per field.
        request_id = "req-1"
        timestamp_ms = 1735689600000
        nonce = "nonce-1"
        key_id = "kat-key-1"
        action = "ping"
        target_number = None
        payload_canonical_json = "{}"

        fields = [
            request_id,
            str(timestamp_ms),
            nonce,
            key_id,
            action,
            "" if target_number is None else target_number,
            payload_canonical_json,
        ]
        expected = struct.pack(">I", 7)
        for f in fields:
            b = f.encode("utf-8")
            expected += struct.pack(">I", len(b)) + b

        got = M.canonical_signing_payload(
            request_id=request_id,
            timestamp_ms=timestamp_ms,
            nonce=nonce,
            key_id=key_id,
            action=action,
            target_number=target_number,
            payload_canonical_json=payload_canonical_json,
        )
        self.assertEqual(expected, got)
        # Also pin the exact hex for this golden case.
        self.assertEqual(expected.hex(), got.hex())
        # Sanity: starts with count=7
        self.assertEqual(7, struct.unpack(">I", got[:4])[0])

    def test_matches_kat_vector_canonical_hex(self):
        # Use the committed KAT vector as cross-check (same format as Kotlin guard).
        root = Path(__file__).resolve().parent.parent
        vec_path = root / "feature-api/src/test/resources/remotecontrol/kat-vectors.json"
        if not vec_path.exists():
            self.skipTest(f"KAT vector resource not present at {vec_path} (ok on base commits before KAT landed)")
        doc = json.loads(vec_path.read_text(encoding="utf-8"))
        for vec in doc["vectors"]:
            with self.subTest(requestId=vec["requestId"], expectedValid=vec["expectedValid"]):
                got = M.canonical_signing_payload(
                    request_id=vec["requestId"],
                    timestamp_ms=vec["timestampMs"],
                    nonce=vec["nonce"],
                    key_id=vec["keyId"],
                    action=vec["action"],
                    target_number=vec["targetNumber"],
                    payload_canonical_json=vec["payloadCanonicalJson"],
                )
                self.assertEqual(vec["canonicalPayloadHex"], got.hex())

    def test_target_number_empty_string_when_none(self):
        got_none = M.canonical_signing_payload("r", 1, "n", "k", "a", None, "{}")
        got_empty = M.canonical_signing_payload("r", 1, "n", "k", "a", "", "{}")
        # Kotlin uses targetNumber ?: "" so None must encode as empty string field.
        self.assertEqual(got_none, got_empty)

    def test_utf8_payload_length_is_bytes_not_chars(self):
        # café in JSON: "caf\u00e9" when ensure_ascii=True, but we use ensure_ascii=False
        # so the payload is UTF-8 bytes of café. Length prefix must be byte length.
        payload = M.canonical_json({"query": "café"})
        got = M.canonical_signing_payload("r", 1, "n", "k", "state.get", None, payload)
        # Decode manually: last field is payload
        # Walk fields
        off = 4
        fields = []
        for _ in range(7):
            (ln,) = struct.unpack(">I", got[off:off + 4])
            off += 4
            fields.append(got[off:off + ln])
            off += ln
        self.assertEqual(payload.encode("utf-8"), fields[-1])
        self.assertEqual(len(payload.encode("utf-8")), len(fields[-1]))
        # "café" is 5 chars but 6 bytes in UTF-8 (é is 2 bytes)
        self.assertIn("café", payload)
        self.assertGreater(len(payload.encode("utf-8")), len('{"query":"cafe"}'.encode("utf-8")))


class TestEnvelopeEncoding(unittest.TestCase):
    def test_envelope_field_order_and_values(self):
        seed = RFC8032_TEST1["seed"]
        env = M.build_envelope(
            request_id="req-1",
            timestamp_ms=1735689600000,
            nonce="nonce-1",
            key_id="kat-key-1",
            action="ping",
            target_number=None,
            payload_obj={},
            seed=seed,
        )
        self.assertEqual(
            ["v", "requestId", "timestampMs", "nonce", "keyId", "action",
             "targetNumber", "payloadCanonicalJson", "signatureBase64"],
            list(env.keys()),
        )
        self.assertEqual(1, env["v"])
        self.assertIsNone(env["targetNumber"])
        self.assertEqual("{}", env["payloadCanonicalJson"])
        # signature is standard base64 (with padding) and decodes to 64 bytes
        sig = base64.b64decode(env["signatureBase64"])
        self.assertEqual(64, len(sig))
        # verify signature matches canonical payload
        payload = M.canonical_signing_payload(
            "req-1", 1735689600000, "nonce-1", "kat-key-1", "ping", None, "{}"
        )
        self.assertTrue(M.ed25519_verify(sig, payload, RFC8032_TEST1["pub"]))

    def test_signature_is_standard_base64_padded(self):
        seed = RFC8032_TEST1["seed"]
        env = M.build_envelope(
            request_id="r", timestamp_ms=1, nonce="n", key_id="k",
            action="ping", target_number=None, payload_obj={}, seed=seed,
        )
        s = env["signatureBase64"]
        # Standard base64 alphabet (no urlsafe - or _), may have = padding
        self.assertRegex(s, r'^[A-Za-z0-9+/]+=*$')
        # Round-trips via standard decoder
        self.assertEqual(64, len(base64.b64decode(s)))

    def test_payload_canonicalization_sorted_compact(self):
        seed = RFC8032_TEST1["seed"]
        env = M.build_envelope(
            request_id="r", timestamp_ms=1, nonce="n", key_id="k",
            action="act", target_number=None,
            payload_obj={"z": 1, "a": 2, "m": {"b": 1, "a": 0}},
            seed=seed,
        )
        self.assertEqual('{"a":2,"m":{"a":0,"b":1},"z":1}', env["payloadCanonicalJson"])

    def test_compact_json_no_spaces(self):
        env = M.build_envelope(
            request_id="r", timestamp_ms=1, nonce="n", key_id="k",
            action="ping", target_number=None, payload_obj={}, seed=RFC8032_TEST1["seed"],
        )
        framed = M.encode_frame(env)
        # The JSON body (after 4-byte header) should not contain ": " or ", "
        body = framed[4:]
        self.assertNotIn(b": ", body)
        self.assertNotIn(b", ", body)


class TestFraming(unittest.TestCase):
    def test_frame_roundtrip(self):
        env = {"v": 1, "requestId": "r", "ok": True}
        frame = M.encode_frame(env)
        (ln,) = struct.unpack(">I", frame[:4])
        self.assertEqual(len(frame) - 4, ln)
        decoded = json.loads(frame[4:].decode("utf-8"))
        self.assertEqual(env, decoded)

    def test_read_frame_chunked_socketpair(self):
        # Byte-by-byte delivery through a real socketpair.
        env = {"v": 1, "requestId": "req-chunk", "ok": True, "result": {"x": 1}}
        frame = M.encode_frame(env)
        s1, s2 = socket.socketpair()
        try:
            def sender():
                for i in range(len(frame)):
                    s1.sendall(frame[i:i + 1])
                s1.shutdown(socket.SHUT_WR)

            t = threading.Thread(target=sender)
            t.start()
            got = M.read_frame(s2, timeout=2.0)
            t.join(timeout=2.0)
            self.assertEqual(env, got)
        finally:
            s1.close()
            s2.close()

    def test_read_frame_rejects_oversize(self):
        s1, s2 = socket.socketpair()
        try:
            # Claim a 5MiB frame length but send no body.
            s1.sendall(struct.pack(">I", 5 * 1024 * 1024))
            s1.shutdown(socket.SHUT_WR)
            with self.assertRaises(IOError) as ctx:
                M.read_frame(s2, timeout=2.0, max_len=4 * 1024 * 1024)
            self.assertIn("too large", str(ctx.exception))
        finally:
            s1.close()
            s2.close()

    def test_read_exact_short_read_errors(self):
        s1, s2 = socket.socketpair()
        try:
            s1.sendall(b"\x00\x00")
            s1.close()  # EOF after 2 bytes
            with self.assertRaises(IOError):
                M.read_exact(s2, 4, timeout=2.0)
        finally:
            try:
                s2.close()
            except Exception:
                pass


class TestKeygenAndProvisioning(unittest.TestCase):
    def test_keygen_sign_verify_roundtrip(self):
        # Simulate keygen core: random seed -> pub -> sign -> verify.
        seed = os.urandom(32)
        pub_raw = M.ed25519_public_from_seed(seed)
        self.assertEqual(32, len(pub_raw))
        msg = b"hello"
        sig = M.ed25519_sign(seed, msg)
        self.assertTrue(M.ed25519_verify(sig, msg, pub_raw))

    def test_provision_x509_prefix_and_length(self):
        seed = RFC8032_TEST1["seed"]
        pub_raw = M.ed25519_public_from_seed(seed)
        der = M.public_key_x509_der(pub_raw)
        prefix = bytes.fromhex("302a300506032b6570032100")
        self.assertTrue(der.startswith(prefix))
        self.assertEqual(44, len(der))  # 12-byte prefix + 32-byte key
        # base64url no padding roundtrip
        b64url = M.public_key_base64url(pub_raw)
        self.assertNotIn("=", b64url)
        self.assertNotIn("+", b64url)
        self.assertNotIn("/", b64url)
        decoded = M.b64url_nopad_decode(b64url)
        self.assertEqual(der, decoded)
        self.assertTrue(decoded.startswith(prefix))
        self.assertEqual(44, len(decoded))

    def test_raw_public_from_provisioning_b64url(self):
        seed = RFC8032_TEST1["seed"]
        pub_raw = M.ed25519_public_from_seed(seed)
        b64url = M.public_key_base64url(pub_raw)
        recovered = M.raw_public_from_provisioning_b64url(b64url)
        self.assertEqual(pub_raw, recovered)

    def test_kat_key_x509_matches(self):
        # Cross-check against the committed KAT test key.
        root = Path(__file__).resolve().parent.parent
        vec_path = root / "feature-api/src/test/resources/remotecontrol/kat-vectors.json"
        if not vec_path.exists():
            self.skipTest(f"KAT vector resource not present at {vec_path} (ok on base commits before KAT landed)")
        doc = json.loads(vec_path.read_text(encoding="utf-8"))
        tk = doc["testKey"]
        seed = bytes.fromhex(tk["seedHex"])
        pub_raw = M.ed25519_public_from_seed(seed)
        self.assertEqual(tk["publicKeyRawHex"], pub_raw.hex())
        der = M.public_key_x509_der(pub_raw)
        self.assertEqual(tk["publicKeyX509Base64"], base64.b64encode(der).decode("ascii"))
        # and the b64url form decodes to same DER
        b64url = M.public_key_base64url(pub_raw)
        self.assertEqual(der, M.b64url_nopad_decode(b64url))

    def test_cmd_keygen_writes_keyfile_and_no_seed_print(self):
        with tempfile.TemporaryDirectory() as td:
            out = Path(td) / "keys"
            buf = io.StringIO()
            old = sys.stdout
            try:
                sys.stdout = buf
                rc = M.cmd_keygen(argparse_ns(
                    out=str(out), key_id="test-key", label="Test",
                    seed_hex=RFC8032_TEST1["seed"].hex(), force=False,
                ))
            finally:
                sys.stdout = old
            self.assertEqual(0, rc)
            printed = buf.getvalue()
            self.assertNotIn(RFC8032_TEST1["seed"].hex(), printed)
            self.assertIn("test-key", printed)
            key_path = out / "key.json"
            self.assertTrue(key_path.exists())
            data = json.loads(key_path.read_text())
            self.assertEqual("test-key", data["keyId"])
            self.assertEqual("Test", data["label"])
            self.assertEqual(RFC8032_TEST1["seed"].hex(), data["seedHex"])
            # public key is base64url(no pad) of X509 DER
            der = M.b64url_nopad_decode(data["publicKeyBase64Url"])
            self.assertTrue(der.startswith(bytes.fromhex("302a300506032b6570032100")))
            self.assertEqual(44, len(der))
            # perms 0600
            mode = oct(key_path.stat().st_mode & 0o777)
            self.assertEqual("0o600", mode)

    def test_cmd_keygen_refuses_overwrite_without_force(self):
        with tempfile.TemporaryDirectory() as td:
            out = Path(td) / "keys"
            out.mkdir()
            (out / "key.json").write_text("{}")
            buf = io.StringIO()
            old = sys.stdout, sys.stderr
            try:
                sys.stdout = buf
                sys.stderr = io.StringIO()
                rc = M.cmd_keygen(argparse_ns(
                    out=str(out), key_id="k", label="l", seed_hex=None, force=False,
                ))
            finally:
                sys.stdout, sys.stderr = old
            self.assertEqual(2, rc)


class TestTransportHelpers(unittest.TestCase):
    def test_adb_forward_parse_and_remove(self):
        calls = []

        def fake_run(cmd, capture_output, text):
            calls.append(cmd)
            # Simulate `adb -s SERIAL forward tcp:0 tcp:8477` -> prints chosen port
            return subprocess.CompletedProcess(cmd, 0, stdout="12345\n", stderr="")

        old = subprocess.run
        try:
            subprocess.run = fake_run
            host, port, spec = M.adb_forward("ABC123", 8477)
        finally:
            subprocess.run = old
        self.assertEqual("127.0.0.1", host)
        self.assertEqual(12345, port)
        self.assertEqual("tcp:12345", spec)
        self.assertEqual(["adb", "-s", "ABC123", "forward", "tcp:0", "tcp:8477"], calls[0])

        # remove
        calls2 = []

        def fake_run2(cmd, capture_output, text):
            calls2.append(cmd)
            return subprocess.CompletedProcess(cmd, 0, stdout="", stderr="")

        try:
            subprocess.run = fake_run2
            M.adb_forward_remove("ABC123", "tcp:12345")
        finally:
            subprocess.run = old
        self.assertEqual(["adb", "-s", "ABC123", "forward", "--remove", "tcp:12345"], calls2[0])

    def test_adb_forward_failure_raises(self):
        def fake_run(cmd, capture_output, text):
            return subprocess.CompletedProcess(cmd, 1, stdout="", stderr="no device")

        old = subprocess.run
        try:
            subprocess.run = fake_run
            with self.assertRaises(RuntimeError) as ctx:
                M.adb_forward(None, 8477)
        finally:
            subprocess.run = old
        self.assertIn("adb forward failed", str(ctx.exception))

    def test_parse_tailnet_target(self):
        self.assertEqual(("100.1.2.3", 8477), M.parse_tailnet_target("100.1.2.3", 8477))
        self.assertEqual(("100.1.2.3", 9999), M.parse_tailnet_target("100.1.2.3:9999", 8477))
        self.assertEqual(("myhost.ts.net", 8477), M.parse_tailnet_target("myhost.ts.net", 8477))
        self.assertEqual(("myhost.ts.net", 1234), M.parse_tailnet_target("myhost.ts.net:1234", 8477))


class TestDialAndRaw(unittest.TestCase):
    def test_dial_forms_emergency_number_payload(self):
        # The CLI must NOT block emergency numbers locally; it must form the request.
        # We intercept send_request to capture the envelope.
        captured = {}

        def fake_send_request(**kwargs):
            captured.update(kwargs)
            return {"id": kwargs["envelope"]["requestId"], "ok": False, "error": {"code": "EMERGENCY_BLOCKED", "message": "blocked"}}

        old = M.send_request
        old_out, old_err = sys.stdout, sys.stderr
        try:
            M.send_request = fake_send_request
            sys.stdout = io.StringIO()
            sys.stderr = io.StringIO()
            rc = M.main([
                "--key", self._write_key(),
                "--tailnet", "127.0.0.1:1",
                "dial", "911",
            ])
            err_out = sys.stderr.getvalue()
        finally:
            M.send_request = old
            sys.stdout, sys.stderr = old_out, old_err
        # CLI should have sent the request and surfaced server error as exit 1.
        self.assertEqual(1, rc)
        self.assertIn("EMERGENCY_BLOCKED", err_out)
        env = captured["envelope"]
        self.assertEqual("dial", env["action"])
        self.assertEqual("911", env["targetNumber"])
        self.assertEqual('{"number":"911"}', env["payloadCanonicalJson"])
        # Signature verifies over the emergency-target envelope (client signed it).
        key = json.loads(Path(self._key_path).read_text())
        seed = bytes.fromhex(key["seedHex"])
        pub = M.ed25519_public_from_seed(seed)
        payload = M.canonical_signing_payload(
            env["requestId"], env["timestampMs"], env["nonce"], env["keyId"],
            env["action"], env["targetNumber"], env["payloadCanonicalJson"],
        )
        self.assertTrue(M.ed25519_verify(base64.b64decode(env["signatureBase64"]), payload, pub))

    def test_raw_canonicalizes_payload(self):
        captured = {}

        def fake_send_request(**kwargs):
            captured.update(kwargs)
            return {"id": "x", "ok": True, "result": {"ok": True}}

        old = M.send_request
        old_out = sys.stdout
        try:
            M.send_request = fake_send_request
            sys.stdout = io.StringIO()
            rc = M.main([
                "--key", self._write_key(),
                "--tailnet", "127.0.0.1:1",
                "raw", "ping", "--payload", '{"b":1,"a":2}',
            ])
        finally:
            M.send_request = old
            sys.stdout = old_out
        self.assertEqual(0, rc)
        env = captured["envelope"]
        # Canonicalized (sorted keys, compact)
        self.assertEqual('{"a":2,"b":1}', env["payloadCanonicalJson"])

    def _write_key(self) -> str:
        td = tempfile.mkdtemp()
        self.addCleanup(lambda: __import__("shutil").rmtree(td, ignore_errors=True))
        key_path = Path(td) / "key.json"
        seed = RFC8032_TEST1["seed"]
        pub = M.public_key_base64url(M.ed25519_public_from_seed(seed))
        key_path.write_text(json.dumps({
            "keyId": "kat-key-1",
            "label": "test",
            "seedHex": seed.hex(),
            "publicKeyBase64Url": pub,
        }))
        self._key_path = str(key_path)
        return str(key_path)


class TestSeenPingCLI(unittest.TestCase):
    def test_seen_prints_result_json(self):
        captured = {}

        def fake_send_request(**kwargs):
            captured.update(kwargs)
            return {"id": "x", "ok": True, "result": {"seen": True, "screen": "home"}}

        old = M.send_request
        buf = io.StringIO()
        old_out = sys.stdout
        try:
            M.send_request = fake_send_request
            sys.stdout = buf
            key_path = _write_temp_key(self)
            rc = M.main(["--key", key_path, "--tailnet", "127.0.0.1:1", "seen"])
        finally:
            M.send_request = old
            sys.stdout = old_out
        self.assertEqual(0, rc)
        env = captured["envelope"]
        self.assertEqual("seen.get", env["action"])
        self.assertIsNone(env["targetNumber"])
        self.assertEqual("{}", env["payloadCanonicalJson"])
        printed = json.loads(buf.getvalue())
        self.assertEqual({"screen": "home", "seen": True}, printed)  # sorted keys

    def test_ping_payload_empty_object(self):
        captured = {}

        def fake_send_request(**kwargs):
            captured.update(kwargs)
            return {"id": "x", "ok": True, "result": {"pong": True}}

        old = M.send_request
        old_out = sys.stdout
        try:
            M.send_request = fake_send_request
            sys.stdout = io.StringIO()
            key_path = _write_temp_key(self)
            rc = M.main(["--key", key_path, "--tailnet", "127.0.0.1:1", "ping"])
        finally:
            M.send_request = old
            sys.stdout = old_out
        self.assertEqual(0, rc)
        self.assertEqual("session.status", captured["envelope"]["action"])
        self.assertEqual("{}", captured["envelope"]["payloadCanonicalJson"])


def _write_temp_key(testcase: unittest.TestCase) -> str:
    td = tempfile.mkdtemp()
    testcase.addCleanup(lambda: __import__("shutil").rmtree(td, ignore_errors=True))
    key_path = Path(td) / "key.json"
    seed = RFC8032_TEST1["seed"]
    pub = M.public_key_base64url(M.ed25519_public_from_seed(seed))
    key_path.write_text(json.dumps({
        "keyId": "kat-key-1",
        "label": "test",
        "seedHex": seed.hex(),
        "publicKeyBase64Url": pub,
    }))
    return str(key_path)


def argparse_ns(**kwargs):
    import argparse
    return argparse.Namespace(**kwargs)


if __name__ == "__main__":
    unittest.main()
