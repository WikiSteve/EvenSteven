"""
Unit tests for action_equivalence.py (stdlib unittest, no device).

Covers:
- FakeApi/FakeAdb in-memory state machine where API and adb paths converge -> PASS (tap, text)
- Divergent fake (API tap is no-op due to simulated bug) -> FAIL detected with first_diff_path
- Volatile-key stripping (two seens differing only capturedAtMs/revision/durationSec -> equal)
- bounds forms x3
- node not found -> ERROR
- CLI adapter command construction (mock subprocess runner injected) — assert argv shapes
"""
from __future__ import annotations

import io
import json
import unittest
from typing import Any, Dict, List, Optional

import action_equivalence as ae


# ---------------------------------------------------------------------------
# Fake in-memory state machine
# ---------------------------------------------------------------------------

class FakeScreenState:
    """
    Tiny screen model:
      - a button "btn_toggle" toggles a label "lbl_status" between OFF/ON
      - a text field "txt_name" holds value
    Bounds are deterministic.
    """

    def __init__(self) -> None:
        self.status_on = False
        self.name_value = ""
        self.captured_counter = 0
        self.revision = 0

    def _bump(self) -> None:
        self.revision += 1

    def tap_at(self, x: int, y: int) -> None:
        # btn_toggle bounds: left=10,top=20,right=110,bottom=60 -> center (60,40)
        if 10 <= x <= 110 and 20 <= y <= 60:
            self.status_on = not self.status_on
            self._bump()
            return
        # txt_name bounds: left=10,top=100,right=310,bottom=150 -> center (160,125)
        if 10 <= x <= 310 and 100 <= y <= 150:
            # focus tap - no semantic state change except maybe revision in real UI;
            # keep simple: no-op
            return
        # taps elsewhere: no-op

    def input_text(self, text: str) -> None:
        # append/replace: simple model - set value
        self.name_value = text
        self._bump()

    def seen(self) -> Dict[str, Any]:
        self.captured_counter += 1
        # Volatile fields change every capture to prove normalization strips them.
        return {
            "v": 1,
            "revision": str(self.revision),
            "capturedAtMs": 1700000000000 + self.captured_counter * 1000,
            "timestampMs": 1700000000000 + self.captured_counter * 1000,
            "screen": "home",
            "dialogStack": [],
            "nodes": [
                {
                    "ref": "btn_toggle",
                    "role": "Button",
                    "text": "Toggle",
                    "enabled": True,
                    "bounds": {"left": 10, "top": 20, "right": 110, "bottom": 60},
                },
                {
                    "ref": "lbl_status",
                    "role": "Text",
                    "text": "ON" if self.status_on else "OFF",
                    "enabled": True,
                    "bounds": {"left": 10, "top": 70, "right": 110, "bottom": 90},
                },
                {
                    "ref": "txt_name",
                    "role": "TextField",
                    "text": self.name_value,
                    "value": self.name_value,
                    "enabled": True,
                    "bounds": {"left": 10, "top": 100, "right": 310, "bottom": 150},
                },
            ],
            "call": {"durationSec": self.captured_counter * 5},  # volatile by name
            "accounts": [],
        }

    def screenshot(self) -> bytes:
        # Deterministic "PNG-like" bytes depending on state.
        payload = f"PNG-FAKE|status={'ON' if self.status_on else 'OFF'}|name={self.name_value}".encode("utf-8")
        return payload


class FakeApi:
    """API transport backed by a FakeScreenState. Can be configured to diverge."""

    def __init__(self, state: FakeScreenState, *, diverge_tap: bool = False, diverge_ref: Optional[str] = None):
        self.state = state
        self.diverge_tap = diverge_tap
        self.diverge_ref = diverge_ref  # if set, only diverge for this ref
        self.act_calls: List[Dict[str, Any]] = []

    def seen(self, serial: str) -> dict:
        return self.state.seen()

    def act(self, serial: str, kind: str, ref: str, value: Any = None) -> dict:
        self.act_calls.append({"serial": serial, "kind": kind, "ref": ref, "value": value})
        # Simulated bug: API tap is a no-op (does not mutate state)
        if self.diverge_tap and kind in ("tap", "long_press"):
            if self.diverge_ref is None or self.diverge_ref == ref:
                # no-op bug
                return {
                    "v": 1,
                    "requestId": "req-fake-1",
                    "result": {"ok": True, "revision": str(self.state.revision), "ref": ref},
                }
        # Normal behavior: apply semantic effect
        if kind in ("tap", "long_press"):
            # resolve center from current seen
            node = ae.find_node(self.state.seen(), ref)
            if node is None:
                return {"v": 1, "requestId": "req-fake-err", "error": {"code": "REF_NOT_FOUND", "message": "not found"}}
            x, y = ae.node_center(node["bounds"])
            self.state.tap_at(x, y)
        elif kind in ("text", "text_input"):
            # focus tap if node exists
            node = ae.find_node(self.state.seen(), ref)
            if node is None:
                return {"v": 1, "requestId": "req-fake-err", "error": {"code": "REF_NOT_FOUND", "message": "not found"}}
            x, y = ae.node_center(node["bounds"])
            self.state.tap_at(x, y)
            self.state.input_text("" if value is None else str(value))
        elif kind == "key":
            # minimal: treat as no-op success
            pass
        elif kind == "dtmf":
            pass
        else:
            return {"v": 1, "requestId": "req-fake-err", "error": {"code": "UNSUPPORTED_ACTION", "message": kind}}
        return {"v": 1, "requestId": "req-fake-ok", "result": {"ok": True, "revision": str(self.state.revision), "ref": ref}}


class FakeAdb:
    """ADB transport backed by a FakeScreenState (real-finger equivalent path)."""

    def __init__(self, state: FakeScreenState):
        self.state = state
        self.taps: List[tuple] = []
        self.texts: List[str] = []

    def tap(self, serial: str, x: int, y: int) -> None:
        self.taps.append((serial, x, y))
        self.state.tap_at(int(x), int(y))

    def input_text(self, serial: str, text: str) -> None:
        self.texts.append(text)
        self.state.input_text(text)

    def screencap(self, serial: str) -> bytes:
        return self.state.screenshot()

    def dump_ui(self, serial: str) -> str:
        return "<hierarchy/>"


class TestNormalizeSeen(unittest.TestCase):
    def test_strips_volatile_keys_and_duration(self):
        a = {
            "v": 1,
            "revision": "10",
            "capturedAtMs": 100,
            "timestampMs": 200,
            "tsMs": 300,
            "takenAtMs": 400,
            "exportedAtMs": 500,
            "latencyMs": 12,
            "screen": "home",
            "call": {"durationSec": 55, "state": "active"},
            "nodes": [{"ref": "x", "text": "hi", "latencyMs": 9, "innerDurationMs": 999}],
        }
        b = {
            "v": 1,
            "revision": "999",
            "capturedAtMs": 999999,
            "timestampMs": 888888,
            "tsMs": 777777,
            "takenAtMs": 666666,
            "exportedAtMs": 555555,
            "latencyMs": 9999,
            "screen": "home",
            "call": {"durationSec": 1, "state": "active"},
            "nodes": [{"ref": "x", "text": "hi", "latencyMs": 1, "innerDurationMs": 1}],
        }
        self.assertEqual(ae.normalize_seen(a), ae.normalize_seen(b))

    def test_preserves_semantic_difference(self):
        a = {"screen": "home", "nodes": [{"ref": "x", "text": "OFF"}]}
        b = {"screen": "home", "nodes": [{"ref": "x", "text": "ON"}]}
        self.assertNotEqual(ae.normalize_seen(a), ae.normalize_seen(b))
        self.assertEqual(ae.first_diff_path(ae.normalize_seen(a), ae.normalize_seen(b)), "$.nodes[0].text")

    def test_sorts_keys(self):
        a = {"b": 1, "a": 2}
        n = ae.normalize_seen(a)
        self.assertEqual(list(n.keys()), ["a", "b"])

    def test_preserves_node_list_order(self):
        a = {"nodes": [{"ref": "b"}, {"ref": "a"}]}
        b = {"nodes": [{"ref": "a"}, {"ref": "b"}]}
        self.assertNotEqual(ae.normalize_seen(a), ae.normalize_seen(b))


class TestNodeCenter(unittest.TestCase):
    def test_bounds_left_top_right_bottom(self):
        self.assertEqual(ae.node_center({"left": 10, "top": 20, "right": 110, "bottom": 60}), (60, 40))

    def test_bounds_xy_width_height(self):
        self.assertEqual(ae.node_center({"x": 10, "y": 20, "width": 100, "height": 40}), (60, 40))

    def test_bounds_list_ltrb(self):
        self.assertEqual(ae.node_center([10, 20, 110, 60]), (60, 40))

    def test_bounds_invalid_raises(self):
        with self.assertRaises(ValueError):
            ae.node_center({"foo": 1})
        with self.assertRaises(ValueError):
            ae.node_center([1, 2, 3])


class TestFindNode(unittest.TestCase):
    def test_find_in_flat_wire_nodes(self):
        seen = {"v": 1, "nodes": [{"ref": "a", "text": "A"}, {"ref": "b", "text": "B"}]}
        n = ae.find_node(seen, "b")
        self.assertIsNotNone(n)
        self.assertEqual(n["text"], "B")

    def test_find_in_dto_nested_tree(self):
        seen = {
            "nodeId": "root",
            "children": [
                {"testTag": "panel", "children": [{"testTag": "btn_ok", "text": "OK"}]}
            ],
        }
        n = ae.find_node(seen, "btn_ok")
        self.assertIsNotNone(n)
        self.assertEqual(n["text"], "OK")

    def test_not_found_returns_none(self):
        seen = {"nodes": [{"ref": "a"}]}
        self.assertIsNone(ae.find_node(seen, "zzz"))


class TestRunEquivalence(unittest.TestCase):
    def _make(self, diverge_tap: bool = False):
        state = FakeScreenState()
        api = FakeApi(state, diverge_tap=diverge_tap)
        adb = FakeAdb(state)
        def reset():
            # reset to known baseline
            state.status_on = False
            state.name_value = ""
            state._bump()
        return state, api, adb, reset

    def test_tap_converges_pass(self):
        state, api, adb, reset = self._make(diverge_tap=False)
        report = ae.run_equivalence(
            api, adb, serial="SER1",
            actions=[{"ref": "btn_toggle", "verb": "tap"}],
            reset=reset,
        )
        self.assertEqual(report["passed"], 1)
        self.assertEqual(report["failed"], 0)
        r = report["results"][0]
        self.assertEqual(r["verdict"], "PASS")
        self.assertTrue(r["json_equal"])
        self.assertTrue(r["screenshot"]["equal"])
        # the real path actually tapped the computed center
        self.assertIn(( "SER1", 60, 40), adb.taps)

    def test_text_converges_pass(self):
        state, api, adb, reset = self._make(diverge_tap=False)
        report = ae.run_equivalence(
            api, adb, serial="SER1",
            actions=[{"ref": "txt_name", "verb": "text", "value": "hello"}],
            reset=reset,
        )
        self.assertEqual(report["passed"], 1)
        r = report["results"][0]
        self.assertEqual(r["verdict"], "PASS")
        self.assertTrue(r["json_equal"])
        # real path: focus tap on field center then input text
        self.assertIn(("SER1", 160, 125), adb.taps)
        self.assertIn("hello", adb.texts)

    def test_divergent_api_tap_detected_as_fail(self):
        # API tap is a no-op (simulated bug) but real adb tap works -> seen differs
        state, api, adb, reset = self._make(diverge_tap=True)
        report = ae.run_equivalence(
            api, adb, serial="SER1",
            actions=[{"ref": "btn_toggle", "verb": "tap"}],
            reset=reset,
        )
        self.assertEqual(report["failed"], 1)
        self.assertEqual(report["passed"], 0)
        r = report["results"][0]
        self.assertEqual(r["verdict"], "FAIL")
        self.assertFalse(r["json_equal"])
        # The label text differs: API path left it OFF (bug), real path toggled to ON
        self.assertIsNotNone(r["first_diff_path"])
        # diff should point somewhere under nodes / lbl_status text
        self.assertIn("text", r["first_diff_path"])
        # screenshot should also differ (state differs)
        self.assertFalse(r["screenshot"]["equal"])

    def test_node_not_found_is_error(self):
        state, api, adb, reset = self._make(diverge_tap=False)
        report = ae.run_equivalence(
            api, adb, serial="SER1",
            actions=[{"ref": "no_such_ref", "verb": "tap"}],
            reset=reset,
        )
        self.assertEqual(report["failed"], 1)
        r = report["results"][0]
        self.assertEqual(r["verdict"], "ERROR")
        self.assertEqual(r["api_error"]["code"], "REF_NOT_FOUND_LOCALLY")

    def test_api_error_envelope_recorded_not_crash(self):
        state = FakeScreenState()
        # API that returns error for act
        class ErrApi:
            def seen(self, serial):
                return state.seen()
            def act(self, serial, kind, ref, value=None):
                return {"v": 1, "requestId": "r1", "error": {"code": "NOT_VISIBLE", "message": "gone"}}
        adb = FakeAdb(state)
        report = ae.run_equivalence(
            ErrApi(), adb, "SER1",
            actions=[{"ref": "btn_toggle", "verb": "tap"}],
            reset=lambda: None,
        )
        self.assertEqual(report["failed"], 1)
        r = report["results"][0]
        self.assertEqual(r["verdict"], "ERROR")
        self.assertEqual(r["api_error_code"], "NOT_VISIBLE")
        # harness did not crash; report is well-formed
        self.assertEqual(report["total"], 1)


class TestCliAdapter(unittest.TestCase):
    def test_seen_argv_and_parsing_bare(self):
        calls = []
        def fake_runner(argv, **kwargs):
            calls.append(list(argv))
            class P:
                returncode = 0
                stdout = json.dumps({"v": 1, "nodes": [{"ref": "x"}], "screen": "home", "dialogStack": [], "call": {}, "accounts": []})
                stderr = ""
            return P()
        cli = ae.CliApiTransport(cli_path="/bin/es-remote", runner=fake_runner)
        out = cli.seen("ABC123")
        self.assertEqual(calls[0], ["/bin/es-remote", "--serial", "ABC123", "seen"])
        self.assertEqual(out["screen"], "home")

    def test_seen_argv_parses_envelope_result(self):
        def fake_runner(argv, **kwargs):
            class P:
                returncode = 0
                stdout = json.dumps({"v": 1, "requestId": "r1", "result": {"v": 1, "nodes": [], "screen": "s", "dialogStack": [], "call": {}, "accounts": []}})
                stderr = ""
            return P()
        cli = ae.CliApiTransport(cli_path="es-remote", runner=fake_runner)
        out = cli.seen("S1")
        self.assertIn("nodes", out)
        self.assertEqual(out["screen"], "s")

    def test_act_argv_with_value(self):
        calls = []
        def fake_runner(argv, **kwargs):
            calls.append(list(argv))
            class P:
                returncode = 0
                stdout = json.dumps({"v": 1, "requestId": "r2", "result": {"ok": True, "revision": "2"}})
                stderr = ""
            return P()
        cli = ae.CliApiTransport(cli_path="scripts/es-remote", runner=fake_runner)
        resp = cli.act("SER9", "text", "txt_name", "hello")
        self.assertEqual(calls[0], ["scripts/es-remote", "--serial", "SER9", "act", "txt_name", "text", "hello"])
        self.assertTrue(resp["result"]["ok"])

    def test_act_argv_without_value(self):
        calls = []
        def fake_runner(argv, **kwargs):
            calls.append(list(argv))
            class P:
                returncode = 0
                stdout = json.dumps({"v": 1, "requestId": "r3", "result": {"ok": True, "revision": "3"}})
                stderr = ""
            return P()
        cli = ae.CliApiTransport(cli_path="es-remote", runner=fake_runner)
        cli.act("S", "tap", "btn_ok", None)
        self.assertEqual(calls[0], ["es-remote", "--serial", "S", "act", "btn_ok", "tap"])

    def test_cli_act_error_envelope_passed_through(self):
        def fake_runner(argv, **kwargs):
            class P:
                returncode = 2
                stdout = json.dumps({"v": 1, "requestId": "r4", "error": {"code": "REF_NOT_FOUND", "message": "nope"}})
                stderr = "warn"
            return P()
        cli = ae.CliApiTransport(runner=fake_runner)
        resp = cli.act("S", "tap", "missing", None)
        self.assertIn("error", resp)
        self.assertEqual(resp["error"]["code"], "REF_NOT_FOUND")


class TestScreenshotEquivalence(unittest.TestCase):
    def test_identical_bytes(self):
        ok, info = ae.screenshot_equivalent(b"abc", b"abc")
        self.assertTrue(ok)
        self.assertEqual(info["method"], "sha256")
        self.assertTrue(info["equal"])

    def test_different_bytes(self):
        ok, info = ae.screenshot_equivalent(b"abc", b"abd")
        self.assertFalse(ok)
        self.assertNotEqual(info["api_sha256"], info["real_sha256"])


class TestSubprocessAdbArgvBuilders(unittest.TestCase):
    def test_tap_argv(self):
        adb = ae.SubprocessAdbTransport(adb="/usr/bin/adb")
        self.assertEqual(
            adb.build_tap_argv("S1", 12, 34),
            ["/usr/bin/adb", "-s", "S1", "shell", "input", "tap", "12", "34"],
        )

    def test_screencap_argv(self):
        adb = ae.SubprocessAdbTransport()
        self.assertEqual(
            adb.build_screencap_argv("S2"),
            ["adb", "-s", "S2", "exec-out", "screencap", "-p"],
        )

    def test_text_argv_escapes(self):
        # ccpump c7 defect: AOSP input-text has NO %25 decoding — only %s
        # means space, a literal % types as %. (%25 would type "%25".)
        adb = ae.SubprocessAdbTransport()
        argv = adb.build_text_argv("S3", "hi there%")
        self.assertEqual(argv[:6], ["adb", "-s", "S3", "shell", "input", "text"])
        self.assertEqual(argv[6], "hi%sthere%")

    def test_text_segments_roundtrip_through_aosp_model(self):
        def aosp_decode_segment(seg: str) -> str:
            out = []
            i = 0
            while i < len(seg):
                if seg[i] == "%" and i + 1 < len(seg) and seg[i + 1] == "s":
                    out.append(" ")
                    i += 2
                else:
                    out.append(seg[i])
                    i += 1
            return "".join(out)

        adb = ae.SubprocessAdbTransport()
        for text in [
            "hi there%", "100%", "50%sale", "a b", "%", "%s", "%%s",
            "%s%", "100% done", "%s sale %s", "9025550100", "",
        ]:
            argvs = adb.build_text_argvs("S3", text)
            decoded = "".join(
                aosp_decode_segment(a[6]) for a in argvs
            )
            self.assertEqual(decoded, text, f"segments for {text!r}: {argvs}")
        # Literal %s must split into two invocations.
        self.assertEqual(len(adb.build_text_argvs("S3", "50%sale")), 2)
        with self.assertRaises(ValueError):
            adb.build_text_argv("S3", "50%sale")


if __name__ == "__main__":
    unittest.main()
