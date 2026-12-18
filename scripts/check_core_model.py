#!/usr/bin/env python3
"""Boundary check for :core-model (#11 slice 1).

The module is a plain JVM library: it must never see Android/AndroidX, the
app's R class, SIP engines or app-layer packages. This is the lexical
counterpart of the compile-time boundary (android.jar is not on the
classpath).

Checks:
  1. source purity: no ^import android./androidx., org.evensteven.phone.R,
     @StringRes or R.string in core-model/src/main/kotlin/**/*.kt
  2. engine absence: no org.linphone, baresip, com.tutpro, LinphoneEngine or
     BaresipEngine
  3. app-layer absence: no org.evensteven.phone.{sip,telecom,service,data,
     routing,messaging,ui,push,network}
  4. build shape: java-library + kotlin.jvm, no com.android, project(,
     compose, linphone or .aar
  5. wiring: settings.gradle.kts includes :core-model; app/build.gradle.kts
     depends on it
  6. anti-resurrection: the moved whole-file models are gone from app's
     model package, CallLine.kt no longer declares CallLineId or
     SimLineDescriptor, and types moved out of UnifiedCall.kt
     (RecordState, LocalHoldState, CallOutcome, FavoriteContact,
     ConferenceLeg, UnifiedCallRecord, DeviceContact) and out of
     SipAccount.kt/UnifiedCall.kt as de-resourced enums (CallPhase,
     AudioRoute, ProviderPreset, MediaRelayPolicy; #11 slice 2), plus
     SipAccount/AccountStatus data classes and SignalingProxyType
     (from app's sip package), are declared in core-model and
     nowhere in app's model package
  7. persistence pins: CallLineId.storageKey prefix constants/expressions
     and golden keys (Sim, LegacySim, Sip), and the entry order of the
     settings-persisted enums (ListTapBehavior, DialpadCallButtonMode,
     DialpadSkin). Behavioural round-trip pins belong in :core-model JUnit
     tests; this checker is lexical by design.

Usage: python3 scripts/check_core_model.py [ROOT]
Exit: 0 = PASS, 1 = VIOLATION(s).
"""

import argparse
import re
import sys
from pathlib import Path

CORE = Path("core-model")
SRC = CORE / "src/main/kotlin"
BUILD = CORE / "build.gradle.kts"
APP_MODEL = Path("app/src/main/java/org/evensteven/phone/model")
MOVED_FILES = (
    "AudioCodec.kt",
    "SipCallStatsSnapshot.kt",
    "VoipMessage.kt",
    "CallerPresentation.kt",
)

# Types moved out of app's UnifiedCall.kt into core-model (same package).
MOVED_TYPES = (
    "RecordState",
    "LocalHoldState",
    "CallOutcome",
    "FavoriteContact",
    "ConferenceLeg",
    "UnifiedCallRecord",
    "DeviceContact",
    "CallPhase",
    "AudioRoute",
    "ProviderPreset",
    "MediaRelayPolicy",
    # Moved out of app's sip package (SignalingRoute.kt), not the model
    # package; the sip-package resurrection scan below covers its old home.
    "SignalingProxyType",
    "SipAccount",
    "AccountStatus",
)

# Entries stored by .name (SettingsRepository); order is part of the contract.
PERSISTED_ENUMS = {
    "ListTapBehavior": ["SMART_REMEMBER", "ALWAYS_SELECTED_LINE", "ALWAYS_ASK"],
    "DialpadCallButtonMode": ["SELECTED_LINE", "SIM_AND_SIP"],
    "DialpadSkin": ["MATERIAL_PILLS", "MINIMAL_FLAT", "CLASSIC_CIRCLES", "OUTLINE_OLED"],
    # Stored by .name in SipAccountRecords (preset via valueOf, encryption likewise).
    "ProviderPreset": [
        "LOCAL_PBX", "TAILSCALE_PBX", "Q_PBX", "LINPHONE", "VOIP_MS", "TELNYX",
        "TWILIO", "ONSIP", "CALLCENTRIC", "SIPGATE", "FRITZBOX", "OVH_TELECOM",
        "ZADARMA", "SIPNET", "MANGO_OFFICE", "BRASTEL", "CUSTOM",
    ],
    "SipMediaEncryption": ["NONE", "SRTP", "DTLS", "ZRTP"],
    # Stored by .name in SipAccountRecords (signalingProxyType field).
    "SignalingProxyType": ["NONE", "SOCKS5"],
}

# Pinned with canonical inputs: Sim("abc","de","f",0), LegacySim("comp","id"),
# Sip("acc-1").
STORAGE_GOLDENS = {
    "Sim": "sim2:3:abc2:de1:f1:0",
    "LegacySim": "sim:comp|id",
    "Sip": "sip:acc-1",
}

ENGINE_TOKENS = ("org.linphone", "baresip", "com.tutpro", "LinphoneEngine", "BaresipEngine")
APP_LAYER = re.compile(
    r"org\.evensteven\.phone\.(sip|telecom|service|data|routing|messaging|ui|push|network)\b"
)
BUILD_FORBIDDEN = ("com.android", "project(", "compose", "linphone", ".aar")


def source_files(root):
    return sorted((Path(root) / SRC).rglob("*.kt"))


def enum_entries(text, name):
    """Ordered entry names of `enum class name`, or None when absent."""
    m = re.search(rf"(?m)^enum class {re.escape(name)}\b[^{{]*\{{", text)
    if not m:
        return None
    depth, start, end = 0, m.end(), None
    for i in range(start, len(text)):
        c = text[i]
        if c == "{":
            depth += 1
        elif c == "}":
            if depth == 0:
                end = i
                break
            depth -= 1
    if end is None:
        return None
    entries = []
    for line in text[start:end].splitlines():
        # Entries sit at exactly 4-space indent; multi-line entry argument
        # lists (e.g. ProviderPreset) continue at 8 spaces and must not
        # terminate the scan. Comments and blank lines are skipped.
        em = re.match(r"^    ([A-Z][A-Z0-9_]*)\s*(?:\(|,|;|$)", line)
        if em:
            entries.append(em.group(1))
    return entries


def problems(root):
    """Return a list of boundary violations for the tree at root."""
    root = Path(root)
    out = []

    files = source_files(root)
    if not files:
        out.append(f"missing sources under {SRC}")
    for path in files:
        rel = path.relative_to(root)
        text = path.read_text(encoding="utf-8", errors="replace")
        for n, line in enumerate(text.splitlines(), 1):
            if re.match(r"^import\s+android\.", line):
                out.append(f"{rel}:{n}: Android import")
            if re.match(r"^import\s+androidx\.", line):
                out.append(f"{rel}:{n}: AndroidX import")
            if "org.evensteven.phone.R" in line:
                out.append(f"{rel}:{n}: app R reference")
            if "@StringRes" in line:
                out.append(f"{rel}:{n}: @StringRes")
            if "R.string" in line:
                out.append(f"{rel}:{n}: R.string")
        for token in ENGINE_TOKENS:
            if token in text:
                out.append(f"{rel}: engine reference {token!r}")
        m = APP_LAYER.search(text)
        if m:
            out.append(f"{rel}: app-layer reference {m.group(0)!r}")

    build_path = root / BUILD
    if not build_path.is_file():
        out.append(f"missing {BUILD}")
    else:
        build = build_path.read_text(encoding="utf-8")
        if "java-library" not in build:
            out.append("core-model build missing java-library")
        if "kotlin.jvm" not in build:
            out.append("core-model build missing kotlin.jvm")
        for bad in BUILD_FORBIDDEN:
            if bad in build:
                out.append(f"core-model build contains forbidden {bad!r}")

    settings = root / "settings.gradle.kts"
    if not settings.is_file() or '":core-model"' not in settings.read_text(encoding="utf-8"):
        out.append("settings.gradle.kts does not include :core-model")
    app_build = root / "app/build.gradle.kts"
    if not app_build.is_file() or 'project(":core-model")' not in app_build.read_text(encoding="utf-8"):
        out.append("app/build.gradle.kts does not depend on :core-model")

    for name in MOVED_FILES:
        if (root / APP_MODEL / name).exists():
            out.append(f"moved file still in app: {APP_MODEL / name}")
    callline = root / APP_MODEL / "CallLine.kt"
    if callline.is_file():
        text = callline.read_text(encoding="utf-8")
        for name in ("CallLineId", "SimLineDescriptor"):
            if re.search(rf"(?m)^(?:sealed class|data class|enum class) {name}\b", text):
                out.append(f"CallLine.kt still declares {name}")

    # Types moved out of UnifiedCall.kt (#11 leaf slice): declared in
    # core-model, never redeclared in app's model package.
    core_text = "\n".join(
        p.read_text(encoding="utf-8", errors="replace") for p in files
    )
    app_model_dir = root / APP_MODEL
    app_text = (
        "\n".join(
            p.read_text(encoding="utf-8", errors="replace")
            for p in sorted(app_model_dir.glob("*.kt"))
        )
        if app_model_dir.is_dir()
        else ""
    )
    for name in MOVED_TYPES:
        decl = rf"(?m)^(?:enum class|data class) {name}\b"
        if not re.search(decl, core_text):
            out.append(f"core-model no longer declares {name}")
        if re.search(decl, app_text):
            out.append(f"moved type still declared in app: {name}")

    # SignalingProxyType's former home is app's sip package, which the
    # model-package scan above does not cover.
    app_sip_dir = root / "app/src/main/java/org/evensteven/phone/sip"
    if app_sip_dir.is_dir():
        app_sip_text = "\n".join(
            p.read_text(encoding="utf-8", errors="replace")
            for p in sorted(app_sip_dir.rglob("*.kt"))
        )
        if re.search(r"(?m)^enum class SignalingProxyType\b", app_sip_text):
            out.append("moved type still declared in app sip package: SignalingProxyType")

    calllineid = root / SRC / "org/evensteven/phone/model/CallLineId.kt"
    if not calllineid.is_file():
        out.append("missing CallLineId.kt")
    else:
        text = calllineid.read_text(encoding="utf-8")
        consts = dict(re.findall(r'private const val (\w+) = "([^"]*)"', text))
        expected = {"SIM_PREFIX": "sim:", "SIM2_PREFIX": "sim2:", "SIP_PREFIX": "sip:", "SEP": "|"}
        for name, value in expected.items():
            if consts.get(name) != value:
                out.append(f"CallLineId.{name} changed: {consts.get(name)!r} != {value!r}")
        if 'get() = "$SIM_PREFIX$componentClassName$SEP$handleId"' not in text:
            out.append("CallLineId.LegacySim.storageKey expression changed")
        if 'get() = "$SIP_PREFIX$accountId"' not in text:
            out.append("CallLineId.Sip.storageKey expression changed")
        for fragment in (
            "append(SIM2_PREFIX)",
            "for (field in listOf(packageName, componentClassName, handleId, userId.toString()))",
            "append(field.length)",
            "append(':')",
            "append(field)",
        ):
            if fragment not in text:
                out.append(f"CallLineId.Sim.storageKey lost {fragment!r}")
        if all(consts.get(k) == v for k, v in expected.items()):
            computed = {
                "Sim": consts["SIM2_PREFIX"] + "".join(
                    f"{len(f)}:{f}" for f in ("abc", "de", "f", "0")
                ),
                "LegacySim": consts["SIM_PREFIX"] + "comp" + consts["SEP"] + "id",
                "Sip": consts["SIP_PREFIX"] + "acc-1",
            }
            for name, golden in STORAGE_GOLDENS.items():
                if computed[name] != golden:
                    out.append(f"CallLineId.{name} golden changed: {computed[name]!r} != {golden!r}")

    all_sources = "\n".join(p.read_text(encoding="utf-8", errors="replace") for p in files)
    for name, expected_entries in PERSISTED_ENUMS.items():
        entries = enum_entries(all_sources, name)
        if entries != expected_entries:
            out.append(f"{name} entries changed/reordered: {entries!r} != {expected_entries!r}")

    return out


def main(argv=None):
    ap = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    ap.add_argument("root", nargs="?", default=".", help="repository root")
    args = ap.parse_args(argv)
    found = problems(Path(args.root))
    for p in found:
        print("VIOLATION " + p)
    print(f"core-model-boundary: {len(found)} violation(s)")
    return 1 if found else 0


if __name__ == "__main__":
    sys.exit(main())
