#!/usr/bin/env python3
"""Merge #489 slice A catalog partials and verify coverage.

Usage:
  python3 scripts/build_ui_catalog.py [--root .] [--check]

Merges docs/remote-api/partials/*.json (each {"area","base","entries":[...]})
into docs/remote-api/ui-catalog.json + generated ui-catalog.md, then verifies:
  * every entry has the required keys and a unique id (proposed testTag);
  * every file:line ref (codeRef/sourceRef/dataRef) exists in the tree;
  * coverage: every interactive site in app/src/main Kotlin
    (onClick = / .clickable / .combinedClickable) lies within +/-8 lines
    of a catalog ref in the same file;
  * coverage: every R.string.* referenced from app/src/main Kotlin appears
    as a stringResource/contentDescriptionResource in the catalog.

Exit 1 on any validation or coverage failure; 2 on usage/IO error.
With --check, nothing is written (validation only).
"""

import argparse
import json
import re
import sys
from collections import Counter, defaultdict
from pathlib import Path

from check_testtags import mask_kotlin

REQUIRED = ["id", "parent", "kind", "role", "label", "states", "actions",
            "codePath", "codeRef", "dataSource", "dataRef", "enginePaths",
            "conditions", "sourceRef"]
REF_RE = re.compile(r"([A-Za-z0-9_./-]+\.(?:kt|xml)):(\d+)")
# Interactive sites only: a clickable/combinedClickable MODIFIER call, or a
# named argument `onClick =`. A bare `.clickable` property read (e.g.
# node.clickable) and a local `val onClick = ...` declaration are not sites.
# String/comment contents are masked before matching (mask_kotlin).
INTERACTIVE_RE = re.compile(
    r"\.(?:combinedClickable|clickable)\s*[({]|(?<!val )(?<!var )onClick\s*=")
STRING_RE = re.compile(r"R\.string\.([A-Za-z0-9_]+)")
TOLERANCE = 8


def parse_ref(ref):
    m = REF_RE.search(ref or "")
    return (m.group(1), int(m.group(2))) if m else None


def main(argv=None):
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("--root", default=".")
    ap.add_argument("--check", action="store_true")
    args = ap.parse_args(argv)
    root = Path(args.root)
    if not root.is_dir():
        print(f"error: root {root} not a directory", file=sys.stderr)
        return 2
    partial_dir = root / "docs/remote-api/partials"
    if not partial_dir.is_dir():
        print(f"error: {partial_dir} missing", file=sys.stderr)
        return 2

    errors = []
    entries = []
    areas = []
    for p in sorted(partial_dir.glob("*.json")):
        try:
            data = json.loads(p.read_text())
        except (OSError, json.JSONDecodeError) as e:
            print(f"error: {p}: {e}", file=sys.stderr)
            return 2
        areas.append({"area": data.get("area", p.stem),
                      "entries": len(data.get("entries", []))})
        for e in data.get("entries", []):
            e = dict(e)
            e.setdefault("area", data.get("area", p.stem))
            entries.append(e)

    ids = Counter(e.get("id") for e in entries)
    for dup, n in sorted(ids.items()):
        if dup and n > 1:
            errors.append(f"duplicate id {dup!r} x{n}")
    if None in ids:
        errors.append(f"{ids[None]} entries missing id")

    # Cache file lines for ref validation.
    line_cache = {}

    def lines_of(rel):
        if rel not in line_cache:
            f = root / rel
            line_cache[rel] = f.read_text(errors="ignore").splitlines() if f.is_file() else None
        return line_cache[rel]

    ref_lines = defaultdict(list)  # rel -> [lines cited]
    catalog_strings = set()
    for e in entries:
        for k in REQUIRED:
            if k not in e:
                errors.append(f"{e.get('id', '?')}: missing key {k}")
        label = e.get("label") or {}
        # Any label sub-field naming a string resource counts (subtitle,
        # hint, helper text, dialog title, ...), not just the main label.
        stack = [(None, label)]
        while stack:
            key, cur = stack.pop()
            if isinstance(cur, dict):
                stack.extend(cur.items())
            elif isinstance(cur, list):
                stack.extend((key, c) for c in cur)
            elif isinstance(cur, str):
                catalog_strings.update(STRING_RE.findall(cur))
                if key and "esource" in str(key) and re.fullmatch(r"[a-z][a-z0-9_]*", cur):
                    catalog_strings.add(cur)
        # Secondary refs preserved by merge normalisation also cite sites.
        for k, v in e.items():
            if k.endswith("Also"):
                vals = v if isinstance(v, list) else [v]
                for val in vals:
                    if isinstance(val, str):
                        for rel, ln in REF_RE.findall(val):
                            ref_lines[rel].append(int(ln))
        for rk in ("codeRef", "sourceRef", "dataRef"):
            ref = parse_ref(str(e.get(rk, "")))
            if not ref:
                errors.append(f"{e.get('id', '?')}: bad {rk} {e.get(rk)!r}")
                continue
            rel, ln = ref
            ref_lines[rel].append(ln)
            ls = lines_of(rel)
            if ls is None:
                errors.append(f"{e.get('id', '?')}: {rk} file missing {rel}")
            elif not (1 <= ln <= len(ls)):
                errors.append(f"{e.get('id', '?')}: {rk} {rel}:{ln} out of range")

    # Coverage: interactive sites and string refs in app Kotlin.
    app_kt = sorted((root / "app/src/main").rglob("*.kt"))
    if not app_kt:
        print("error: no app Kotlin sources", file=sys.stderr)
        return 2
    uncovered_sites = []
    code_strings = set()
    for f in app_kt:
        rel = f.relative_to(root).as_posix()
        text = f.read_text(errors="ignore")
        masked = mask_kotlin(text).splitlines()
        for i, line in enumerate(text.splitlines(), 1):
            code_strings.update(STRING_RE.findall(line))
            if line.lstrip().startswith("import "):
                continue  # import ...clickable is not an interactive site
            scan = masked[i - 1] if i - 1 < len(masked) else ""
            if INTERACTIVE_RE.search(scan):
                cited = ref_lines.get(rel, [])
                if not any(abs(i - c) <= TOLERANCE for c in cited):
                    uncovered_sites.append(f"{rel}:{i}: {line.strip()[:80]}")
    uncovered_strings = sorted(code_strings - catalog_strings)

    for s in uncovered_sites:
        errors.append(f"uncovered interactive site {s}")
    for s in uncovered_strings:
        errors.append(f"uncovered string resource R.string.{s}")

    catalog = {
        "$schema": "../api-schema.json#/definitions/uiCatalog",
        "issue": "WikiSteve/EvenSteven#489",
        "slice": "A",
        "base": "fb3000b7 (origin/main at catalog start)",
        "areas": areas,
        "entryCount": len(entries),
        "entries": sorted(entries, key=lambda e: (str(e.get("parent")), str(e.get("id")))),
    }
    print(f"entries={len(entries)} areas={len(areas)} "
          f"interactiveSites={'covered' if not uncovered_sites else len(uncovered_sites)} "
          f"strings={len(code_strings)} uncoveredStrings={len(uncovered_strings)} "
          f"errors={len(errors)}")
    for a in areas:
        print(f"  {a['area']}: {a['entries']}")
    for e in errors[:200]:
        print(f"ERROR: {e}")
    if len(errors) > 200:
        print(f"ERROR: ... and {len(errors) - 200} more")

    if not args.check and not errors:
        out_dir = root / "docs/remote-api"
        (out_dir / "ui-catalog.json").write_text(
            json.dumps(catalog, indent=2, ensure_ascii=False) + "\n")
        md = ["# EvenSteven UI catalog (#489 slice A, generated)",
              "",
              "Generated by `scripts/build_ui_catalog.py` from "
              "`docs/remote-api/partials/*.json`. Do not edit by hand.",
              f"Entries: {len(entries)}",
              ""]
        by_parent = defaultdict(list)
        for e in catalog["entries"]:
            by_parent[str(e.get("parent"))].append(e)
        for parent in sorted(by_parent):
            md.append(f"## {parent}")
            md.append("")
            md.append("| id (testTag) | kind/role | label | actions | engine parity |")
            md.append("|---|---|---|---|---|")
            for e in by_parent[parent]:
                lab = e.get("label") or {}
                txt = lab.get("stringResource") or lab.get("text") or ""
                md.append(f"| `{e.get('id')}` | {e.get('kind')}/{e.get('role')} | "
                          f"{txt} | {', '.join(e.get('actions') or [])} | "
                          f"{(e.get('enginePaths') or {}).get('parity', '')} |")
            md.append("")
        (out_dir / "ui-catalog.md").write_text("\n".join(md))
        print("wrote docs/remote-api/ui-catalog.json and ui-catalog.md")
    return 1 if errors else 0


if __name__ == "__main__":
    sys.exit(main())
