#!/usr/bin/env python3
"""testTag guard for interactive Compose elements (issue #489 slice A).

Usage:
  python3 scripts/check_testtags.py [--root .] [--allowlist scripts/testtag_allowlist.txt]

Every interactive element must carry a stable ``testTag`` so the
remote-control API (#489) can address it by a stable ref instead of a
brittle tree path. This checker scans Kotlin under ``app/src/main``
and ``shell*/src/main`` (skipping ``build/``) with the same
string/comment-masked, bracket-balanced scanning as check_a11y.py.

Rules (all severity error):
  untagged-interactive
    A Button/IconButton/FilledIconButton/TextButton/OutlinedButton/
    ElevatedButton/FloatingActionButton/Switch/Checkbox/RadioButton/
    Slider/TextField/OutlinedTextField call, or a
    .clickable/.combinedClickable modifier, whose enclosing call
    (argument list; modifier chain for clickable) contains no
    ``.testTag(`` / ``testTag =`` argument.

The testTag ids themselves are catalogued in
``docs/remote-api/ui-catalog.json``; the proposed id for a site is
that entry's ``id`` (proposed testTag). As sites are tagged area by
area, their allowlist entries are deleted (the checker fails closed
on stale entries, so the baseline can only shrink).

Allowlist (``--allowlist``, default ``<root>/scripts/testtag_allowlist.txt``):
  One entry per line: ``untagged-interactive path:match # reason``.
  ``path`` is root-relative POSIX; ``match`` is a single
  whitespace-free token that must occur in the finding's normalized
  source line (the checker uses the source line with whitespace
  removed, first 60 chars, as the suggested token). A reason after
  ``#`` is REQUIRED; malformed lines exit 2. Stale entries (matching
  no finding) exit 1.

Output: ``path:line: RULE: message`` per finding plus a summary.
Exit codes: 0 = clean; 1 = untagged findings or stale allowlist;
2 = usage/IO error (never a fake pass).
"""

import argparse
import bisect
import re
import sys
from dataclasses import dataclass, field
from pathlib import Path

INTERACTIVE_CALLS = (
    "Button", "IconButton", "FilledIconButton", "TextButton",
    "OutlinedButton", "ElevatedButton", "FloatingActionButton",
    "Switch", "Checkbox", "RadioButton", "Slider",
    "TextField", "OutlinedTextField",
)
CALL_RE = re.compile(
    r"\b(" + "|".join(INTERACTIVE_CALLS) + r")\s*\("
)
# Word-boundary prefix so e.g. IconButton is not double-counted as Button.
CLICKABLE_RE = re.compile(r"\.(?:combinedClickable|clickable)\b\s*(?:\(|\{)")
TESTTAG_RE = re.compile(r"\.testTag\s*\(|\btestTag\s*=")


def mask_kotlin(text):
    """Blank comments/string/char literals, preserving offsets/newlines."""
    out = list(text)
    n = len(text)
    i = 0

    def blank(a, b):
        for k in range(a, min(b, n)):
            if out[k] not in "\n\r":
                out[k] = " "

    while i < n:
        two = text[i : i + 2]
        if two == "//":
            j = text.find("\n", i)
            j = n if j == -1 else j
            blank(i, j)
            i = j
        elif two == "/*":
            depth = 1
            j = i + 2
            while j < n and depth:
                if text[j : j + 2] == "/*":
                    depth += 1
                    j += 2
                elif text[j : j + 2] == "*/":
                    depth -= 1
                    j += 2
                else:
                    j += 1
            blank(i, j)
            i = j
        elif text[i : i + 3] == '"""':
            j = text.find('"""', i + 3)
            end = n if j == -1 else j + 3
            blank(i, end)
            i = end
        elif text[i] == '"':
            j = i + 1
            while j < n:
                if text[j] == "\\":
                    j += 2
                    continue
                if text[j] == '"':
                    j += 1
                    break
                if text[j] == "\n":
                    break
                j += 1
            blank(i, j)
            i = j
        elif text[i] == "'":
            j = i + 1
            closed = False
            while j < n and j - i <= 10 and text[j] != "\n":
                if text[j] == "\\":
                    j += 2
                    continue
                if text[j] == "'":
                    closed = True
                    j += 1
                    break
                j += 1
            if closed:
                blank(i, j)
                i = j
            else:
                i += 1
        else:
            i += 1
    return "".join(out)


def bracket_matches(masked):
    pairs = {")": "(", "}": "{", "]": "["}
    stack = []
    match = {}
    for i, ch in enumerate(masked):
        if ch in "({[":
            stack.append((ch, i))
        elif ch in ")}]":
            if not stack or stack[-1][0] != pairs[ch]:
                raise ValueError(f"unbalanced {ch!r} at offset {i}")
            _, opening = stack.pop()
            match[opening] = i
            match[i] = opening
    if stack:
        ch, opening = stack[-1]
        raise ValueError(f"unbalanced {ch!r} at offset {opening}")
    return match


@dataclass
class Finding:
    path: str
    line: int
    rule: str
    message: str
    match_text: str  # whitespace-free source-line token for allowlist


@dataclass
class AllowEntry:
    rule: str
    path: str
    match: str
    reason: str
    lineno: int
    used: bool = field(default=False)


class FileChecker:
    def __init__(self, rel_path, text):
        self.rel_path = rel_path
        self.orig_lines = text.splitlines()
        self.masked = mask_kotlin(text)
        self.match = bracket_matches(self.masked)
        self.line_starts = [0] + [
            i + 1 for i, ch in enumerate(self.masked) if ch == "\n"
        ]
        self.parens = [i for i, ch in enumerate(self.masked) if ch == "("]
        self.findings = []

    def line_of(self, pos):
        return bisect.bisect_right(self.line_starts, pos)

    def token_at(self, pos):
        line = self.line_of(pos)
        src = self.orig_lines[line - 1] if line - 1 < len(self.orig_lines) else ""
        # Whitespace-free, and '#' / ':' neutralised so the token can be
        # embedded unambiguously in an allowlist "path:match # reason" line.
        return re.sub(r"\s+", "", src).replace("#", "_").replace(":", "_")[:60]

    def add(self, pos, message):
        self.findings.append(
            Finding(self.rel_path, self.line_of(pos),
                    "untagged-interactive", message, self.token_at(pos))
        )

    def call_end(self, opening):
        close = self.match[opening]
        j = close + 1
        while j < len(self.masked) and self.masked[j] in " \t\r\n":
            j += 1
        if j < len(self.masked) and self.masked[j] == "{":
            return self.match[j]
        return close

    def enclosing_call_open(self, pos):
        """Innermost '(' whose match is after pos (the enclosing call)."""
        best = None
        for p in self.parens:
            if p < pos < self.match[p]:
                if best is None or self.match[p] - p < self.match[best] - best:
                    best = p
        return best

    def check(self):
        # Direct interactive calls: testTag must be in the argument list
        # region (before the trailing content lambda, so a nested tagged
        # child cannot satisfy its parent).
        for m in CALL_RE.finditer(self.masked):
            opening = m.end() - 1
            close = self.match[opening]
            args = self.masked[opening : close + 1]
            if not TESTTAG_RE.search(args):
                self.add(m.start(), f"{m.group(1)} without testTag")
        # clickable/combinedClickable modifiers: testTag must be in the
        # enclosing call's argument list (the modifier chain lives there).
        for m in CLICKABLE_RE.finditer(self.masked):
            opening = self.enclosing_call_open(m.start())
            if opening is None:
                self.add(m.start(), "clickable outside any call without testTag")
                continue
            close = self.match[opening]
            args = self.masked[opening : close + 1]
            if not TESTTAG_RE.search(args):
                # Avoid double-counting when the enclosing call itself is
                # an interactive Button etc. already reported above at the
                # same site: clickable inside Modifier.testTag-less Button
                # args is one finding, keyed to the clickable token.
                self.add(m.start(), "clickable/combinedClickable without testTag")
        return self.findings


def discover(root):
    sources = []
    pats = [root / "app/src/main", *root.glob("shell*/src/main"),
            *root.glob("shell-ui/src/main")]
    seen = set()
    for base in pats:
        if not base.is_dir():
            continue
        for f in sorted(base.rglob("*.kt")):
            if "build" in f.parts:
                continue
            rp = f.resolve()
            if rp in seen:
                continue
            seen.add(rp)
            sources.append(f)
    return sources


def load_allowlist(path):
    entries = []
    for lineno, raw in enumerate(path.read_text().splitlines(), 1):
        line = raw.strip()
        if not line or line.startswith("#"):
            continue
        if "#" not in line:
            raise ValueError(f"{path}:{lineno}: allowlist entry lacks '# reason'")
        head, reason = line.split("#", 1)
        parts = head.split()
        if len(parts) != 2 or ":" not in parts[1]:
            raise ValueError(f"{path}:{lineno}: malformed allowlist entry")
        rule, rest = parts[0], parts[1]
        if rule != "untagged-interactive":
            raise ValueError(f"{path}:{lineno}: unknown rule {rule!r}")
        fpath, match = rest.rsplit(":", 1)
        if not fpath or not match or not reason.strip():
            raise ValueError(f"{path}:{lineno}: malformed allowlist entry")
        entries.append(AllowEntry(rule, fpath, match, reason.strip(), lineno))
    return entries


def main(argv=None):
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("--root", default=".")
    ap.add_argument("--allowlist", default=None)
    args = ap.parse_args(argv)
    root = Path(args.root)
    allow_path = Path(args.allowlist) if args.allowlist else (
        root / "scripts/testtag_allowlist.txt"
    )
    if not root.is_dir():
        print(f"error: root {root} is not a directory", file=sys.stderr)
        return 2
    if not allow_path.is_file():
        print(f"error: allowlist {allow_path} not found", file=sys.stderr)
        return 2
    try:
        entries = load_allowlist(allow_path)
    except (ValueError, OSError) as e:
        print(f"error: {e}", file=sys.stderr)
        return 2
    sources = discover(root)
    if not sources:
        print("error: no Kotlin sources discovered", file=sys.stderr)
        return 2
    findings = []
    for f in sources:
        rel = f.relative_to(root).as_posix() if root != Path(".") else _rel(root, f)
        try:
            checker = FileChecker(rel, f.read_text())
        except (ValueError, OSError) as e:
            print(f"error: {rel}: {e}", file=sys.stderr)
            return 2
        findings.extend(checker.check())

    def _unused():  # placeholder to keep linters quiet about forward ref
        return None

    allowlisted = 0
    failures = []
    for fd in findings:
        # Prefer the longest (most specific) matching token so a generic
        # entry like "IconButton(" cannot shadow a specific one.
        candidates = [
            e for e in entries
            if e.path == fd.path and e.match in fd.match_text
        ]
        hit = max(candidates, key=lambda e: len(e.match)) if candidates else None
        if hit:
            hit.used = True
            allowlisted += 1
        else:
            failures.append(fd)
    stale = [e for e in entries if not e.used]
    for fd in failures:
        print(f"{fd.path}:{fd.line}: {fd.rule}: {fd.message}")
    for e in stale:
        print(f"{allow_path}:{e.lineno}: stale-allowlist: {e.path}:{e.match} "
              f"matches no finding (tag the site and delete the entry)")
    print(f"{len(failures) + len(stale)} violation(s): "
          f"{len(failures)} untagged, {len(stale)} stale, {allowlisted} allowlisted")
    return 1 if (failures or stale) else 0


def _rel(root, f):
    try:
        return f.relative_to(root.resolve()).as_posix()
    except ValueError:
        return f.as_posix()


if __name__ == "__main__":
    sys.exit(main())
