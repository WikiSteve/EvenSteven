#!/usr/bin/env python3
"""Tests for scripts/remote_api_schema.py (stdlib only).

Run from the repo root:

    python3 -m unittest scripts.test_remote_api_schema

The validator is checked against docs/remote-api/api-schema.json (PR #502,
branch docs/issue489-ui-catalog). The schema is NOT part of this patch
(the lead places it in the tree), so the tests locate it via:

  1. $REMOTE_API_SCHEMA (absolute/relative path), if set, or
  2. <repo root>/docs/remote-api/api-schema.json

All fixtures are constructed by hand from the schema definition; no
fixture is loaded from the Kotlin DTO or from any wire-level decoder.
"""

import copy
import json
import os
import sys
import unittest
from pathlib import Path

try:  # from repo root (namespace package)
    from scripts.remote_api_schema import SchemaValidator, load_schema
except ImportError:  # from within scripts/
    from remote_api_schema import SchemaValidator, load_schema


HERE = Path(__file__).resolve().parent
REPO_ROOT = HERE.parent


def _schema_path():
    env = os.environ.get("REMOTE_API_SCHEMA")
    if env:
        return Path(env)
    return REPO_ROOT / "docs" / "remote-api" / "api-schema.json"


SCHEMA_PATH = _schema_path()

# Valid v4-style UUID strings used across fixtures.
UUID = "12345678-1234-5678-9abc-def012345678"
UUID_2 = "11111111-1111-4111-8111-111111111111"
UUID_3 = "a1b2c3d4-e5f6-4789-a1b2-c3d4e5f6a7b8"
UUID_4 = "00000000-0000-4000-8000-000000000000"
UUID_5 = "ffffffff-ffff-4fff-8fff-ffffffffffff"
UUIDS = [UUID, UUID_2, UUID_3, UUID_4, UUID_5]

ERROR_CODES = [
    "AUTH_REFUSED", "REPLAY_REFUSED", "STALE_TIMESTAMP",
    "IDEMPOTENCY_CONFLICT", "REF_NOT_FOUND", "NOT_VISIBLE",
    "NOT_ENABLED", "EMERGENCY_NUMBER_BLOCKED", "INVALID_PAYLOAD",
    "UNSUPPORTED_ACTION", "SESSION_IDLE_CLOSED", "INTERNAL",
]


def valid_result_response():
    """A valid wireResponse whose `result` carries an actionResult payload."""
    return {
        "v": 1,
        "requestId": UUID,
        "result": {"ok": True, "revision": "rev-1"},
    }


def valid_error_response(code="INTERNAL"):
    """A valid wireResponse carrying an errorBody with the given code."""
    return {
        "v": 1,
        "requestId": UUID,
        "error": {"code": code, "message": "something went wrong"},
    }


def valid_session_status():
    return {
        "active": True,
        "controllerLabel": "ADB (loopback)",
        "transport": "loopback",
        "idleTimeoutSec": 60,
    }


def valid_action_result():
    return {"ok": True, "revision": "rev-1", "ref": "node-1", "emergencyBlocked": False}


def valid_seen_tree():
    """Minimal valid seenTree (per schema: v/revision/screen/dialogStack/
    nodes/call/accounts; no optional fields)."""
    return {
        "v": 1,
        "revision": "rev-1",
        "screen": "main",
        "dialogStack": [],
        "nodes": [
            {"ref": "node-1", "role": "Button", "text": "OK", "enabled": True}
        ],
        "call": {"state": "idle"},
        "accounts": [
            {"id": "acc-1", "label": "Home", "engine": "baresip",
             "registration": "registered"}
        ],
    }


def dto_shaped_seen_tree():
    """A seenTree carrying SeenScreenJsonModel DTO field names.

    Field names come from the canonical Kotlin DTO (feature-api
    SeenScreenJsonModel), which uses schemaVersion/activityName/root and
    has NO v/revision/screen/dialogStack/nodes/call/accounts members.
    This is expected to FAIL schema validation: it documents the
    DTO-vs-schema gap for the lead / rc-actions teammate.
    """
    return {
        "schemaVersion": 1,
        "capturedAtMs": 1730000000000,
        "activityName": ".MainActivity",
        "activeTab": "home",
        "openDialogs": ["dlg-1"],
        "remoteControlActive": True,
        "callState": {
            "activeCallCount": 1,
            "state": "active",
            "transport": "sip",
            "peerLabel": "+15551234567",
            "muted": False,
            "speaker": False,
            "held": False,
        },
        "accounts": [
            {"id": "acc-1", "label": "Home",
             "registrationState": "registered", "transport": "sip"}
        ],
        "root": {
            "nodeId": "n1",
            "testTag": "btn_ok",
            "role": "Button",
            "text": "OK",
            "contentDescription": None,
            "value": None,
            "stateDescription": None,
            "focused": True,
            "enabled": True,
            "clickable": True,
            "editable": False,
            "checked": None,
            "selected": None,
            "bounds": {"left": 0, "top": 0, "right": 100, "bottom": 50},
            "children": [],
        },
    }


class SchemaLoadTests(unittest.TestCase):
    """The real schema loads and stays warning-free."""

    @classmethod
    def setUpClass(cls):
        if not SCHEMA_PATH.is_file():
            raise unittest.SkipTest(
                "schema not found at %s (set $REMOTE_API_SCHEMA or place "
                "docs/remote-api/api-schema.json)" % SCHEMA_PATH
            )
        cls.schema = load_schema(str(SCHEMA_PATH))
        cls.validator = SchemaValidator(cls.schema)

    def test_schema_has_expected_definitions(self):
        for name in ("wireRequest", "wireResponse", "errorBody", "actionName",
                     "seenGetPayload", "actionPayload", "actionResult",
                     "seenNode", "seenTree", "telemetryExtension",
                     "sessionStatus", "uiCatalog"):
            self.assertIn(name, self.schema["definitions"])

    def test_warnings_empty_for_real_schema(self):
        # Validate every definition's happy path; warnings must stay empty.
        for name in self.schema["definitions"]:
            self.validator.validate({}, name)  # {} fails checks but warns nothing
        self.assertEqual(self.validator.warnings, [])


class WireResponsePositiveTests(unittest.TestCase):
    def test_valid_wire_response_result(self):
        v = SchemaValidator(load_schema(str(SCHEMA_PATH)))
        self.assertEqual(v.validate(valid_result_response(), "wireResponse"), [])

    def test_valid_wire_response_error_every_code(self):
        v = SchemaValidator(load_schema(str(SCHEMA_PATH)))
        for i, code in enumerate(ERROR_CODES):
            doc = valid_error_response(code)
            doc["requestId"] = UUIDS[i % len(UUIDS)]
            self.assertEqual(
                v.validate(doc, "wireResponse"),
                [],
                "wireResponse with code %s must be valid" % code,
            )

    def test_valid_wire_response_error_with_retryable(self):
        v = SchemaValidator(load_schema(str(SCHEMA_PATH)))
        doc = valid_error_response("AUTH_REFUSED")
        doc["error"]["retryable"] = True
        self.assertEqual(v.validate(doc, "wireResponse"), [])


class WireResponseNegativeTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        if not SCHEMA_PATH.is_file():
            raise unittest.SkipTest("schema not found at %s" % SCHEMA_PATH)
        cls.validator = SchemaValidator(load_schema(str(SCHEMA_PATH)))

    def _errors(self, doc):
        return self.validator.validate(doc, "wireResponse")

    def test_missing_required_v(self):
        doc = valid_result_response()
        del doc["v"]
        errors = self._errors(doc)
        self.assertTrue(any("v" in e and "required" in e for e in errors))

    def test_missing_required_request_id(self):
        doc = valid_result_response()
        del doc["requestId"]
        errors = self._errors(doc)
        self.assertTrue(any("requestId" in e and "required" in e for e in errors))

    def test_additional_properties_false_violation(self):
        doc = valid_result_response()
        doc["bogus"] = "surprise"
        errors = self._errors(doc)
        self.assertTrue(any("additional property" in e and "'bogus'" in e for e in errors))

    def test_bad_enum_code(self):
        doc = valid_error_response()
        doc["error"]["code"] = "NOT_AN_ERROR_CODE"
        errors = self._errors(doc)
        self.assertTrue(any("must be one of" in e for e in errors))

    def test_v_must_equal_one(self):
        doc = valid_result_response()
        doc["v"] = 2
        errors = self._errors(doc)
        self.assertTrue(any("must equal const 1" in e for e in errors))

    def test_v_must_equal_one_type_coercion_rejected(self):
        doc = valid_result_response()
        doc["v"] = "1"  # string, not number
        errors = self._errors(doc)
        self.assertTrue(any("must equal const 1" in e for e in errors))

    def test_any_of_neither_result_nor_error(self):
        doc = {"v": 1, "requestId": UUID}
        errors = self._errors(doc)
        self.assertTrue(any("anyOf" in e for e in errors))

    def test_mutations_all_fail(self):
        """~10 mutations of a valid wireResponse; each must fail."""
        result_mutations = [
            ("v=2", lambda d: d.update({"v": 2})),
            ("v='1' (type coercion rejected)", lambda d: d.update({"v": "1"})),
            ("requestId missing", lambda d: d.pop("requestId")),
            ("requestId=not-a-uuid", lambda d: d.update({"requestId": "not-a-uuid"})),
            ("extra top-level key", lambda d: d.update({"bogus": 1})),
            ("result removed, error absent (anyOf)", lambda d: d.pop("result")),
        ]
        error_mutations = [
            ("bad error code",
             lambda d: d.update({"error": {"code": "BOGUS", "message": "m"}})),
            ("error missing message (required)",
             lambda d: d.update({"error": {"code": "INTERNAL"}})),
            ("error retryable wrong type",
             lambda d: d.update({"error": {"code": "INTERNAL", "message": "m",
                                           "retryable": "yes"}})),
            ("error extra key (additionalProperties)",
             lambda d: d.update({"error": {"code": "INTERNAL", "message": "m",
                                           "surprise": 1}})),
        ]
        for name, mutate in result_mutations:
            doc = copy.deepcopy(valid_result_response())
            mutate(doc)
            errors = self._errors(doc)
            self.assertTrue(errors, "result mutation %s must fail validation" % name)
        for name, mutate in error_mutations:
            doc = copy.deepcopy(valid_error_response())
            mutate(doc)
            errors = self._errors(doc)
            self.assertTrue(errors, "error mutation %s must fail validation" % name)

    def test_valid_wire_response_result_result_and_error_both(self):
        # both result and error present: anyOf branch 1 and 2 both pass.
        doc = valid_result_response()
        doc["error"] = {"code": "INTERNAL", "message": "m"}
        self.assertEqual(self._errors(doc), [])


class SessionStatusTests(unittest.TestCase):
    def test_valid_session_status(self):
        v = SchemaValidator(load_schema(str(SCHEMA_PATH)))
        self.assertEqual(v.validate(valid_session_status(), "sessionStatus"), [])

    def test_minimal_session_status_valid(self):
        v = SchemaValidator(load_schema(str(SCHEMA_PATH)))
        self.assertEqual(v.validate({"active": True}, "sessionStatus"), [])

    def test_missing_active_fails(self):
        v = SchemaValidator(load_schema(str(SCHEMA_PATH)))
        errors = v.validate({"controllerLabel": "x"}, "sessionStatus")
        self.assertTrue(any("active" in e and "required" in e for e in errors))

    def test_bad_transport_enum_fails(self):
        v = SchemaValidator(load_schema(str(SCHEMA_PATH)))
        doc = valid_session_status()
        doc["transport"] = "carrier-pigeon"
        errors = v.validate(doc, "sessionStatus")
        self.assertTrue(any("must be one of" in e for e in errors))


class ActionResultTests(unittest.TestCase):
    def test_valid_action_result(self):
        v = SchemaValidator(load_schema(str(SCHEMA_PATH)))
        self.assertEqual(v.validate(valid_action_result(), "actionResult"), [])

    def test_minimal_action_result_valid(self):
        v = SchemaValidator(load_schema(str(SCHEMA_PATH)))
        self.assertEqual(
            v.validate({"ok": True, "revision": "rev-1"}, "actionResult"), [])

    def test_bad_ok_const_fails(self):
        v = SchemaValidator(load_schema(str(SCHEMA_PATH)))
        doc = valid_action_result()
        doc["ok"] = False
        errors = v.validate(doc, "actionResult")
        self.assertTrue(any("must equal const true" in e for e in errors))

    def test_bad_emergency_blocked_const_fails(self):
        v = SchemaValidator(load_schema(str(SCHEMA_PATH)))
        doc = valid_action_result()
        doc["emergencyBlocked"] = True
        errors = v.validate(doc, "actionResult")
        self.assertTrue(any("must equal const false" in e for e in errors))


class SeenNodeTests(unittest.TestCase):
    def test_seen_node_missing_role_fails(self):
        v = SchemaValidator(load_schema(str(SCHEMA_PATH)))
        errors = v.validate({"ref": "node-1"}, "seenNode")
        self.assertTrue(any("role" in e and "required" in e for e in errors))

    def test_seen_node_minimal_valid(self):
        v = SchemaValidator(load_schema(str(SCHEMA_PATH)))
        self.assertEqual(
            v.validate({"ref": "node-1", "role": "Button"}, "seenNode"), [])


class SeenTreeTests(unittest.TestCase):
    def test_minimal_valid_seen_tree(self):
        v = SchemaValidator(load_schema(str(SCHEMA_PATH)))
        self.assertEqual(v.validate(valid_seen_tree(), "seenTree"), [])

    def test_dialog_stack_item_non_string_fails(self):
        v = SchemaValidator(load_schema(str(SCHEMA_PATH)))
        doc = valid_seen_tree()
        doc["dialogStack"] = ["dlg-1", 42]
        errors = v.validate(doc, "seenTree")
        self.assertTrue(any("/dialogStack/1" in e for e in errors))

    def test_account_registration_enum_fails(self):
        v = SchemaValidator(load_schema(str(SCHEMA_PATH)))
        doc = valid_seen_tree()
        doc["accounts"][0]["registration"] = "not-a-state"
        errors = v.validate(doc, "seenTree")
        self.assertTrue(any("must be one of" in e for e in errors))

    def test_dto_shaped_seen_tree_fails(self):
        """SeenScreenJsonModel DTO field names vs schema: must FAIL."""
        v = SchemaValidator(load_schema(str(SCHEMA_PATH)))
        errors = v.validate(dto_shaped_seen_tree(), "seenTree")
        self.assertTrue(
            errors,
            "DTO-shaped seenTree must not validate against the schema",
        )
        self.assertTrue(
            any("v" in e and "required" in e for e in errors),
            "DTO-shaped seenTree must miss 'v' (and other schema members)",
        )


class CliSmokeTests(unittest.TestCase):
    def test_cli_exits_zero_on_valid_doc(self):
        import subprocess
        import tempfile
        with tempfile.NamedTemporaryFile("w", suffix=".json", delete=False) as fh:
            json.dump(valid_result_response(), fh)
            tmp = fh.name
        try:
            out = subprocess.run(
                [sys.executable, str(HERE / "remote_api_schema.py"),
                 str(SCHEMA_PATH), "wireResponse", tmp],
                capture_output=True, text=True,
            )
            self.assertEqual(out.returncode, 0, out.stdout + out.stderr)
            self.assertIn("OK", out.stdout)
        finally:
            os.unlink(tmp)

    def test_cli_exits_one_on_invalid_doc(self):
        import subprocess
        import tempfile
        doc = valid_result_response()
        doc["v"] = 2
        with tempfile.NamedTemporaryFile("w", suffix=".json", delete=False) as fh:
            json.dump(doc, fh)
            tmp = fh.name
        try:
            out = subprocess.run(
                [sys.executable, str(HERE / "remote_api_schema.py"),
                 str(SCHEMA_PATH), "wireResponse", tmp],
                capture_output=True, text=True,
            )
            self.assertEqual(out.returncode, 1, out.stdout + out.stderr)
            self.assertIn("FAIL", out.stdout)
        finally:
            os.unlink(tmp)


if __name__ == "__main__":
    unittest.main()
