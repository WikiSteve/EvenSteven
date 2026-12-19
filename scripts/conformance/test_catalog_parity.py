#!/usr/bin/env python3
"""Unit tests for catalog_parity.py (#489 conformance test 2).

Run from this folder with:

    python3 -m unittest -v

Stdlib only; uses the attached ui-catalog-full.json.
"""

from __future__ import annotations

import json
import subprocess
import sys
import tempfile
import unittest
from collections import Counter
from pathlib import Path

import catalog_parity as cp

BASE_DIR = Path(__file__).resolve().parent


def _resolve_catalog() -> Path:
    # In-repo: docs/remote-api/ui-catalog.json (from #502) when present;
    # otherwise the hermetic mini fixture filtered from the real catalog.
    import os

    env = os.environ.get("ES_UI_CATALOG")
    if env:
        return Path(env)
    for candidate in (
        BASE_DIR.parent.parent / "docs" / "remote-api" / "ui-catalog.json",
        BASE_DIR / "ui-catalog-full.json",
        BASE_DIR / "fixtures" / "mini_catalog.json",
    ):
        if candidate.exists():
            return candidate
    return BASE_DIR / "fixtures" / "mini_catalog.json"


CATALOG_PATH = _resolve_catalog()
DTO_FIXTURE = BASE_DIR / "fixtures" / "seen_dto_v2.json"
WIRE_FIXTURE = BASE_DIR / "fixtures" / "seen_wire_seen_tree.json"
SCRIPT = BASE_DIR / "catalog_parity.py"

BASE_EXPECTED = {"dialpad_number_textfield", "dialpad_key_1", "dialpad_key_9"}


def load_json(path: Path):
    return json.loads(path.read_text(encoding="utf-8"))


def run_cli(*args: str) -> subprocess.CompletedProcess:
    return subprocess.run(
        [sys.executable, str(SCRIPT), *args],
        capture_output=True,
        text=True,
        cwd=BASE_DIR,
        check=False,
    )


class CatalogLoadTests(unittest.TestCase):
    def test_attached_catalog_is_valid(self):
        index = cp.load_catalog(CATALOG_PATH)
        self.assertEqual(len(index.entries), load_json(CATALOG_PATH)["entryCount"])
        self.assertEqual(index.duplicate_ids, [])
        self.assertEqual(index.invalid_ids, [])
        self.assertEqual(index.missing_id_entries, 0)
        # Full entry payload is preserved, not just the id.
        self.assertEqual(index.entries["dialpad_key_1"]["area"], "dialer-shell")
        self.assertIn("codePath", index.entries["dialpad_key_1"])

    def test_violations_reported_without_crashing(self):
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "catalog.json"
            path.write_text(
                json.dumps(
                    [
                        {"id": "good_id"},
                        {"id": "good_id", "second": True},
                        {"id": "BadId"},
                        {"id": "1starts_with_digit"},
                        {"no_id": True},
                    ]
                ),
                encoding="utf-8",
            )
            index = cp.load_catalog(path)

        self.assertEqual(
            set(index.entries), {"good_id", "BadId", "1starts_with_digit"}
        )
        self.assertEqual(index.duplicate_ids, ["good_id"])
        self.assertEqual(index.invalid_ids, ["1starts_with_digit", "BadId"])
        self.assertEqual(index.missing_id_entries, 1)
        # First occurrence wins for duplicate ids.
        self.assertEqual(index.entries["good_id"], {"id": "good_id"})

    def test_accepts_plain_id_to_entry_mapping(self):
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "catalog.json"
            path.write_text(
                json.dumps(
                    {
                        "alpha": {"kind": "button"},
                        "beta": {"id": "beta", "kind": "tab"},
                    }
                ),
                encoding="utf-8",
            )
            index = cp.load_catalog(path)

        self.assertEqual(set(index.entries), {"alpha", "beta"})
        self.assertEqual(index.entries["alpha"]["id"], "alpha")
        self.assertEqual(index.invalid_ids, [])

    def test_summary_reports_entry_count(self):
        index = cp.load_catalog(CATALOG_PATH)
        summary = index.summary()
        self.assertEqual(summary["entries"], len(index.entries))
        self.assertEqual(summary["duplicate_ids"], [])


class ExtractSeenIdsTests(unittest.TestCase):
    def test_dto_v2_fixture(self):
        seen = cp.extract_seen_ids(load_json(DTO_FIXTURE))
        counts = Counter(ident for ident, _context in seen)
        self.assertEqual(
            counts,
            {
                "dialpad_number_textfield": 1,
                "dialpad_key_1": 1,
                "dialpad_key_9": 2,
                "dialpad_backspace": 1,
                "totally_unknown_tag": 1,
            },
        )
        self.assertEqual(
            [ref for ref, _context in seen.untagged],
            ["root[0]", "button[3]", "container[1]"],
        )

    def test_wire_seen_tree_fixture_is_equivalent(self):
        dto = cp.extract_seen_ids(load_json(DTO_FIXTURE))
        wire = cp.extract_seen_ids(load_json(WIRE_FIXTURE))
        self.assertEqual(
            Counter(ident for ident, _ in dto),
            Counter(ident for ident, _ in wire),
        )
        self.assertEqual(
            [ref for ref, _ in dto.untagged],
            [ref for ref, _ in wire.untagged],
        )

    def test_testtag_wins_over_nodeid(self):
        seen = cp.extract_seen_ids(
            {"root": {"nodeId": "button[2]", "testTag": "dialpad_key_1"}}
        )
        self.assertEqual(list(seen), [("dialpad_key_1", "root.testTag")])
        self.assertEqual(seen.untagged, [])

    def test_ref_with_slash_is_untagged(self):
        seen = cp.extract_seen_ids(
            {"nodes": [{"ref": "dialer/sheet/body"}, {"ref": "dialpad_key_1"}]}
        )
        self.assertEqual([ident for ident, _ in seen], ["dialpad_key_1"])
        self.assertEqual(
            [ref for ref, _ in seen.untagged], ["dialer/sheet/body"]
        )

    def test_nested_wire_children_are_walked(self):
        seen = cp.extract_seen_ids(
            {
                "nodes": [
                    {
                        "ref": "dialpad_sheet",
                        "children": [{"ref": "dialpad_key_1"}],
                    }
                ]
            }
        )
        self.assertEqual(
            [ident for ident, _ in seen], ["dialpad_sheet", "dialpad_key_1"]
        )

    def test_empty_document(self):
        seen = cp.extract_seen_ids({})
        self.assertEqual(list(seen), [])
        self.assertEqual(seen.untagged, [])


class CheckScreenTests(unittest.TestCase):
    def setUp(self):
        self.catalog = cp.load_catalog(CATALOG_PATH)
        self.dto = cp.extract_seen_ids(load_json(DTO_FIXTURE))
        self.wire = cp.extract_seen_ids(load_json(WIRE_FIXTURE))

    def test_dto_fixture_report(self):
        report = cp.check_screen(self.dto, BASE_EXPECTED, self.catalog)
        self.assertEqual(
            report["screen_ids_seen"],
            [
                "dialpad_backspace",
                "dialpad_key_1",
                "dialpad_key_9",
                "dialpad_number_textfield",
                "totally_unknown_tag",
            ],
        )
        self.assertEqual(report["missing"], [])
        self.assertEqual(report["extra_global"], ["totally_unknown_tag"])
        self.assertEqual(report["extra"], report["extra_global"])
        self.assertEqual(report["unexpected_on_screen"], ["dialpad_backspace"])
        self.assertEqual(report["duplicates"], ["dialpad_key_9"])
        self.assertEqual(report["untagged_count"], 3)
        self.assertEqual(
            report["untagged_refs"], ["root[0]", "button[3]", "container[1]"]
        )
        self.assertEqual(report["expected_ids_not_in_catalog"], [])
        self.assertEqual(report["seen_counts"]["dialpad_key_9"], 2)

    def test_wire_fixture_report_matches_dto(self):
        dto_report = cp.check_screen(self.dto, BASE_EXPECTED, self.catalog)
        wire_report = cp.check_screen(self.wire, BASE_EXPECTED, self.catalog)
        for key in (
            "screen_ids_seen",
            "seen_counts",
            "missing",
            "extra",
            "extra_global",
            "unexpected_on_screen",
            "duplicates",
            "untagged_count",
            "untagged_refs",
            "expected_ids_not_in_catalog",
        ):
            self.assertEqual(dto_report[key], wire_report[key], key)

    def test_missing_ids(self):
        report = cp.check_screen(
            self.dto, BASE_EXPECTED | {"dialpad_key_0"}, self.catalog
        )
        self.assertEqual(report["missing"], ["dialpad_key_0"])

    def test_empty_seen_is_all_missing(self):
        report = cp.check_screen(cp.SeenIds(), {"dialpad_key_1"}, self.catalog)
        self.assertEqual(report["missing"], ["dialpad_key_1"])
        self.assertEqual(report["extra_global"], [])
        self.assertEqual(report["duplicates"], [])
        self.assertEqual(report["untagged_count"], 0)

    def test_plain_id_list_is_accepted(self):
        report = cp.check_screen(["dialpad_key_1"], set(), self.catalog)
        self.assertEqual(report["unexpected_on_screen"], ["dialpad_key_1"])
        self.assertEqual(report["duplicates"], [])

    def test_expected_id_missing_from_catalog_is_reported(self):
        report = cp.check_screen(
            cp.SeenIds(), {"not_a_real_catalog_id"}, self.catalog
        )
        self.assertEqual(report["missing"], ["not_a_real_catalog_id"])
        self.assertEqual(
            report["expected_ids_not_in_catalog"], ["not_a_real_catalog_id"]
        )


class ScreenExpectationTests(unittest.TestCase):
    def test_all_expectation_ids_exist_in_catalog(self):
        catalog = cp.load_catalog(CATALOG_PATH)
        coverage = cp.expectations_coverage(catalog)
        self.assertEqual(
            set(coverage["screens"]), set(cp.SCREEN_EXPECTATIONS)
        )
        for screen, info in coverage["screens"].items():
            self.assertEqual(info["missing_from_catalog"], [], screen)

    def test_main_tabs_have_nav_and_one_fab(self):
        for screen in ("main_favorites", "main_recents", "main_contacts"):
            expected = cp.SCREEN_EXPECTATIONS[screen]
            self.assertIn("main_tab_messages", expected)
            self.assertIn("main_lines_settings_button", expected)
            self.assertIn("main_fab_open_dialpad", expected)
            self.assertNotIn("main_fab_compose_message", expected)
        messages = cp.SCREEN_EXPECTATIONS["main_messages"]
        self.assertIn("main_fab_compose_message", messages)
        self.assertNotIn("main_fab_open_dialpad", messages)


class CliTests(unittest.TestCase):
    def setUp(self):
        self._tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self._tmp.cleanup)
        self.tmp = Path(self._tmp.name)

    def write_seen(self, payload, name: str = "seen.json") -> str:
        path = self.tmp / name
        path.write_text(json.dumps(payload), encoding="utf-8")
        return str(path)

    def test_exit_0_on_parity(self):
        seen = self.write_seen(
            {"nodes": [{"ref": "dialpad_key_1"}, {"ref": "dialpad_number_textfield"}]}
        )
        proc = run_cli(
            "--catalog",
            str(CATALOG_PATH),
            "--seen",
            seen,
            "--screen",
            "dialer",
            "--expect",
            "dialpad_key_1,dialpad_number_textfield",
        )
        self.assertEqual(proc.returncode, 0, proc.stderr)
        report = json.loads(proc.stdout)
        self.assertEqual(report["screen"], "dialer")
        self.assertEqual(report["missing"], [])
        self.assertEqual(report["extra_global"], [])
        self.assertEqual(report["duplicates"], [])

    def test_exit_1_on_missing(self):
        seen = self.write_seen({"nodes": [{"ref": "dialpad_key_1"}]})
        proc = run_cli(
            "--catalog",
            str(CATALOG_PATH),
            "--seen",
            seen,
            "--expect",
            "dialpad_key_1,dialpad_key_0",
        )
        self.assertEqual(proc.returncode, 1, proc.stderr)
        self.assertEqual(json.loads(proc.stdout)["missing"], ["dialpad_key_0"])

    def test_exit_1_on_extra_global(self):
        seen = self.write_seen({"nodes": [{"ref": "totally_unknown_tag"}]})
        proc = run_cli(
            "--catalog",
            str(CATALOG_PATH),
            "--seen",
            seen,
            "--expect",
            "totally_unknown_tag",
        )
        self.assertEqual(proc.returncode, 1, proc.stderr)
        report = json.loads(proc.stdout)
        self.assertEqual(report["extra_global"], ["totally_unknown_tag"])
        self.assertEqual(report["missing"], [])

    def test_exit_1_on_duplicate(self):
        seen = self.write_seen(
            {"nodes": [{"ref": "dialpad_key_1"}, {"ref": "dialpad_key_1"}]}
        )
        proc = run_cli(
            "--catalog",
            str(CATALOG_PATH),
            "--seen",
            seen,
            "--expect",
            "dialpad_key_1",
        )
        self.assertEqual(proc.returncode, 1, proc.stderr)
        self.assertEqual(
            json.loads(proc.stdout)["duplicates"], ["dialpad_key_1"]
        )

    def test_exit_1_on_rich_dto_fixture(self):
        proc = run_cli(
            "--catalog",
            str(CATALOG_PATH),
            "--seen",
            str(DTO_FIXTURE),
            "--expect",
            ",".join(sorted(BASE_EXPECTED)),
        )
        self.assertEqual(proc.returncode, 1)
        report = json.loads(proc.stdout)
        self.assertEqual(report["extra_global"], ["totally_unknown_tag"])
        self.assertEqual(report["duplicates"], ["dialpad_key_9"])
        self.assertEqual(report["unexpected_on_screen"], ["dialpad_backspace"])

    def test_exit_0_using_builtin_screen_expectations(self):
        expected = sorted(cp.SCREEN_EXPECTATIONS["main_messages"])
        seen = self.write_seen({"nodes": [{"ref": ident} for ident in expected]})
        proc = run_cli(
            "--catalog",
            str(CATALOG_PATH),
            "--seen",
            seen,
            "--screen",
            "main_messages",
        )
        self.assertEqual(proc.returncode, 0, proc.stdout + proc.stderr)
        report = json.loads(proc.stdout)
        self.assertEqual(report["missing"], [])
        self.assertEqual(report["untagged_count"], 0)

    def test_exit_2_for_unknown_screen_without_expect(self):
        seen = self.write_seen({"nodes": []})
        proc = run_cli(
            "--catalog",
            str(CATALOG_PATH),
            "--seen",
            seen,
            "--screen",
            "no_such_screen",
        )
        self.assertEqual(proc.returncode, 2)
        self.assertIn("unknown or missing --screen", proc.stderr)

    def test_exit_1_on_unexpected_on_screen(self):
        # ccpump c7 unsure-item: a catalog id seen on the wrong screen is
        # a parity defect and must fail the CLI (exit 1), not just report.
        seen = self.write_seen(
            {"nodes": [{"ref": "dialpad_key_1"}, {"ref": "dialpad_backspace"}]}
        )
        proc = run_cli(
            "--catalog",
            str(CATALOG_PATH),
            "--seen",
            seen,
            "--expect",
            "dialpad_key_1",
        )
        self.assertEqual(proc.returncode, 1, proc.stderr)
        report = json.loads(proc.stdout)
        self.assertEqual(report["unexpected_on_screen"], ["dialpad_backspace"])

    def test_check_expectations_cli(self):
        proc = run_cli(
            "--catalog", str(CATALOG_PATH), "--check-expectations"
        )
        self.assertEqual(proc.returncode, 0, proc.stderr)
        payload = json.loads(proc.stdout)
        self.assertEqual(
            payload["catalog"]["entries"], load_json(CATALOG_PATH)["entryCount"]
        )
        self.assertEqual(
            set(payload["screens"]), set(cp.SCREEN_EXPECTATIONS)
        )
        for screen, info in payload["screens"].items():
            self.assertEqual(info["missing_from_catalog"], [], screen)


if __name__ == "__main__":
    unittest.main()
