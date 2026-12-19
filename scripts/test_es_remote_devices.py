#!/usr/bin/env python3
"""Unittest for es-remote --device routing/registry/locks (stdlib only, fake binaries)."""

from __future__ import annotations

import fcntl
import importlib.machinery
import importlib.util
import io
import json
import os
import socket
import stat
import subprocess
import tempfile
import textwrap
import unittest
from pathlib import Path
from unittest import mock


SCRIPT = Path(__file__).resolve().parent / "es-remote"


def load_es_remote():
    loader = importlib.machinery.SourceFileLoader("es_remote_devices_under_test", str(SCRIPT))
    spec = importlib.util.spec_from_loader(loader.name, loader)
    mod = importlib.util.module_from_spec(spec)
    loader.exec_module(mod)
    return mod


M = load_es_remote()


def _write_exec(path: Path, content: str) -> None:
    path.write_text(content, encoding="utf-8")
    path.chmod(path.stat().st_mode | stat.S_IXUSR | stat.S_IXGRP | stat.S_IXOTH)


def _make_fake_adb(bin_dir: Path, state: dict) -> Path:
    # adb behavior driven by state files in bin_dir.
    (bin_dir / "adb_state.json").write_text(json.dumps(state), encoding="utf-8")
    p = bin_dir / "adb"
    _write_exec(p, r"""#!/usr/bin/env python3
import json, os, sys, pathlib
state_path = pathlib.Path(__file__).with_name('adb_state.json')
state = json.loads(state_path.read_text())
log = pathlib.Path(__file__).with_name('adb.log')
with log.open('a') as f: f.write(' '.join(sys.argv[1:]) + '\n')
args = sys.argv[1:]
def out(s=''):
    sys.stdout.write(s)
    sys.exit(0)
if args[:1] == ['devices']:
    lines = ['List of devices attached']
    for s, st in state.get('devices', []):
        lines.append(f'{s}\t{st}')
    out('\n'.join(lines) + '\n')
if args[:1] == ['connect']:
    ser = args[1]
    state.setdefault('connected', []).append(ser)
    # if in connectable list, mark device present
    for d in state.get('connectable', []):
        if d == ser:
            if [ser,'device'] not in state.setdefault('devices', []):
                state['devices'].append([ser,'device'])
    state_path.write_text(json.dumps(state))
    out(f'connected to {ser}\n')
if args[:1] == ['disconnect']:
    out('disconnected\n')
if args[:2] == ['-s', ]:
    pass
# handle -s SERIAL ...
if len(args) >= 2 and args[0] == '-s':
    serial = args[1]
    rest = args[2:]
    if rest[:2] == ['shell', 'true']:
        # succeed only if serial is a device
        if [serial,'device'] in state.get('devices', []):
            out('')
        sys.stderr.write('not found\n'); sys.exit(1)
    if rest[:2] == ['shell', 'dumpsys'] and 'package' in rest:
        if [serial,'device'] in state.get('devices', []):
            out('versionName=1.2.3\n')
        sys.stderr.write('error\n'); sys.exit(1)
    if rest[:1] == ['shell']:
        # general shell command: succeed
        if [serial,'device'] in state.get('devices', []):
            out('')
        sys.stderr.write('not found\n'); sys.exit(1)
    if rest[:1] == ['forward']:
        # not used by these tests (emulator path uses seatssh)
        if rest[1] == 'tcp:0':
            out('45678\n')
        if rest[1] == '--remove':
            out('')
        out('45678\n')
    if rest[:1] == ['get-state']:
        if [serial,'device'] in state.get('devices', []):
            out('device\n')
        out('unknown\n'); sys.exit(1)
    out('')
# fallback
out('')
""")
    return p


def _make_fake_seatssh(bin_dir: Path, state: dict) -> Path:
    (bin_dir / "seatssh_state.json").write_text(json.dumps(state), encoding="utf-8")
    p = bin_dir / "seatssh"
    _write_exec(p, r"""#!/usr/bin/env python3
import json, os, sys, pathlib
state_path = pathlib.Path(__file__).with_name('seatssh_state.json')
state = json.loads(state_path.read_text())
log = pathlib.Path(__file__).with_name('seatssh.log')
with log.open('a') as f: f.write(' '.join(sys.argv[1:]) + '\n')
args = sys.argv[1:]
# args: <vm> <kh> <remote-cmd...>
if len(args) >= 3:
    vm = args[0]
    kh = args[1]
    cmd = ' '.join(args[2:])
    state.setdefault('calls', []).append({'vm': vm, 'kh': kh, 'cmd': cmd})
    state_path.write_text(json.dumps(state))
    if 'forward tcp:0' in cmd:
        sys.stdout.write(str(state.get('forward_port', 45555)) + '\n')
        sys.exit(0)
    if 'forward --remove' in cmd:
        sys.stdout.write('')
        sys.exit(0)
    if 'get-state' in cmd:
        # cmd includes serial; return device for known
        sys.stdout.write('device\n')
        sys.exit(0)
    if 'dumpsys package' in cmd:
        sys.stdout.write('versionName=9.9.9\n')
        sys.exit(0)
    sys.stdout.write('')
    sys.exit(0)
sys.stderr.write('bad args\n')
sys.exit(2)
""")
    return p


class TestRegistry(unittest.TestCase):
    def test_load_registry_merges_defaults_and_file_wins(self):
        with tempfile.TemporaryDirectory() as td:
            reg = Path(td) / "devices.json"
            reg.write_text(json.dumps({"devices": {"s20": {"kind": "phone", "serial": "OVERRIDE"}, "myrtl": {"kind": "rtl", "hostport": "1.2.3.4:5555"}}}), encoding="utf-8")
            with mock.patch.dict(os.environ, {"ES_REMOTE_DEVICES": str(reg)}):
                got = M.load_registry()
            self.assertEqual("OVERRIDE", got["devices"]["s20"]["serial"])
            # default s25 still present
            self.assertEqual("phone", got["devices"]["s25"]["kind"])
            self.assertEqual("rtl", got["devices"]["myrtl"]["kind"])

    def test_save_registry_atomic_and_mode(self):
        with tempfile.TemporaryDirectory() as td:
            reg = Path(td) / "devices.json"
            saved = M.save_registry({"devices": {"x": {"kind": "rtl", "hostport": "127.0.0.1:1"}}}, reg)
            self.assertEqual(reg, saved)
            self.assertTrue(reg.exists())
            # no tmp leftovers
            leftovers = list(Path(td).glob("*.tmp"))
            self.assertEqual([], leftovers)
            mode = reg.stat().st_mode & 0o777
            self.assertEqual(0o600, mode)
            loaded = json.loads(reg.read_text())
            self.assertEqual("rtl", loaded["devices"]["x"]["kind"])

    def test_load_file_registry_no_defaults(self):
        with tempfile.TemporaryDirectory() as td:
            reg = Path(td) / "devices.json"
            reg.write_text(json.dumps({"devices": {"myrtl": {"kind": "rtl", "hostport": "1.2.3.4:5555"}}}), encoding="utf-8")
            got = M.load_file_registry(reg)
            self.assertEqual(["myrtl"], list(got["devices"].keys()))


class TestBoardClaims(unittest.TestCase):
    def test_board_claims_latest_and_release(self):
        with tempfile.TemporaryDirectory() as td:
            board = Path(td) / "board.md"
            board.write_text(textwrap.dedent("""\
                CLAIM emu5570: agent-a
                CLAIM VM141: agent-b
                RELEASE emu5570: done
                CLAIM s20: agent-c
            """), encoding="utf-8")
            claims = M.board_claims(board)
            self.assertNotIn("emu5570", claims)
            self.assertIn("VM141", claims)
            self.assertIn("s20", claims)

    def test_board_claim_for_device_tokens(self):
        with tempfile.TemporaryDirectory() as td:
            board = Path(td) / "board.md"
            board.write_text("CLAIM VM134: someone\n", encoding="utf-8")
            entry = {"kind": "emulator", "vm": 134, "serial": "emulator-5570"}
            claim = M.board_claim_for_device("emu5570", entry, board)
            self.assertIsNotNone(claim)
            self.assertIn("VM134", claim)


class TestPhoneLock(unittest.TestCase):
    def test_phone_lock_conflict(self):
        with tempfile.TemporaryDirectory() as td:
            with mock.patch.dict(os.environ, {"ES_REMOTE_PHONE_LOCK_DIR": td}):
                lock_path = Path(td) / "s20.lock"
                # hold lock in-process
                f = open(lock_path, "a+")
                self.addCleanup(f.close)
                fcntl.flock(f.fileno(), fcntl.LOCK_EX | fcntl.LOCK_NB)
                with self.assertRaises(M.DeviceClaimedError):
                    with M.phone_lock("s20"):
                        pass


class TestRtlCommands(unittest.TestCase):
    def test_rtl_add_rm_roundtrip(self):
        with tempfile.TemporaryDirectory() as td:
            reg = Path(td) / "devices.json"
            bin_dir = Path(td) / "bin"
            bin_dir.mkdir()
            _make_fake_adb(bin_dir, {"devices": [], "connectable": []})
            env = {"ES_REMOTE_DEVICES": str(reg), "PATH": str(bin_dir) + os.pathsep + os.environ.get("PATH", "")}
            with mock.patch.dict(os.environ, env, clear=False):
                rc = M.main(["rtl", "add", "myrtl", "127.0.0.1:5555"])
                self.assertEqual(0, rc)
                data = json.loads(reg.read_text())
                self.assertEqual({"kind": "rtl", "hostport": "127.0.0.1:5555"}, data["devices"]["myrtl"])
                rc = M.main(["rtl", "rm", "myrtl"])
                self.assertEqual(0, rc)
                data = json.loads(reg.read_text())
                self.assertNotIn("myrtl", data["devices"])

    def test_rtl_add_validation(self):
        with tempfile.TemporaryDirectory() as td:
            reg = Path(td) / "devices.json"
            with mock.patch.dict(os.environ, {"ES_REMOTE_DEVICES": str(reg)}, clear=False):
                buf = io.StringIO()
                with mock.patch("sys.stderr", buf):
                    rc = M.main(["rtl", "add", "Bad Name", "127.0.0.1:5555"])
                self.assertEqual(2, rc)
                buf = io.StringIO()
                with mock.patch("sys.stderr", buf):
                    rc = M.main(["rtl", "add", "okname", "not-a-hostport"])
                self.assertEqual(2, rc)

    def test_rtl_rm_missing(self):
        with tempfile.TemporaryDirectory() as td:
            reg = Path(td) / "devices.json"
            reg.write_text(json.dumps({"devices": {}}), encoding="utf-8")
            with mock.patch.dict(os.environ, {"ES_REMOTE_DEVICES": str(reg)}, clear=False):
                buf = io.StringIO()
                with mock.patch("sys.stderr", buf):
                    rc = M.main(["rtl", "rm", "nosuch"])
                self.assertEqual(2, rc)

class TestResolution(unittest.TestCase):
    def test_raw_serial_passthrough(self):
        with tempfile.TemporaryDirectory() as td:
            bin_dir = Path(td) / "bin"; bin_dir.mkdir()
            _make_fake_adb(bin_dir, {"devices": [["RFCNA0CM7LY", "device"]], "connectable": []})
            env = {"PATH": str(bin_dir) + os.pathsep + os.environ.get("PATH", ""), "ES_REMOTE_DEVICES": str(Path(td)/"none.json")}
            with mock.patch.dict(os.environ, env, clear=False):
                sess, entry = M.resolve_named_device("RFCNA0CM7LY", force=False, for_conformance=False, timeout=5)
                self.assertEqual("RFCNA0CM7LY", sess.serial)
                self.assertFalse(sess.direct)
                sess.close()

    def test_unknown_device_error(self):
        with tempfile.TemporaryDirectory() as td:
            env = {"ES_REMOTE_DEVICES": str(Path(td)/"none.json")}
            with mock.patch.dict(os.environ, env, clear=False):
                with self.assertRaises(M.UnknownDeviceError):
                    M.resolve_named_device("nosuchdev", force=False, for_conformance=False, timeout=5)

    def test_unknown_device_cli_exit_2(self):
        with tempfile.TemporaryDirectory() as td:
            env = {"ES_REMOTE_DEVICES": str(Path(td)/"none.json")}
            with mock.patch.dict(os.environ, env, clear=False):
                buf = io.StringIO()
                with mock.patch("sys.stderr", buf):
                    rc = M.main(["--device", "nosuchdev", "ping"])
                self.assertEqual(2, rc)
                self.assertIn("unknown device", buf.getvalue())

    def test_device_mutual_exclusion(self):
        buf = io.StringIO()
        with mock.patch("sys.stderr", buf):
            rc = M.main(["--device", "s20", "--serial", "X", "ping"])
        self.assertEqual(2, rc)
        self.assertIn("mutually exclusive", buf.getvalue())

    def test_hostport_passthrough_direct(self):
        sess, entry = M.resolve_named_device("127.0.0.1:5555", force=False, for_conformance=False, timeout=5)
        self.assertTrue(sess.direct)
        self.assertEqual("127.0.0.1", sess.host)
        self.assertEqual(5555, sess.port)
        sess.close()

    def test_rtl_resolution(self):
        with tempfile.TemporaryDirectory() as td:
            bin_dir = Path(td) / "bin"; bin_dir.mkdir()
            _make_fake_adb(bin_dir, {"devices": [], "connectable": ["10.0.0.9:5555"]})
            reg = Path(td) / "devices.json"
            reg.write_text(json.dumps({"devices": {"myrtl": {"kind": "rtl", "hostport": "10.0.0.9:5555"}}}), encoding="utf-8")
            env = {"PATH": str(bin_dir) + os.pathsep + os.environ.get("PATH", ""), "ES_REMOTE_DEVICES": str(reg)}
            with mock.patch.dict(os.environ, env, clear=False):
                sess, entry = M.resolve_named_device("myrtl", force=False, for_conformance=False, timeout=5)
                # RTL bridge speaks adbd: serial-mode session (adb forward),
                # NOT a direct TCP session to host:port.
                self.assertFalse(sess.direct)
                self.assertEqual("10.0.0.9:5555", sess.serial)
                sess.close()


class TestPhonePick(unittest.TestCase):
    def test_pick_tailnet_first(self):
        with tempfile.TemporaryDirectory() as td:
            bin_dir = Path(td) / "bin"; bin_dir.mkdir()
            # tailnet present
            state = {"devices": [["100.1.2.3:5555", "device"]], "connectable": ["100.1.2.3:5555"]}
            _make_fake_adb(bin_dir, state)
            env = {"PATH": str(bin_dir) + os.pathsep + os.environ.get("PATH", ""), "HOME": td}
            with mock.patch.dict(os.environ, env, clear=False):
                got = M.resolve_phone_serial("s20", {"serial": "S", "tailnet": "100.1.2.3:5555", "lan": "192.168.1.2:5555"})
            self.assertEqual("100.1.2.3:5555", got)

    def test_pick_fallback_lan_then_tailnet_repair(self):
        with tempfile.TemporaryDirectory() as td:
            bin_dir = Path(td) / "bin"; bin_dir.mkdir()
            # tailnet not present initially, lan present; connect makes tailnet present on retry (simulate repair)
            # We simulate by making tailnet connectable and lan connectable but tailnet not in devices initially.
            # Our fake adb: connect adds device if in connectable. So tailnet is connectable -> first try will connect it.
            # To test fallback, make tailnet NOT connectable at first by custom adb script.
            p = bin_dir / "adb"
            _write_exec(p, r"""#!/usr/bin/env python3
import json, os, sys, pathlib
state_path = pathlib.Path(__file__).with_name('state.json')
if not state_path.exists():
    state = {'devices': [['192.168.1.2:5555','device']], 'phase': 0}
    state_path.write_text(json.dumps(state))
state = json.loads(state_path.read_text())
args = sys.argv[1:]
def out(s=''):
    sys.stdout.write(s); sys.exit(0)
if args[:1] == ['devices']:
    lines=['List of devices attached'] + [f"{s}\t{st}" for s,st in state['devices']]
    out('\n'.join(lines)+'\n')
if args[:1] == ['connect']:
    ser = args[1]
    # allow lan connect always; allow tailnet only after phase>=1
    if ser == '192.168.1.2:5555':
        if [ser,'device'] not in state['devices']: state['devices'].append([ser,'device'])
        state_path.write_text(json.dumps(state)); out('connected\n')
    if ser == '100.1.2.3:5555':
        if state.get('phase',0) >= 1:
            if [ser,'device'] not in state['devices']: state['devices'].append([ser,'device'])
            state_path.write_text(json.dumps(state)); out('connected\n')
        sys.stderr.write('fail\n'); sys.exit(1)
    sys.exit(1)
if args[:1] == ['disconnect']:
    out('')
if len(args)>=2 and args[0]=='-s':
    ser=args[1]; rest=args[2:]
    if rest[:2] == ['shell','true']:
        if [ser,'device'] in state['devices']: out('')
        sys.exit(1)
    if rest[:1] == ['shell']:
        # repair command bumps phase
        cmd = ' '.join(rest)
        if 'tailscale' in cmd:
            state['phase'] = state.get('phase',0) + 1
            state_path.write_text(json.dumps(state))
        if [ser,'device'] in state['devices']: out('')
        sys.exit(1)
out('')
""")
            env = {"PATH": str(bin_dir) + os.pathsep + os.environ.get("PATH", ""), "HOME": td}
            with mock.patch.dict(os.environ, env, clear=False):
                with mock.patch("time.sleep", return_value=None):
                    got = M.resolve_phone_serial("s20", {"serial": "USB", "tailnet": "100.1.2.3:5555", "lan": "192.168.1.2:5555"})
            # After repair+retry, tailnet should become reachable
            self.assertEqual("100.1.2.3:5555", got)

    def test_pick_usb_via(self):
        with tempfile.TemporaryDirectory() as td:
            bin_dir = Path(td) / "bin"; bin_dir.mkdir()
            state = {"devices": [["USB1", "device"]], "connectable": ["USB1"]}
            _make_fake_adb(bin_dir, state)
            env = {"PATH": str(bin_dir) + os.pathsep + os.environ.get("PATH", ""), "ES_PHONE_VIA": "usb"}
            with mock.patch.dict(os.environ, env, clear=False):
                got = M.resolve_phone_serial("s20", {"serial": "USB1", "tailnet": "100.1.2.3:5555", "lan": "192.168.1.2:5555"})
            self.assertEqual("USB1", got)

    def test_pick_fallback_lan_when_tailnet_never_recovers(self):
        with tempfile.TemporaryDirectory() as td:
            bin_dir = Path(td) / "bin"; bin_dir.mkdir()
            # lan available, tailnet never connectable
            state = {"devices": [["192.168.1.2:5555", "device"]], "connectable": ["192.168.1.2:5555"]}
            _make_fake_adb(bin_dir, state)
            env = {"PATH": str(bin_dir) + os.pathsep + os.environ.get("PATH", ""), "HOME": td}
            with mock.patch.dict(os.environ, env, clear=False):
                with mock.patch("time.sleep", return_value=None):
                    got = M.resolve_phone_serial("s20", {"serial": "USB1", "tailnet": "100.1.2.3:5555", "lan": "192.168.1.2:5555"})
            self.assertEqual("192.168.1.2:5555", got)


class TestEmulatorArgv(unittest.TestCase):
    def test_build_tunnel_argv(self):
        argv = M.build_emulator_tunnel_argv(kh="/tmp/kh/134", vm=134, local_port=12345, vm_forward_port=45678)
        self.assertEqual("ssh", argv[0])
        self.assertIn("-N", argv)
        self.assertIn("127.0.0.1:12345:127.0.0.1:45678", " ".join(argv))
        self.assertIn("UserKnownHostsFile=/tmp/kh/134", " ".join(argv))
        self.assertIn("pve-health-transport.sock", " ".join(argv))
        self.assertIn("-p", argv)
        self.assertIn("22134", argv)

    def test_parse_forward_port(self):
        self.assertEqual(45678, M.parse_forward_port("45678\n"))
        self.assertEqual(123, M.parse_forward_port("some noise 123"))
        with self.assertRaises(RuntimeError):
            M.parse_forward_port("nope")


class TestDevicesCommand(unittest.TestCase):
    def test_devices_no_probe_json(self):
        with tempfile.TemporaryDirectory() as td:
            reg = Path(td) / "devices.json"
            reg.write_text(json.dumps({"devices": {"myrtl": {"kind": "rtl", "hostport": "1.2.3.4:5555"}}}), encoding="utf-8")
            env = {"ES_REMOTE_DEVICES": str(reg)}
            with mock.patch.dict(os.environ, env, clear=False):
                buf = io.StringIO()
                with mock.patch("sys.stdout", buf):
                    rc = M.main(["devices", "--no-probe", "--json"])
                self.assertEqual(0, rc)
                data = json.loads(buf.getvalue())
                names = [d["name"] for d in data["devices"]]
                self.assertIn("s20", names)
                self.assertIn("myrtl", names)
                row = [d for d in data["devices"] if d["name"] == "myrtl"][0]
                self.assertEqual("rtl", row["kind"])
                self.assertEqual("skipped", row["api"])


class TestMainDeviceDispatch(unittest.TestCase):
    def test_serial_passthrough_ping_uses_session(self):
        # verify --device SERIAL works and reaches send_request with serial.
        with tempfile.TemporaryDirectory() as td:
            bin_dir = Path(td) / "bin"; bin_dir.mkdir()
            _make_fake_adb(bin_dir, {"devices": [["RFCNA0CM7LY","device"]], "connectable": ["RFCNA0CM7LY"]})
            key = Path(td) / "key.json"
            seed = bytes.fromhex("9d61b19deffd5a60ba844af492ec2cc44449c5697b326919703bac031cae7f60")
            pub = M.public_key_base64url(M.ed25519_public_from_seed(seed))
            key.write_text(json.dumps({"keyId":"k","label":"k","seedHex":seed.hex(),"publicKeyBase64Url":pub}))
            captured = {}
            def fake_send_request(**kwargs):
                captured.update(kwargs)
                return {"v":1,"requestId":"r","result":{"ok":True}}
            env = {"PATH": str(bin_dir) + os.pathsep + os.environ.get("PATH", ""), "ES_REMOTE_DEVICES": str(Path(td)/"none.json")}
            old = M.send_request
            try:
                M.send_request = fake_send_request
                with mock.patch.dict(os.environ, env, clear=False):
                    with mock.patch("sys.stdout", io.StringIO()):
                        rc = M.main(["--device", "RFCNA0CM7LY", "--key", str(key), "ping"])
            finally:
                M.send_request = old
            self.assertEqual(0, rc)
            self.assertEqual("RFCNA0CM7LY", captured.get("serial"))

    def test_force_device_requires_device(self):
        buf = io.StringIO()
        with mock.patch("sys.stderr", buf):
            rc = M.main(["--force-device", "ping"])
        self.assertEqual(2, rc)


class TestProbeApi(unittest.TestCase):
    """_probe_api: signed session.status classification (mocked transport)."""

    def _key(self, td):
        seed = bytes.fromhex("9d61b19deffd5a60ba844af492ec2cc44449c5697b326919703bac031cae7f60")
        pub = M.public_key_base64url(M.ed25519_public_from_seed(seed))
        key = {"keyId": "k", "label": "k", "seedHex": seed.hex(), "publicKeyBase64Url": pub}
        return key

    def _run_probe(self, fake_send, resolve_raises=None):
        sess = M.DeviceSession(name="emu5594", kind="emulator", host="127.0.0.1", port=9999)
        def fake_resolve(name, force=False, for_conformance=False, timeout=5):
            if resolve_raises is not None:
                raise resolve_raises
            return sess, {"kind": "emulator"}
        old_send, old_resolve, old_load = M.send_request, M.resolve_named_device, M.load_key
        try:
            M.send_request = fake_send
            M.resolve_named_device = fake_resolve
            M.load_key = lambda path: self._key(None)
            return M._probe_api("emu5594", {"kind": "emulator"}, timeout=5)
        finally:
            M.send_request, M.resolve_named_device, M.load_key = old_send, old_resolve, old_load

    def test_probe_ok(self):
        out = self._run_probe(lambda **kw: {"v": 1, "requestId": "r", "result": {"active": True}})
        self.assertEqual("ok", out)

    def test_probe_err_code(self):
        out = self._run_probe(lambda **kw: {"v": 1, "requestId": "r", "error": {"code": "AUTH_REFUSED", "message": "x"}})
        self.assertEqual("err:AUTH_REFUSED", out)

    def test_probe_claimed(self):
        out = self._run_probe(
            lambda **kw: {}, resolve_raises=M.DeviceClaimedError("emu5594", "device claimed: x")
        )
        self.assertEqual("claimed", out)

    def test_probe_no_key(self):
        old = M.load_key
        try:
            M.load_key = lambda path: (_ for _ in ()).throw(RuntimeError("missing"))
            self.assertEqual("no-key", M._probe_api("emu5594", {"kind": "emulator"}, timeout=5))
        finally:
            M.load_key = old


if __name__ == "__main__":
    unittest.main()
