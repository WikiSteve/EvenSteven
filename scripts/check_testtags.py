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
  v1 format, one entry per line: ``untagged-interactive path:match # reason``.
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

  v2 format, one entry per site mapping::

      untagged-interactive <tagname> <fingerprint> [sites=N] [values=a,b] # reason

  ``tagname`` is a ``docs/remote-api/ui-catalog.json`` id (or an
  ``unmapped_<slug>`` baseline placeholder), or a single-hole template
  ``prefix{expr}suffix`` whose expanded names are listed by ``values=``.
  ``fingerprint`` is ``<function>|<kind>:<name>|<signature>`` - no file
  path and no line number, so moving a file does not invalidate it.
  ``sites=N`` declares that the entry covers N findings at the same
  fingerprint (mutually exclusive branches). Matching is a multiset:
  every tagged finding must carry the mapped tagname/template, and every
  ``sites`` slot must be consumed by a tagged or an untagged finding;
  surplus findings fail, surplus slots are stale. A tagged
  interpolation (``"prefix_${id}"``) or a non-literal tag without a
  mapping is ``unmapped-site-tagged``. Template expansions and tagnames
  are held to ``tag-format`` and global ``duplicate-tag`` uniqueness.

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
APPLIED_TAG_RE = re.compile(
    r'testTag\s*(?:\(\s*("(?:[^"\\]|\\.)*")|=\s*("(?:[^"\\]|\\.)*"|[A-Za-z_][\w.]*))')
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


# -- site fingerprints --------------------------------------------------
# A fingerprint identifies an interactive site without a file path or a
# line number, so a file move (#476) does not invalidate it:
#   <function>|<kind>:<name>|<signature>
FUN_ANY_RE = re.compile(r"\bfun\s+([A-Za-z_][\w.]*)\s*(?:<[^>{]*>)?\s*\(")
NAMED_ARG_RE = re.compile(r"\s*([A-Za-z_]\w*)\s*=")


def function_ranges(masked, match):
    """(name, start, end) for every ``fun``, nested ones included."""
    funcs = []
    opens = [i for i, ch in enumerate(masked) if ch == "{"]
    for m in FUN_ANY_RE.finditer(masked):
        popen = m.end() - 1
        if popen not in match:
            continue
        pclose = match[popen]
        j = pclose + 1
        while j < len(masked) and masked[j] in " \t\r\n":
            j += 1
        if j < len(masked) and masked[j] == "{":
            end = match[j]
        else:
            # Expression body: bounded by the enclosing brace block.
            end = len(masked) - 1
            best = None
            for o in opens:
                if o < m.start() < match[o]:
                    if best is None or match[o] < match[best]:
                        best = o
            if best is not None:
                end = match[best]
        funcs.append((m.group(1).rsplit(".", 1)[-1], m.start(), end))
    return funcs


@dataclass
class Finding:
    path: str
    line: int
    rule: str
    message: str
    match_text: str  # whitespace-free source-line token for allowlist
    allowlistable: bool = True
    fingerprint: str = None  # <function>|<kind>:<name>|<signature>
    tag: str = None  # normalised applied tag (literal or template)


@dataclass
class AllowEntry:
    rule: str
    reason: str
    lineno: int
    used: bool = field(default=False)
    # v1 format: `untagged-interactive path:match # reason`
    path: str = None
    match: str = None
    # v2 format: `untagged-interactive tagname fingerprint [sites=N]
    #             [values=a,b] # reason`
    tagname: str = None
    fingerprint: str = None
    sites: int = 1
    values: list = None


class FileChecker:
    def __init__(self, rel_path, text):
        self.rel_path = rel_path
        self.raw = text
        self.orig_lines = text.splitlines()
        self.masked = mask_kotlin(text)
        self.match = bracket_matches(self.masked)
        self.line_starts = [0] + [
            i + 1 for i, ch in enumerate(self.masked) if ch == "\n"
        ]
        self.parens = [i for i, ch in enumerate(self.masked) if ch == "("]
        self.funcs = function_ranges(self.masked, self.match)
        self.findings = []

    def line_of(self, pos):
        return bisect.bisect_right(self.line_starts, pos)

    def token_at(self, pos):
        line = self.line_of(pos)
        src = self.orig_lines[line - 1] if line - 1 < len(self.orig_lines) else ""
        # Whitespace-free, and '#' / ':' neutralised so the token can be
        # embedded unambiguously in an allowlist "path:match # reason" line.
        return re.sub(r"\s+", "", src).replace("#", "_").replace(":", "_")[:60]

    def function_at(self, pos):
        """Nearest enclosing named ``fun``; file stem at top level."""
        best = None
        for name, start, end in self.funcs:
            if start < pos < end and (
                    best is None or end - start < best[2] - best[1]):
                best = (name, start, end)
        return best[0] if best else Path(self.rel_path).stem

    def top_level_chunks(self, start, end):
        """Comma-separated argument chunks at bracket depth 0."""
        chunks = []
        depth = 0
        chunk_start = start
        for i in range(start, end):
            ch = self.masked[i]
            if ch in "({[":
                depth += 1
            elif ch in ")}]":
                depth -= 1
            elif ch == "," and depth == 0:
                chunks.append((chunk_start, i))
                chunk_start = i + 1
        chunks.append((chunk_start, end))
        return chunks

    @staticmethod
    def first_statement(text):
        first = re.split(r"[;\n]", text.strip())[0]
        return re.sub(r"\s+", "", first)[:32]

    def handler_signature(self, start, end):
        """Named handler args in source order, e.g. onClick=onTap."""
        parts = []
        for a, b in self.top_level_chunks(start, end):
            text = self.masked[a:b]
            m = NAMED_ARG_RE.match(text)
            if not m:
                continue
            name = m.group(1)
            if not name.startswith("on") and name != "label":
                continue
            value = text[m.end():].strip()
            if value.startswith("{"):
                inner = value[1:value.rfind("}")] if "}" in value else value[1:]
                value = "{" + self.first_statement(inner) + "}"
            else:
                value = re.sub(r"\s+", "", value)[:32]
            parts.append(f"{name}={value}")
        return ",".join(parts) if parts else None

    def fingerprint(self, pos, kind, start, end):
        sig = self.handler_signature(start, end)
        if sig is None:
            sig = re.sub(r"\s+", "", self.masked[start:end])[:40]
        return f"{self.function_at(pos)}|{kind}|{sig or '-'}"

    def applied_tag(self, start, end):
        """Normalised tag applied in masked[start:end], if any."""
        for m in APPLIED_TAG_RE.finditer(self.raw, start, end):
            # Comments/strings are blanked in the masked text: only a
            # code-level `testTag` identifier counts.
            if not self.masked.startswith("testTag", m.start()):
                continue
            literal = m.group(1) if m.group(1) is not None else m.group(2)
            if literal.startswith('"'):
                return normalise_tag(literal[1:-1])
            return "<" + re.sub(r"\s+", "", literal)[:32] + ">"
        return None

    def add(self, pos, message, kind, sig_region, tag):
        self.findings.append(Finding(
            self.rel_path, self.line_of(pos),
            "untagged-interactive" if tag is None else "tagged-site",
            message, self.token_at(pos),
            fingerprint=self.fingerprint(pos, kind, *sig_region),
            tag=tag))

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
            tag = self.applied_tag(opening + 1, close)
            if tag is None and TESTTAG_RE.search(args):
                tag = "<expr>"
            self.add(m.start(), f"{m.group(1)} without testTag",
                     f"call:{m.group(1)}", (opening + 1, close), tag)
        # clickable/combinedClickable modifiers: testTag must be in the
        # enclosing call's argument list (the modifier chain lives there).
        for m in CLICKABLE_RE.finditer(self.masked):
            name = re.match(r"\.(combinedClickable|clickable)", m.group(0)).group(1)
            kind = f"mod:{name}"
            # Signature region: the modifier's own args or lambda body.
            mod_open = m.end() - 1
            sig_region = (mod_open + 1, self.match[mod_open])
            opening = self.enclosing_call_open(m.start())
            if opening is None:
                tag = self.applied_tag(*sig_region)
                self.add(m.start(), "clickable outside any call without testTag",
                         kind, sig_region, tag)
                continue
            close = self.match[opening]
            args = self.masked[opening : close + 1]
            tag = self.applied_tag(opening + 1, close)
            if tag is None and TESTTAG_RE.search(args):
                tag = "<expr>"
            # Avoid double-counting when the enclosing call itself is
            # an interactive Button etc. already reported above at the
            # same site: clickable inside Modifier.testTag-less Button
            # args is one finding, keyed to the clickable token.
            self.add(m.start(), "clickable/combinedClickable without testTag",
                     kind, sig_region, tag)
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
    """Registry files: untagged -> non-allowlistable registry-untagged.

    Tagged sites stay in the list for the v2 mapping rules, but a
    registry file never consumes an allowlist entry.
    """
    out = []
    for fd in checker.findings:
        if fd.rule == "untagged-interactive":
            out.append(Finding(fd.path, fd.line, "registry-untagged",
                               f"{fd.message} (registry file: not allowlistable)",
                               fd.match_text, False))
        else:
            fd.allowlistable = False
            out.append(fd)
    return out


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


TAGNAME_RE = re.compile(r"^[a-z][a-z0-9_]*$")
FINGERPRINT_RE = re.compile(r"^[A-Za-z_]\w*\|(?:call|mod):\w+\|.*$")
TEMPLATE_RE = re.compile(r"\{([^{}]+)\}")


def parse_tagname(tagname, lineno, path):
    """Validate a v2 tagname: literal or single-hole ``prefix{expr}suffix``."""
    holes = TEMPLATE_RE.findall(tagname)
    if len(holes) > 1:
        raise ValueError(
            f"{path}:{lineno}: tagname {tagname!r} has more than one {{expr}} hole")
    if not holes:
        if not TAGNAME_RE.match(tagname):
            raise ValueError(
                f"{path}:{lineno}: tagname {tagname!r} must match ^[a-z][a-z0-9_]*$")
        return
    if not tag_format_ok(tagname):
        raise ValueError(
            f"{path}:{lineno}: tagname template {tagname!r} has invalid static parts")


def load_allowlist(path):
    """Parse v1 and v2 allowlist lines.

    v1: ``untagged-interactive path:match # reason``
    v2: ``untagged-interactive tagname fingerprint [sites=N] [values=a,b] # reason``
    """
    entries = []
    for lineno, raw in enumerate(path.read_text().splitlines(), 1):
        line = raw.strip()
        if not line or line.startswith("#"):
            continue
        if "#" not in line:
            raise ValueError(f"{path}:{lineno}: allowlist entry lacks '# reason'")
        head, reason = line.split("#", 1)
        parts = head.split()
        if not parts or not reason.strip():
            raise ValueError(f"{path}:{lineno}: malformed allowlist entry")
        rule = parts[0]
        if rule != "untagged-interactive":
            raise ValueError(f"{path}:{lineno}: unknown rule {rule!r}")
        # v1: exactly `path:match`.
        if len(parts) == 2 and ":" in parts[1]:
            fpath, match = parts[1].rsplit(":", 1)
            if not fpath or not match:
                raise ValueError(f"{path}:{lineno}: malformed allowlist entry")
            entries.append(AllowEntry(rule, reason.strip(), lineno,
                                      path=fpath, match=match))
            continue
        # v2: `tagname fingerprint [sites=N] [values=a,b]`.
        if len(parts) < 3:
            raise ValueError(f"{path}:{lineno}: malformed allowlist entry")
        tagname, fingerprint = parts[1], parts[2]
        parse_tagname(tagname, lineno, path)
        if not FINGERPRINT_RE.match(fingerprint):
            raise ValueError(
                f"{path}:{lineno}: fingerprint {fingerprint!r} must be "
                f"<function>|<kind>:<name>|<signature>")
        sites, values = 1, None
        for opt in parts[3:]:
            if opt.startswith("sites="):
                try:
                    sites = int(opt[len("sites="):])
                except ValueError:
                    sites = 0
                if sites < 1:
                    raise ValueError(
                        f"{path}:{lineno}: sites= must be a positive integer")
            elif opt.startswith("values="):
                values = [v for v in opt[len("values="):].split(",") if v]
                if not values:
                    raise ValueError(
                        f"{path}:{lineno}: values= must list at least one value")
                if "{" not in tagname:
                    raise ValueError(
                        f"{path}:{lineno}: values= requires a {{expr}} template tagname")
                for v in values:
                    if not re.fullmatch(r"[a-z0-9_]+", v):
                        raise ValueError(
                            f"{path}:{lineno}: value {v!r} must match [a-z0-9_]+")
            else:
                raise ValueError(f"{path}:{lineno}: unknown option {opt!r}")
        entries.append(AllowEntry(rule, reason.strip(), lineno, tagname=tagname,
                                  fingerprint=fingerprint, sites=sites,
                                  values=values))
    return entries


def template_values(entry):
    """Concrete names an entry's tagname stands for (template -> values)."""
    if entry.values is None:
        return [entry.tagname]
    return [TEMPLATE_RE.sub(v, entry.tagname) for v in entry.values]


def tag_matches(entry, tag):
    return tag == entry.tagname or tag in template_values(entry)


def match_v2(findings, entries):
    """Multiset match of v2 entries against findings by fingerprint.

    Each fingerprint group must balance: every ``sites`` slot is either a
    tagged finding carrying the mapped tagname/template or an untagged
    baseline site; surplus findings fail, surplus sites are stale.
    Returns (failures, stale_entries, baseline_sites).
    """
    groups = {}
    for e in entries:
        groups.setdefault(e.fingerprint, []).append(e)
    by_fp = {}
    for fd in findings:
        if fd.allowlistable and fd.fingerprint:
            by_fp.setdefault(fd.fingerprint, []).append(fd)
    failures = []
    stale = []
    stale_ids = set()
    baseline = 0
    for fp, ents in groups.items():
        cap = [e.sites for e in ents]
        fds = by_fp.get(fp, [])
        for fd in fds:
            if fd.tag is None:
                continue
            hit = None
            for i, e in enumerate(ents):
                if cap[i] > 0 and tag_matches(e, fd.tag):
                    hit = i
                    break
            if hit is None:
                failures.append(Finding(
                    fd.path, fd.line, "tag-mismatch",
                    f"tag {fd.tag!r} does not match the mapped tagname(s) "
                    f"{', '.join(sorted({e.tagname for e in ents}))}",
                    fd.match_text, False))
            else:
                cap[hit] -= 1
        for fd in fds:
            if fd.tag is not None:
                continue
            hit = None
            for i in range(len(ents)):
                if cap[i] > 0:
                    hit = i
                    break
            if hit is None:
                failures.append(fd)
            else:
                cap[hit] -= 1
                baseline += 1
        for i, e in enumerate(ents):
            if cap[i] > 0:
                stale.append(e)
                stale_ids.add(id(e))
            else:
                e.used = True
    mapped_fps = set(groups)
    for fd in findings:
        if not fd.allowlistable or not fd.fingerprint or fd.fingerprint in mapped_fps:
            continue
        if fd.tag is None:
            continue
        if "{" in fd.tag or fd.tag.startswith("<"):
            failures.append(Finding(
                fd.path, fd.line, "unmapped-site-tagged",
                f"tagged site {fd.tag!r} has no v2 mapping; map its "
                f"fingerprint {fd.fingerprint} in the allowlist",
                fd.match_text, False))
    for e in entries:
        if not e.used and id(e) not in stale_ids:
            stale.append(e)
    return failures, stale, baseline


def check_v2_names(entries, allow_path):
    """tag-format/duplicate over template expansions.

    A literal tagname is expected to equal the code literal it maps, so
    only expansions of declared templates are checked for uniqueness:
    a template must expand to distinct names.
    """
    findings = []
    names = {}
    for e in entries:
        if e.values is None:
            continue
        for name in template_values(e):
            if not TAGNAME_RE.match(name):
                findings.append(Finding(
                    str(allow_path), e.lineno, "tag-format",
                    f"v2 tagname expansion {name!r} must match ^[a-z][a-z0-9_]*$",
                    "", False))
                continue
            if name in names:
                findings.append(Finding(
                    str(allow_path), e.lineno, "duplicate-tag",
                    f"v2 tagname expansion {name!r} already mapped at "
                    f"{names[name]}", "", False))
            else:
                names[name] = f"{allow_path}:{e.lineno}"
    return findings


def match_allowlist(findings, entries):
    """Pair v1 allowlist entries with findings, one finding per entry.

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

    v2_entries = [e for e in entries if e.tagname is not None]
    v1_entries = [e for e in entries if e.tagname is None]
    failures, stale, baseline = match_v2(findings, v2_entries)
    failures.extend(check_v2_names(v2_entries, allow_path))
    v2_fps = {e.fingerprint for e in v2_entries}
    remaining = [fd for fd in findings
                 if fd.fingerprint not in v2_fps and fd.rule != "tagged-site"]
    v1_failures, v1_stale, overcoverage = match_allowlist(remaining, v1_entries)
    failures.extend(v1_failures)
    stale.extend(v1_stale)
    for fd in failures:
        print(f"{fd.path}:{fd.line}: {fd.rule}: {fd.message}")
    for e, count in overcoverage:
        print(f"{allow_path}:{e.lineno}: allowlist-overcoverage: {e.path}:{e.match} "
              f"matches {count} findings (one entry per site; split it)")
    for e in stale:
        if e.tagname is not None:
            print(f"{allow_path}:{e.lineno}: stale-allowlist: {e.tagname} "
                  f"{e.fingerprint} matches no surplus site "
                  f"(retag the site and update the entry)")
        else:
            print(f"{allow_path}:{e.lineno}: stale-allowlist: {e.path}:{e.match} "
                  f"matches no finding (tag the site and delete the entry)")
    allowlisted = sum(1 for e in entries if e.used)
    tag_names = sum(len(template_values(e)) for e in v2_entries)
    print(f"{len(failures) + len(stale) + len(overcoverage)} violation(s): "
          f"{len(failures)} findings, {len(stale)} stale, "
          f"{len(overcoverage)} over-coverage, {baseline} baseline sites, "
          f"{len(entries)} entries ({allowlisted} allowlisted), {tag_names} tag names")
    return 1 if (failures or stale or overcoverage) else 0


def _rel(root, f):
    try:
        return f.relative_to(root.resolve()).as_posix()
    except ValueError:
        return f.as_posix()


if __name__ == "__main__":
    sys.exit(main())
