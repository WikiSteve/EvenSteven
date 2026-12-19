#!/usr/bin/env python3
"""Catalog parity checker for the uiapi UI catalog vs a seen UI tree.

Standalone, Python 3 standard library only (no repo checkout needed).

Context: #489 conformance test 2.  For each reachable screen the seen tree's
ids are compared with ``ui-catalog-full.json`` both ways:

* seen tagged id that is not in the catalog at all  -> ``extra_global``
* catalog id expected on this screen but not seen    -> ``missing``
* seen tagged id that is in the catalog but is not
  expected on this screen                            -> ``unexpected_on_screen``
* tagged id seen more than once                       -> ``duplicates``
* path refs (not catalog ids)                         -> reported as untagged

Two seen shapes are supported (decided per node, so mixed trees work too):

(a) device DTO v2 (``SeenScreenSnapshot``): nested tree nodes carrying
    ``nodeId`` and optionally ``testTag``.  Only ``testTag`` is a catalog
    contract id; ``nodeId`` without a testTag is a path ref (e.g.
    ``button[2]``) and is collected as *untagged*.
(b) wire ``seenTree`` (#502): a flat top-level ``nodes`` list whose entries
    carry ``ref``.  A ref containing ``[`` or ``/`` is a path ref (untagged);
    anything else is treated as a catalog id.  Nested ``children`` are walked
    too because ``seenNode`` allows them.

Bounds and visibility are deliberately ignored here.
"""

from __future__ import annotations

import argparse
import json
import os
import re
import sys
from collections import Counter
from dataclasses import dataclass, field
from pathlib import Path
from typing import Any, Iterable

ID_PATTERN = re.compile(r"^[a-z][a-z0-9_]*$")

# Metadata keys of the wire catalog document (uiCatalog), never entries.
_CATALOG_METADATA_KEYS = {
    "$schema",
    "$id",
    "issue",
    "slice",
    "base",
    "areas",
    "entryCount",
    "comment",
}

_MAIN_NAV = frozenset(
    {
        "main_tab_favorites",
        "main_tab_recents",
        "main_tab_contacts",
        "main_tab_messages",
        "main_lines_settings_button",
    }
)

_DIALER = frozenset(
    {
        "dialpad_key_0",
        "dialpad_key_1",
        "dialpad_key_2",
        "dialpad_key_3",
        "dialpad_key_4",
        "dialpad_key_5",
        "dialpad_key_6",
        "dialpad_key_7",
        "dialpad_key_8",
        "dialpad_key_9",
        "dialpad_key_star",
        "dialpad_key_pound",
        "dialpad_backspace",
        "dialpad_keyboard_mode_toggle",
        "dialpad_number_textfield",
        "dialpad_line_selector",
        "dialpad_single_pill_call_button",
        "dialpad_single_circular_call_button",
        "dialpad_dual_sim_call_button",
        "dialpad_dual_sip_audio_button",
        "dialpad_dual_sip_video_button",
        "dialpad_sip_audio_button",
        "dialpad_sip_video_button",
        "dialpad_line_menu_sim_item",
        "dialpad_line_menu_sip_item",
        "dialpad_line_menu_empty_item",
    }
)

_SETTINGS = frozenset(
    {
        "settings_sheet",
        "settings_faq_button",
        "settings_routing_emergency_switch",
        "settings_routing_open_dialpad_switch",
        "settings_dynamic_color_switch",
        "settings_custom_ringback_switch",
        "settings_auto_start_switch",
        "settings_glyph_switch",
        "settings_recording_switch",
    }
)

_INCALL = frozenset(
    {
        "incall_keypad_tile",
        "incall_mute_tile",
        "incall_audio_route_tile",
        "incall_merge_tile",
        "incall_hold_tile",
        "incall_video_tile",
        "incall_switch_camera_tile",
        "incall_hangup_button",
        "incall_answer_button",
        "incall_decline_button",
        "incall_answer_video_button",
        "incall_recording_button",
        "incall_stats_button",
        "incall_dtmf_key_0",
        "incall_dtmf_key_1",
        "incall_dtmf_key_2",
        "incall_dtmf_key_3",
        "incall_dtmf_key_4",
        "incall_dtmf_key_5",
        "incall_dtmf_key_6",
        "incall_dtmf_key_7",
        "incall_dtmf_key_8",
        "incall_dtmf_key_9",
        "incall_dtmf_key_star",
        "incall_dtmf_key_hash",
    }
)

# Expectations are "when reachable": e.g. dialer menu items are only visible
# with the menu open, so a harness passes screen+state.  This checker just
# receives the expected id set for the state it is checking.
SCREEN_EXPECTATIONS: dict[str, frozenset[str]] = {
    "main_favorites": _MAIN_NAV | frozenset({"main_fab_open_dialpad"}),
    "main_recents": _MAIN_NAV | frozenset({"main_fab_open_dialpad"}),
    "main_contacts": _MAIN_NAV | frozenset({"main_fab_open_dialpad"}),
    # Catalog conditions: compose FAB when the messages tab is selected,
    # open-dialpad FAB otherwise.
    "main_messages": _MAIN_NAV | frozenset({"main_fab_compose_message"}),
    "dialer": _DIALER,
    "settings": _SETTINGS,
    "incall": _INCALL,
}


@dataclass
class CatalogIndex:
    """A validated id -> entry index of ui-catalog-full.json."""

    entries: dict[str, dict[str, Any]] = field(default_factory=dict)
    duplicate_ids: list[str] = field(default_factory=list)
    invalid_ids: list[str] = field(default_factory=list)
    missing_id_entries: int = 0

    @property
    def ids(self) -> set[str]:
        return set(self.entries)

    def summary(self) -> dict[str, Any]:
        return {
            "entries": len(self.entries),
            "duplicate_ids": list(self.duplicate_ids),
            "invalid_ids": list(self.invalid_ids),
            "missing_id_entries": self.missing_id_entries,
        }


class SeenIds(list):
    """List of ``(id, context)`` tagged occurrences with ``.untagged`` refs.

    Subclassing ``list`` keeps the required ``extract_seen_ids`` return shape
    (a list of pairs) while still carrying the path refs that must be reported
    but are not parity failures.  ``context`` says where the occurrence came
    from, e.g. ``root.children[1].testTag`` or ``nodes[4].ref``.
    """

    def __init__(
        self,
        tagged: Iterable[tuple[str, str]] = (),
        untagged: Iterable[tuple[str, str]] = (),
    ) -> None:
        super().__init__(tagged)
        self.untagged: list[tuple[str, str]] = list(untagged)


def _catalog_entry_list(data: Any) -> list[Any]:
    if isinstance(data, list):
        return data
    if not isinstance(data, dict):
        return []
    for key in ("entries", "nodes"):
        value = data.get(key)
        if isinstance(value, list):
            return value
    # Fallback: a plain id -> entry mapping.
    raw: list[Any] = []
    for key, value in data.items():
        if key in _CATALOG_METADATA_KEYS or key.startswith("$"):
            continue
        if isinstance(value, dict):
            entry = dict(value)
            entry.setdefault("id", key)
            raw.append(entry)
    return raw


def load_catalog(path: str | os.PathLike[str]) -> CatalogIndex:
    """Load a uiCatalog document and index entries by id.

    Violations (duplicate ids, ids not matching ``^[a-z][a-z0-9_]*$``,
    entries without a usable id) are recorded on the returned index instead
    of raising.  For duplicate ids the first entry wins.
    """
    data = json.loads(Path(path).read_text(encoding="utf-8"))
    index = CatalogIndex()
    for entry in _catalog_entry_list(data):
        if not isinstance(entry, dict):
            index.missing_id_entries += 1
            continue
        ident = entry.get("id")
        if not isinstance(ident, str) or not ident:
            index.missing_id_entries += 1
            continue
        if not ID_PATTERN.match(ident):
            index.invalid_ids.append(ident)
        if ident in index.entries:
            index.duplicate_ids.append(ident)
            continue
        index.entries[ident] = entry
    index.duplicate_ids = sorted(set(index.duplicate_ids))
    index.invalid_ids = sorted(set(index.invalid_ids))
    return index


def _is_path_ref(ref: str) -> bool:
    """Path refs are not catalog ids.  Catalog ids never contain these."""
    return "[" in ref or "/" in ref


def extract_seen_ids(seen_json: Any) -> SeenIds:
    """Extract tagged catalog refs and untagged path refs from a seen tree.

    Supports both the device DTO v2 shape (``nodeId``/``testTag`` nested
    tree) and the wire ``seenTree`` shape (``nodes[]`` with ``ref``).
    """
    tagged: list[tuple[str, str]] = []
    untagged: list[tuple[str, str]] = []

    def walk(node: Any, path: str) -> None:
        if isinstance(node, list):
            for i, child in enumerate(node):
                walk(child, f"{path}[{i}]")
            return
        if not isinstance(node, dict):
            return

        test_tag = node.get("testTag")
        ref = node.get("ref")
        node_id = node.get("nodeId")
        if isinstance(test_tag, str) and test_tag.strip():
            # DTO v2: only a present testTag is a catalog contract id.
            tagged.append((test_tag, f"{path}.testTag"))
        elif isinstance(ref, str) and ref.strip():
            # Wire seenTree: ref is either a catalog id or a path ref.
            if _is_path_ref(ref):
                untagged.append((ref, f"{path}.ref"))
            else:
                tagged.append((ref, f"{path}.ref"))
        elif node_id is not None and str(node_id).strip():
            # DTO v2 fallback: nodeId is a path ref (e.g. button[2]).
            untagged.append((str(node_id), f"{path}.nodeId"))

        children = node.get("children")
        if isinstance(children, list):
            for i, child in enumerate(children):
                walk(child, f"{path}.children[{i}]")
        nodes = node.get("nodes")
        if isinstance(nodes, list):
            for i, child in enumerate(nodes):
                walk(child, f"{path}.nodes[{i}]")

    if isinstance(seen_json, list):
        for i, node in enumerate(seen_json):
            walk(node, f"[{i}]")
    elif isinstance(seen_json, dict):
        # Prefer one top-level container so a document that repeats the same
        # tree under several keys is not double counted.
        for key in ("root", "nodes", "tree", "children"):
            if key in seen_json:
                walk(seen_json[key], key)
                break
        else:
            if any(k in seen_json for k in ("nodeId", "testTag", "ref")):
                walk(seen_json, "$")

    return SeenIds(tagged, untagged)


def _tagged_occurrences(seen: Iterable[Any]) -> list[str]:
    ids: list[str] = []
    for item in seen:
        if isinstance(item, str):
            ids.append(item)
        elif isinstance(item, (tuple, list)) and item:
            ids.append(str(item[0]))
    return ids


def _catalog_ids(catalog: CatalogIndex | dict[str, Any] | Iterable[str]) -> set[str]:
    if isinstance(catalog, CatalogIndex):
        return catalog.ids
    if isinstance(catalog, dict):
        return set(catalog)
    return set(catalog)


def check_screen(
    seen: SeenIds | Iterable[Any],
    expected_ids: set[str] | frozenset[str] | Iterable[str],
    catalog: CatalogIndex | dict[str, Any] | Iterable[str],
) -> dict[str, Any]:
    """Compare one seen screen against the expected ids for that screen state.

    ``extra`` is kept as an alias of ``extra_global`` for the original task
    sketch; ``unexpected_on_screen`` is the distinct second set.
    """
    occurrences = _tagged_occurrences(seen)
    counts = Counter(occurrences)
    seen_tagged = set(counts)
    catalog_ids = _catalog_ids(catalog)
    expected = set(expected_ids)
    untagged = getattr(seen, "untagged", [])

    extra_global = sorted(seen_tagged - catalog_ids)
    unexpected_on_screen = sorted((seen_tagged & catalog_ids) - expected)
    missing = sorted(expected - seen_tagged)
    duplicates = sorted(ident for ident, count in counts.items() if count > 1)

    return {
        "screen_ids_seen": sorted(seen_tagged),
        "seen_counts": {ident: counts[ident] for ident in sorted(counts)},
        "missing": missing,
        "extra": extra_global,
        "extra_global": extra_global,
        "unexpected_on_screen": unexpected_on_screen,
        "duplicates": duplicates,
        "untagged_count": len(untagged),
        "untagged_refs": [ref for ref, _context in untagged],
        "expected_ids_not_in_catalog": sorted(expected - catalog_ids),
    }


def expectations_coverage(catalog: CatalogIndex) -> dict[str, Any]:
    """Report SCREEN_EXPECTATIONS ids that the catalog does not contain."""
    screens: dict[str, Any] = {}
    for screen in sorted(SCREEN_EXPECTATIONS):
        expected = SCREEN_EXPECTATIONS[screen]
        screens[screen] = {
            "expected": len(expected),
            "missing_from_catalog": sorted(expected - catalog.ids),
        }
    return {
        "catalog": catalog.summary(),
        "screens": screens,
    }


def _parse_expect(value: str) -> set[str]:
    return {item.strip() for item in value.split(",") if item.strip()}


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        description="Check a seen UI tree against the uiapi catalog (#489).",
    )
    parser.add_argument("--catalog", required=True, help="path to ui-catalog-full.json")
    parser.add_argument("--seen", help="path to a seen DTO v2 or wire seenTree JSON")
    parser.add_argument(
        "--screen",
        help="screen name used to pick SCREEN_EXPECTATIONS (e.g. dialer, settings)",
    )
    parser.add_argument(
        "--expect",
        help="comma separated expected ids; overrides SCREEN_EXPECTATIONS",
    )
    parser.add_argument(
        "--check-expectations",
        action="store_true",
        help="report SCREEN_EXPECTATIONS ids missing from the catalog and exit",
    )
    return parser


def main(argv: list[str] | None = None) -> int:
    parser = build_parser()
    args = parser.parse_args(argv)
    catalog = load_catalog(args.catalog)

    if args.check_expectations:
        print(json.dumps(expectations_coverage(catalog), indent=2, sort_keys=True))
        return 0

    if not args.seen:
        parser.error("--seen is required unless --check-expectations is used")
    if args.expect is not None:
        expected = _parse_expect(args.expect)
    elif args.screen and args.screen in SCREEN_EXPECTATIONS:
        expected = set(SCREEN_EXPECTATIONS[args.screen])
    else:
        parser.error(
            "unknown or missing --screen; pass --expect or one of: "
            + ", ".join(sorted(SCREEN_EXPECTATIONS))
        )

    seen_json = json.loads(Path(args.seen).read_text(encoding="utf-8"))
    report = check_screen(extract_seen_ids(seen_json), expected, catalog)
    if args.screen:
        report = {"screen": args.screen, **report}
    print(json.dumps(report, indent=2, sort_keys=True))

    ok = (
        not report["missing"]
        and not report["extra_global"]
        and not report["duplicates"]
        and not report["unexpected_on_screen"]
    )
    return 0 if ok else 1


if __name__ == "__main__":
    sys.exit(main())
