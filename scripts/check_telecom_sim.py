#!/usr/bin/env python3
"""Boundary check for :telecom-sim (#17 slice).

The pure cellular lookup-guard policy is a plain JVM module: it must never
see Android Telecom, the app's R class, a SIP engine or app-layer packages.
`CellularCallManager`, `DefaultDialerHelper` and the InCallService stay in
`:app` as Android adapters; slices move only Android-free leaves (the
lookup guard, then the screening decision).

Checks:
  1. source purity: no forbidden imports (android.*, androidx.*,
     org.linphone.*, app-layer sip/service/data/ui/network/
     messaging/push/routing) in telecom-sim/src/main/kotlin/**/*.kt
  2. build shape: java-library + kotlin.jvm, no project dependencies at
     all, no com.android/compose/linphone/.aar
  3. wiring: settings.gradle.kts includes :telecom-sim;
     app/build.gradle.kts depends on it
  4. anti-resurrection: CallerIdentityLookupGuard.kt is gone from app's
     telecom package and `class CallerIdentityLookupGuard` is declared
     in :telecom-sim

Usage: python3 scripts/check_telecom_sim.py [ROOT]
Exit: 0 = PASS, 1 = VIOLATION(s).
"""

import argparse
import re
import sys
from pathlib import Path

CORE = Path("telecom-sim")
SRC = CORE / "src/main/kotlin"
BUILD = CORE / "build.gradle.kts"
APP_TELECOM = Path("app/src/main/java/org/evensteven/phone/telecom")
MOVED_FILES = ("CallerIdentityLookupGuard.kt", "CallScreeningDecision.kt", "CellularSnapshotComposer.kt", "CellularDtmf.kt", "CellularActionTarget.kt", "InCallBinding.kt", "CallContacts.kt", "ScreeningDuplicateGuard.kt", "ScreeningRespondOnce.kt", "CellularNotificationIdentity.kt", "CellularCallsSnapshot.kt", "CellularAudioAssertPolicy.kt", "ScreeningRoleAction.kt", "CellularCallModels.kt")
MOVED_DECLS = (
    "class CallerIdentityLookupGuard",
    "enum class CallScreeningDecision",
    "fun decideCallScreening",
    "object CellularSnapshotComposer",
    "data class CellularSnapshotComposition",
    "class CellularDtmf",
    "enum class CellularAction",
    "dispatchCellularAction(",
    "fun cellularActionUri",
    "class InCallBinding",
    "class CallContacts",
    "class ScreeningDuplicateGuard",
    "screenAndRespondOnce(",
    "data class CellularNotificationIdentity",
    "fun cellularNotificationIdentity(",
    "fun screeningCallKey(",
    "data class CellularCallsSnapshot",
    "fun mapTelecomPresentation(",
    "fun mapPhase(",
    "fun routeClass(",
    "fun mapRoute(",
    "fun supportedRoutes(",
    "enum class ScreeningRoleAction",
    "data class ScreeningRoleState",
    "fun decideScreeningRoleAction",
    "data class ResolvedContact",
    "data class LoggedAudioState",
    "fun presentationDecision(",
)
FORBIDDEN_IMPORT_PREFIXES = (
    "android.",
    "androidx.",
    "org.linphone.",
    "org.evensteven.phone.sip.",
    "org.evensteven.phone.service.",
    "org.evensteven.phone.data.",
    "org.evensteven.phone.ui.",
    "org.evensteven.phone.network.",
    "org.evensteven.phone.messaging.",
    "org.evensteven.phone.push.",
    "org.evensteven.phone.routing.",
)
IMPORT = re.compile(r"^\s*import\s+([\w.]+(?:\.\*)?)\s*(?:as\s+\w+)?\s*(?://.*)?$")


def source_files(root):
    return sorted((Path(root) / SRC).rglob("*.kt"))


def problems(root):
    """Return a list of boundary violations for the tree at root."""
    root = Path(root)
    out = []

    files = source_files(root)
    if not files:
        out.append(f"missing sources under {SRC}")
    texts = {}
    for path in files:
        rel = path.relative_to(root)
        text = path.read_text(encoding="utf-8", errors="replace")
        texts[rel] = text
        for n, line in enumerate(text.splitlines(), 1):
            m = IMPORT.match(line)
            if m:
                name = m.group(1)
                for prefix in FORBIDDEN_IMPORT_PREFIXES:
                    if name == prefix.rstrip(".") or name.startswith(prefix):
                        out.append(
                            f"{rel}:{n}: forbidden import {name!r} "
                            f"({prefix}* is outside the :telecom-sim boundary)"
                        )
                        break
            if "@StringRes" in line or "org.evensteven.phone.R" in line:
                out.append(f"{rel}:{n}: app R/@StringRes reference outside the :telecom-sim boundary")

    build_path = root / BUILD
    if not build_path.is_file():
        out.append(f"missing build file {BUILD}")
    else:
        build = build_path.read_text(encoding="utf-8", errors="replace")
        if "`java-library`" not in build or "kotlin.jvm" not in build:
            out.append(f"{BUILD}: build shape must be java-library + kotlin.jvm")
        for token in ("com.android", "compose", "linphone", ".aar"):
            if token in build:
                out.append(f"{BUILD}: forbidden build token {token!r}")
        for dep in re.findall(r'project\("([^"]+)"\)', build):
            if dep not in (":core-model", ":screening-core"):
                out.append(f"{BUILD}: forbidden project({dep!r}); only :core-model and :screening-core are allowed")

    settings = root / "settings.gradle.kts"
    if not settings.is_file() or ":telecom-sim" not in settings.read_text(encoding="utf-8", errors="replace"):
        out.append("settings.gradle.kts: missing :telecom-sim include")
    app_build = root / "app/build.gradle.kts"
    if not app_build.is_file() or 'implementation(project(":telecom-sim"))' not in app_build.read_text(encoding="utf-8", errors="replace"):
        out.append('app/build.gradle.kts: missing implementation(project(":telecom-sim")) app dependency')

    for name in MOVED_FILES:
        if (root / APP_TELECOM / name).is_file():
            out.append(f"{APP_TELECOM}/{name}: moved file still in app")
    joined = "\n".join(texts.values())
    for decl in MOVED_DECLS:
        if decl not in joined:
            out.append(f"{SRC}: missing declaration {decl!r}")

    return out


def main(argv=None):
    ap = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    ap.add_argument("root", nargs="?", default=".", metavar="ROOT")
    args = ap.parse_args(argv)
    found = problems(args.root)
    for line in found:
        print(line)
    print(f"telecom-sim-boundary: {len(found)} violation(s)")
    return 1 if found else 0


if __name__ == "__main__":
    sys.exit(main())
