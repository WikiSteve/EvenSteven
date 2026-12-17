#!/usr/bin/env python3
"""Release gate for carrier-SMS proof components (issue #38).

Fails when smsRoleProof carrier-messaging proof components leak into the
release/default build surface. Stdlib only.

Checks:
  (a) app/build.gradle.kts must not enable smsRoleProof by default (gate must
      default off/absent).
  (b) release app/src/main/AndroidManifest.xml must not declare SMS permissions
      (SEND_SMS, RECEIVE_SMS, READ_SMS, RECEIVE_WAP_PUSH) or smsRoleProof
      receiver/service/activity entry points.
  (c) smsRoleProof sources/modules must not be referenced outside a
      property-gated `if (smsRoleProof ...) { ... }` block in the build file.

Findings: path:line: rule: message
Exit: 0 clean, 1 findings, 2 usage/error.
"""

from __future__ import annotations

import argparse
import re
import sys
from pathlib import Path

BUILD = Path("app/build.gradle.kts")
MANIFEST = Path("app/src/main/AndroidManifest.xml")

SMS_PERMISSIONS = (
    "android.permission.SEND_SMS",
    "android.permission.RECEIVE_SMS",
    "android.permission.READ_SMS",
    "android.permission.RECEIVE_WAP_PUSH",
)

# Source/module tokens that must only appear inside an smsRoleProof-gated block.
# The property name itself and BuildConfig field names are handled separately.
SOURCE_TOKENS = (
    ":sms-inbound",
    ":sms-persistence",
    ":sms-provider",
    "src/smsRoleProof",
    "smsRoleProofImplementation",
    "smsRoleProofApi",
    "smsRoleProofRuntimeOnly",
    "smsRoleProofCompileOnly",
    ".smsroleproof",
    "smsRoleScope",
    'create("smsRoleProof")',
)


def _is_comment_line(stripped: str) -> bool:
    return stripped.startswith("//") or stripped.startswith("/*") or stripped.startswith("*")


def _line_findings(path: Path, line_no: int, rule: str, message: str) -> str:
    return f"{path.as_posix()}:{line_no}: {rule}: {message}"


def _read_text(root: Path, rel: Path) -> tuple[Path, str] | None:
    p = root / rel
    if not p.is_file():
        return None
    return p, p.read_text(encoding="utf-8")


def check_default_off(root: Path) -> list[str]:
    found = _read_text(root, BUILD)
    if found is None:
        return []
    path, text = found
    findings: list[str] = []
    for i, line in enumerate(text.splitlines(), 1):
        stripped = line.strip()
        if _is_comment_line(stripped):
            continue
        # Match the property definition for smsRoleProof.
        if not re.search(r"\bval\s+smsRoleProof\s*=", line):
            continue
        # Allowed: defaults off / absent via explicit falsey default.
        # Accept patterns that resolve to false when property is absent:
        #   .orNull == "true"
        #   .getOrElse("false") == "true" / toBoolean()
        #   .orElse("false").toBoolean()
        #   = false
        # Reject anything that makes the default true.
        defaults_on = False
        # = true / = "true"
        if re.search(r"=\s*true\s*$", stripped):
            defaults_on = True
        # getOrElse("true") / getOrElse(true)
        if re.search(r"""getOrElse\(\s*["']?true["']?\s*\)""", stripped, re.IGNORECASE):
            # getOrElse("true") means default is true.
            if re.search(r"""getOrElse\(\s*["']true["']\s*\)""", stripped, re.IGNORECASE) or re.search(
                r"""getOrElse\(\s*true\s*\)""", stripped
            ):
                defaults_on = True
        # orElse("true")
        if re.search(r"""orElse\(\s*["']true["']\s*\)""", stripped, re.IGNORECASE):
            defaults_on = True
        # orNull != "true"/"false" or == "false" inversions that default on
        if re.search(r"""orNull\s*!=\s*["']true["']""", stripped):
            defaults_on = True
        if re.search(r"""orNull\s*!=\s*["']false["']""", stripped):
            defaults_on = True
        if re.search(r"""orNull\s*==\s*["']false["']""", stripped):
            defaults_on = True
        # .get() without default (would fail absent, but not "default off") - treat as suspicious
        if re.search(r"""\.get\(\s*\)""", stripped) and "getOrElse" not in stripped and "orNull" not in stripped and "orElse" not in stripped:
            defaults_on = True

        # If it's not a recognized "default off" form, be conservative: flag unless it clearly compares to "true" with an absent-default source.
        recognized_off = bool(
            re.search(r"""orNull\s*==\s*["']true["']""", stripped)
            or re.search(r"""getOrElse\(\s*["']false["']\s*\)\s*==\s*["']true["']""", stripped, re.IGNORECASE)
            or re.search(r"""getOrElse\(\s*false\s*\)""", stripped)
            or re.search(r"""orElse\(\s*["']false["']\s*\)""", stripped, re.IGNORECASE)
            or re.search(r"""=\s*false\s*$""", stripped)
        )
        if defaults_on or not recognized_off:
            # Only flag if we positively detected default-on OR it's not a recognized safe form.
            # But avoid false positives on the known-good form.
            if defaults_on:
                findings.append(
                    _line_findings(
                        BUILD,
                        i,
                        "sms-proof-default-on",
                        "smsRoleProof property must default off (absent property must not enable proof components).",
                    )
                )
            elif not recognized_off:
                findings.append(
                    _line_findings(
                        BUILD,
                        i,
                        "sms-proof-default-ambiguous",
                        "smsRoleProof property gate must have an explicit default-off form (e.g. orNull == \"true\").",
                    )
                )
    return findings


def check_manifest(root: Path) -> list[str]:
    found = _read_text(root, MANIFEST)
    if found is None:
        return []
    path, text = found
    findings: list[str] = []
    for i, line in enumerate(text.splitlines(), 1):
        stripped = line.strip()
        if stripped.startswith("<!--") or stripped.startswith("-->"):
            # crude; also handled by comment block state below
            pass
        # Skip XML comments (simple single-line and block handling)
        # We'll do a lightweight block comment mask.
    # Block-comment-aware scan
    in_comment = False
    for i, line in enumerate(text.splitlines(), 1):
        s = line
        # handle block comments
        while True:
            if in_comment:
                end = s.find("-->")
                if end == -1:
                    s = ""
                    break
                s = s[end + 3:]
                in_comment = False
                continue
            start = s.find("<!--")
            if start == -1:
                break
            end = s.find("-->", start + 4)
            if end == -1:
                s = s[:start]
                in_comment = True
                break
            s = s[:start] + s[end + 3:]
        scan = s
        for perm in SMS_PERMISSIONS:
            if perm in scan:
                short = perm.rsplit(".", 1)[-1]
                findings.append(
                    _line_findings(
                        MANIFEST,
                        i,
                        "sms-manifest-permission",
                        f"release manifest must not declare SMS permission {short}.",
                    )
                )
        # smsRoleProof component entry points (receiver/service/activity/provider)
        if re.search(r"smsroleproof", scan, re.IGNORECASE):
            findings.append(
                _line_findings(
                    MANIFEST,
                    i,
                    "sms-manifest-component",
                    "release manifest must not declare smsRoleProof entry points.",
                )
            )
    return findings


def check_source_references(root: Path) -> list[str]:
    found = _read_text(root, BUILD)
    if found is None:
        return []
    path, text = found
    findings: list[str] = []
    lines = text.splitlines()

    # Track brace depth and whether we are inside an smsRoleProof-gated block.
    depth = 0
    gated_depths: list[int] = []  # depths at which a gated if was opened

    for i, line in enumerate(lines, 1):
        stripped = line.strip()
        if _is_comment_line(stripped):
            # Still track braces in a rough way? Comments shouldn't contain braces that matter,
            # but better to not count them.
            # Do not count braces in comment lines.
            pass
        else:
            opens = line.count("{")
            closes = line.count("}")

            # Detect entry into a gated block: if (smsRoleProof ...) { or if (...smsRoleProof...) {
            # We treat any if-block whose condition mentions smsRoleProof as a gated block.
            if re.search(r"\bif\s*\(.*\bsmsRoleProof\b.*\)\s*\{", stripped):
                gated_depths.append(depth)

            in_gated = any(depth > gd or (depth == gd and re.search(r"\bif\s*\(.*\bsmsRoleProof\b.*\)\s*\{", stripped)) for gd in gated_depths)
            # More precisely: inside if gated_depths not empty and current depth is > some gated depth,
            # or this is the if line itself opening the gate.
            inside_gated = len(gated_depths) > 0 and depth >= gated_depths[-1] and (
                depth > gated_depths[-1] or re.search(r"\bif\s*\(.*\bsmsRoleProof\b.*\)\s*\{", stripped)
            )
            # But need to handle nested gates correctly: use innermost.
            # Simpler: inside any gated block means depth > gated_depths[-1] (innermost) or on the opening line.
            if gated_depths:
                inside_gated = depth > gated_depths[-1] or (
                    depth == gated_depths[-1] and re.search(r"\bif\s*\(.*\bsmsRoleProof\b.*\)\s*\{", stripped)
                )
            else:
                inside_gated = False

            if not inside_gated:
                for token in SOURCE_TOKENS:
                    if token.lower() in stripped.lower():
                        findings.append(
                            _line_findings(
                                BUILD,
                                i,
                                "sms-proof-source-outside-gate",
                                f"smsRoleProof source/module reference ({token}) must be inside a property-gated if (smsRoleProof) block.",
                            )
                        )
                        break

            # Update depth after evaluating line (opens/closes on this line)
            # The if-line opens the block at current depth; body is at depth+1.
            depth += opens - closes

            # Pop gated blocks that have closed.
            while gated_depths and depth <= gated_depths[-1]:
                gated_depths.pop()
        # comment line: do not update depth / do not flag
    return findings


def check(root: Path) -> list[str]:
    findings: list[str] = []
    findings.extend(check_default_off(root))
    findings.extend(check_manifest(root))
    findings.extend(check_source_references(root))
    # dedupe while preserving order
    seen = set()
    out = []
    for f in findings:
        if f not in seen:
            seen.add(f)
            out.append(f)
    return out


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--root", default=".", help="Repository root to check (default: .)")
    args = parser.parse_args(argv)
    root = Path(args.root)
    if not root.exists():
        print(f"error: root does not exist: {root}", file=sys.stderr)
        return 2
    if not root.is_dir():
        print(f"error: root is not a directory: {root}", file=sys.stderr)
        return 2
    findings = check(root)
    for finding in findings:
        print(finding)
    if findings:
        print(f"{len(findings)} sms release-gate finding(s)", file=sys.stderr)
        return 1
    print("sms release gate: clean")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
