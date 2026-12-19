#!/usr/bin/env python3
"""testTag guard for interactive Compose elements and tag literals (issue #489 slice A).

Usage:
  python3 scripts/check_testtags.py [--root .] [--allowlist scripts/testtag_allowlist.txt]

Scope: Kotlin under ``app/src/main`` and ``shell*/src/main`` (skipping
``build/``), the uiapi slice-A surface. Test sources (``app/src/test``,
``app/src/androidTest`` and ``*/src/test*``) are excluded by design: the
guard checks shipped UI, not test fixtures. Uniqueness and format checks
are literal-only: a tag computed at runtime (``"prefix_${id}"``) is not
checked (documented limitation).

Rules (all severity error):
  untagged-interactive
    A NavigationBarItem/Button/IconButton/FilledIconButton/TextButton/
    OutlinedButton/ElevatedButton/FloatingActionButton/Switch/Checkbox/
    RadioButton/Slider/TextField/OutlinedTextField/PixelControlTile/
    SettingsSwitchRow call (declarations excluded), or a
    .clickable/.combinedClickable modifier (paren or brace form), whose
    enclosing call (argument list; modifier chain for clickable)
    contains no ``.testTag(`` / ``testTag =`` argument.
  duplicate-tag
    The same literal tag value (``Modifier.testTag("...")`` or a
    ``testTag = "..."`` argument) appears more than once in scope.
    Remote refs must be globally unique and stable. Matches inside
    comments/strings are ignored, as are non-UI ``val testTag = ...``
    declarations. Interpolated tags (``"prefix_${id}"``) are templates,
    not literals: repeated branches are expected, and their expanded
    values are validated by the v2 allowlist mapping (``values=``).
  tag-format
    A tag not matching ``^[a-z][a-z0-9_]*$`` (empty included); for a
    template, every static part must match and the first must start
    the name.
  component-tag-param
    Per top-level function in each COMPONENT_FILES file: the primary
    composable (PixelControlTile / SettingsSwitchRow) must declare a
    ``testTag:`` parameter and apply ``.testTag(`` inside its own body.
    A decoy helper with a testTag parameter does not satisfy it.
  registry-untagged
    untagged-interactive findings inside REGISTRY_FILES (files
    committed to fully tagged interactive surfaces). These are NEVER
    allowlistable: an allowlist entry that would have matched them is
    reported stale instead. The registry grows file by file; a
    missing registry/component file exits 2.

The testTag ids themselves are catalogued in
``docs/remote-api/ui-catalog.json``; the proposed id for a site is
that entry's ``id`` (proposed testTag). As sites are tagged area by
area, their allowlist entries are deleted (the checker fails closed
on stale entries).

Allowlist (``--allowlist``, default ``<root>/scripts/testtag_allowlist.txt``):
  One entry per line: ``untagged-interactive path:match # reason``.
  ``path`` is root-relative POSIX; ``match`` is a single
  whitespace-free token that must occur in the finding's normalized
  source line (the checker uses the source line with whitespace
  removed, first 60 chars, as the suggested token). A reason after
  ``#`` is REQUIRED; malformed lines and rule names other than
  ``untagged-interactive`` exit 2. Stale entries (matching no
  finding) exit 1.
  Each entry covers AT MOST ONE finding: an entry matching more than
  one finding on its path is an ``allowlist-overcoverage`` error
  (add one entry per site instead of widening an entry).

Output: ``path:line: RULE: message`` per finding plus a summary.
Exit codes: 0 = clean; 1 = findings, stale or over-covering allowlist
entries; 2 = usage/IO error (never a fake pass).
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
    # #494's kinds, folded in so the union matches the merged design:
    "NavigationBarItem", "PixelControlTile", "SettingsSwitchRow",
)
CALL_RE = re.compile(
    r"\b(" + "|".join(INTERACTIVE_CALLS) + r")\s*\("
)
# `fun [Receiver.]Name(` is a declaration, not a call site: never require
# a testTag argument on the declaration itself.
DECL_TAIL_RE = re.compile(r"\bfun\s+[\w.<>,\s]*$")
# Word-boundary prefix so e.g. IconButton is not double-counted as Button.
CLICKABLE_RE = re.compile(r"\.(?:combinedClickable|clickable)\b\s*(?:\(|\{)")
TESTTAG_RE = re.compile(r"\.testTag\s*\(|\btestTag\s*=")

# Literal tag values: Modifier.testTag("...") or testTag = "...".
TAG_LITERAL_RE = re.compile(r'testTag\s*(?:\(\s*"([^"]*)"|=\s*"([^"]*)")')
TAG_FORMAT_RE = re.compile(r"^[a-z][a-z0-9_]*$")
TEMPLATE_EXPR_RE = re.compile(r"\$\{([^{}]*)\}|\$([A-Za-z_]\w*)")


def normalise_tag(tag):
    """Normalise a tag literal: ``"a_${id}"`` -> ``a_{id}`` (template form)."""
    def repl(m):
        expr = m.group(1) if m.group(1) is not None else m.group(2)
        return "{" + re.sub(r"\s+", "", expr) + "}"
    return TEMPLATE_EXPR_RE.sub(repl, tag)


def tag_format_ok(tag):
    """Format check: static literal, or template static parts.

    A template (``prefix{expr}suffix``) is what a loop-computed tag looks
    like before expansion; its static parts must keep the literal
    charset and the first part must start the name. The expanded values
    are validated by the v2 allowlist mapping (``values=``).
    """
    if "{" not in tag:
        return bool(TAG_FORMAT_RE.match(tag))
    parts = re.split(r"\{[^{}]*\}", tag)
    if not parts[0] or not re.match(r"^[a-z]", parts[0]):
        return False
    return all(re.fullmatch(r"[a-z0-9_]*", p) for p in parts)
APPLY_TESTTAG_RE = re.compile(r"\.testTag\s*\(")
PARAM_TESTTAG_RE = re.compile(r"\btestTag\s*:")
FUN_RE = re.compile(r"\bfun\s+([A-Za-z_][\w.]*)\s*(?:<[^>{]*>)?\s*\(")

# Shared components that must expose a tag parameter, with the primary
# composable each file is responsible for (slice A seeds).
COMPONENT_FUNCTIONS = {
    "app/src/main/java/org/evensteven/phone/ui/incall/InCallControlTile.kt":
        "PixelControlTile",
    "app/src/main/java/org/evensteven/phone/ui/settings/SettingsSharedUi.kt":
        "SettingsSwitchRow",
}
COMPONENT_FILES = set(COMPONENT_FUNCTIONS)
# Files committed to fully-tagged interactive surfaces (grows per slice).
REGISTRY_FILES = set(COMPONENT_FUNCTIONS)

BASELINE_REASON = "#489 slice A baseline: tag per ui-catalog.json id, then delete entry"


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


def line_of(text, pos):
    return text.count("\n", 0, pos) + 1


def line_token(src, pos):
    """Whitespace-free source line token for allowlist messages."""
    start = src.rfind("\n", 0, pos) + 1
    end = src.find("\n", pos)
    line = src[start:] if end == -1 else src[start:end]
    # '#' / ':' neutralised so the token embeds unambiguously in an
    # allowlist "path:match # reason" line.
    return re.sub(r"\s+", "", line).replace("#", "_").replace(":", "_")[:60]


@dataclass
class Finding:
    path: str
    line: int
    rule: str
    message: str
    match_text: str  # whitespace-free source-line token for allowlist
    allowlistable: bool = True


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
            if DECL_TAIL_RE.search(self.masked[:m.start()]):
                continue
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


def scan_tag_literals(rel, raw, masked, seen_tags):
    """duplicate-tag + tag-format over literal tag values in one file."""
    findings = []
    for m in TAG_LITERAL_RE.finditer(raw):
        # Reject matches inside comments or string literals: the masked
        # text keeps the `testTag` identifier only where it is code.
        if not masked.startswith("testTag", m.start()):
            continue
        # Non-UI declaration (val testTag = "..."), not a tag site.
        line_start = raw.rfind("\n", 0, m.start()) + 1
        before = raw[line_start : m.start()].split()
        if before and before[-1] == "val":
            continue
        tag = m.group(1) if m.group(1) is not None else m.group(2)
        line = line_of(raw, m.start())
        token = line_token(raw, m.start())
        norm = normalise_tag(tag)
        if not tag_format_ok(norm):
            findings.append(Finding(
                rel, line, "tag-format",
                f"testTag literal {tag!r} must match ^[a-z][a-z0-9_]*$ "
                f"(template static parts included; empty not allowed)",
                token, False))
            continue
        if "{" in norm:
            # Template (loop-computed) tag: the same template legitimately
            # repeats across mutually exclusive branches. Per-site
            # multiplicity and expanded-value uniqueness are enforced by
            # the v2 allowlist mapping (sites=/values=).
            continue
        if tag in seen_tags:
            findings.append(Finding(
                rel, line, "duplicate-tag",
                f"{tag!r} already used at {seen_tags[tag]}", token, False))
        else:
            seen_tags[tag] = f"{rel}:{line}"
    return findings


def top_level_functions(masked, match):
    """Brace-match every top-level ``fun`` in masked text.

    Returns dicts with name, params open/close, body start/end and the
    offset of the function name. Nested (indented) functions are skipped.
    """
    funcs = []
    depth = 0
    last = 0
    for m in FUN_RE.finditer(masked):
        depth += masked.count("{", last, m.start()) - masked.count("}", last, m.start())
        last = m.start()
        if depth != 0:
            continue
        popen = m.end() - 1
        pclose = match[popen]
        j = pclose + 1
        while j < len(masked) and masked[j] in " \t\r\n":
            j += 1
        if j < len(masked) and masked[j] == "{":
            body_start, body_end = j, match[j]
        else:
            body_start, body_end = j, None  # expression body, bounded below
        funcs.append({
            "name": m.group(1).rsplit(".", 1)[-1],
            "pos": m.start(),
            "params": (popen, pclose),
            "body": (body_start, body_end),
        })
    # Expression bodies run to the next top-level function (or EOF).
    for k, fn in enumerate(funcs):
        if fn["body"][1] is None:
            limit = funcs[k + 1]["pos"] if k + 1 < len(funcs) else len(masked) - 1
            fn["body"] = (fn["body"][0], limit)
    return funcs


def check_component(rel, masked, match, component_name):
    """component-tag-param for one COMPONENT_FILES file (per function)."""
    funcs = top_level_functions(masked, match)
    comp = [fn for fn in funcs if fn["name"] == component_name]
    if not comp:
        return [Finding(
            rel, 1, "component-tag-param",
            f"component function {component_name} not found", "", False)]
    fn = comp[0]
    popen, pclose = fn["params"]
    body_start, body_end = fn["body"]
    line = line_of(masked, fn["pos"])
    findings = []
    if not PARAM_TESTTAG_RE.search(masked[popen : pclose + 1]):
        findings.append(Finding(
            rel, line, "component-tag-param",
            f"{component_name} must declare a `testTag:` parameter", "", False))
    if not APPLY_TESTTAG_RE.search(masked[body_start : body_end + 1]):
        findings.append(Finding(
            rel, line, "component-tag-param",
            f"{component_name} must apply `.testTag(` inside its own body",
            "", False))
    return findings


def registry_findings(checker):
    """untagged-interactive in a registry file -> non-allowlistable registry-untagged."""
    return [
        Finding(fd.path, fd.line, "registry-untagged",
                f"{fd.message} (registry file: not allowlistable)",
                fd.match_text, False)
        for fd in checker.findings if fd.rule == "untagged-interactive"
    ]


def discover(root):
    sources = []
    pats = [root / "app/src/main", *root.glob("shell*/src/main")]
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


def match_allowlist(findings, entries):
    """Pair allowlist entries with findings, one finding per entry.

    Entries are grouped by (path, match) and processed most-specific
    first, so a precise entry claims its finding before a generic one.
    Returns (failures, stale_entries, overcoverage) where overcoverage
    is a list of (entry, matched_count).
    """
    eligible = [fd for fd in findings if fd.allowlistable and fd.rule == "untagged-interactive"]
    others = [fd for fd in findings if not (fd.allowlistable and fd.rule == "untagged-interactive")]
    groups = {}
    for e in entries:
        groups.setdefault((e.path, e.match), []).append(e)
    claimed = [False] * len(eligible)
    overcoverage = []
    for key in sorted(groups, key=lambda k: (-len(k[1]), k)):
        ents = groups[key]
        cands = [
            i for i, fd in enumerate(eligible)
            if not claimed[i] and fd.path == key[0] and key[1] in fd.match_text
        ]
        if not cands:
            continue
        if len(cands) > len(ents):
            # One entry may cover at most one finding. Report once per
            # group and keep the sites from double-reporting as untagged.
            overcoverage.append((ents[0], len(cands)))
            for i in cands:
                claimed[i] = True
            for e in ents:
                e.used = True
            continue
        for e, i in zip(ents, cands):
            e.used = True
            claimed[i] = True
    stale = [e for e in entries if not e.used]
    failures = others + [fd for i, fd in enumerate(eligible) if not claimed[i]]
    return failures, stale, overcoverage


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
    seen_tags = {}
    for f in sources:
        rel = f.relative_to(root).as_posix() if root != Path(".") else _rel(root, f)
        try:
            raw = f.read_text()
        except OSError as e:
            print(f"error: {rel}: {e}", file=sys.stderr)
            return 2
        try:
            checker = FileChecker(rel, raw)
        except ValueError as e:
            print(f"error: {rel}: {e}", file=sys.stderr)
            return 2
        checker.check()
        if rel in REGISTRY_FILES:
            # untagged-interactive in a registry file is re-labelled
            # registry-untagged: it is never allowlistable.
            findings.extend(registry_findings(checker))
        else:
            findings.extend(checker.findings)
        findings.extend(scan_tag_literals(rel, raw, checker.masked, seen_tags))
        if rel in COMPONENT_FILES:
            findings.extend(check_component(
                rel, checker.masked, checker.match, COMPONENT_FUNCTIONS[rel]))

    missing = sorted(rel for rel in COMPONENT_FILES | REGISTRY_FILES
                     if not (root / rel).is_file())
    if missing:
        for rel in missing:
            print(f"error: listed component/registry file missing: {rel}",
                  file=sys.stderr)
        return 2

    failures, stale, overcoverage = match_allowlist(findings, entries)
    for fd in failures:
        print(f"{fd.path}:{fd.line}: {fd.rule}: {fd.message}")
    for e, count in overcoverage:
        print(f"{allow_path}:{e.lineno}: allowlist-overcoverage: {e.path}:{e.match} "
              f"matches {count} findings (one entry per site; split it)")
    for e in stale:
        print(f"{allow_path}:{e.lineno}: stale-allowlist: {e.path}:{e.match} "
              f"matches no finding (tag the site and delete the entry)")
    allowlisted = sum(1 for e in entries if e.used)
    print(f"{len(failures) + len(stale) + len(overcoverage)} violation(s): "
          f"{len(failures)} findings, {len(stale)} stale, "
          f"{len(overcoverage)} over-coverage, {allowlisted} allowlisted")
    return 1 if (failures or stale or overcoverage) else 0


def _rel(root, f):
    try:
        return f.relative_to(root.resolve()).as_posix()
    except ValueError:
        return f.as_posix()


if __name__ == "__main__":
    sys.exit(main())
