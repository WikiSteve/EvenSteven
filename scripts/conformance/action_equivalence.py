"""
action_equivalence.py — action-equivalence harness core (#489 conformance test 3).

Compares, for each catalog action, the result of performing it via the remote
API (es-remote CLI adapter) against the real finger equivalent (adb input tap at
node center derived from seen bounds), then compares resulting seen JSON
(normalized) and screenshot. Any disagreement is a bug (red cell).

Stdlib only. Python 3.
"""
from __future__ import annotations

import hashlib
import json
import subprocess
from dataclasses import dataclass, field
from typing import Any, Callable, Dict, List, Optional, Protocol, Sequence, Tuple, Union, runtime_checkable

# ---------------------------------------------------------------------------
# Volatile-key policy
# ---------------------------------------------------------------------------
# Keys stripped during normalization because they change between two captures
# taken seconds apart and are not part of action semantic effect.
# - capturedAtMs / timestampMs / tsMs / takenAtMs / exportedAtMs: capture clocks
# - revision: monotonic screen revision (changes on every mutation/capture)
# - latencyMs: transport/roundtrip timing
# - *duration* (any key containing "duration", case-insensitive): call/timer
#   durations legitimately advance between the two captures seconds apart, so a
#   difference there is not an API-vs-real-tap disagreement. Listed explicitly
#   by example: durationSec, durationMs, callDurationSec. (See FINDINGS.)
VOLATILE_EXACT_KEYS = {
    "capturedAtMs",
    "timestampMs",
    "tsMs",
    "revision",
    "exportedAtMs",
    "takenAtMs",
    "latencyMs",
}


def _is_volatile_key(key: str) -> bool:
    if key in VOLATILE_EXACT_KEYS:
        return True
    k = key.lower()
    # strip any key whose name contains "duration" (durationSec, durationMs, etc.)
    if "duration" in k:
        return True
    return False


# ---------------------------------------------------------------------------
# Protocols (duck-typed / typing.Protocol)
# ---------------------------------------------------------------------------
@runtime_checkable
class ApiTransport(Protocol):
    def seen(self, serial: str) -> dict:
        """Return the current seen JSON object for the device."""

    def act(self, serial: str, kind: str, ref: str, value: Any = None) -> dict:
        """Perform action. Returns wire response envelope {v,requestId,result|error}."""


@runtime_checkable
class AdbTransport(Protocol):
    def tap(self, serial: str, x: int, y: int) -> None:
        """Tap at (x,y)."""

    def screencap(self, serial: str) -> bytes:
        """Return PNG bytes from screencap."""

    def dump_ui(self, serial: str) -> str:
        """Return uiautomator xml dump (fallback evidence)."""


# A subprocess runner signature for injection/mocking: (argv, **kwargs) -> CompletedProcess-like
Runner = Callable[..., subprocess.CompletedProcess]


def _default_runner(argv: Sequence[str], **kwargs: Any) -> subprocess.CompletedProcess:
    return subprocess.run(argv, capture_output=True, text=True, check=False, **kwargs)


# ---------------------------------------------------------------------------
# CLI API transport adapter
# ---------------------------------------------------------------------------
class CliApiTransport:
    """
    Adapter over the es-remote CLI.

    CLI contract ASSUMPTIONS (W1 CLI not landed here; adjust this adapter only):
      A1. `seen` invocation:
          argv: [cli_path, "--serial", <serial>, "seen"]
          stdout: a single JSON object = the seen JSON (DTO-v2 root tree or wire
                  seenTree) OR a wire response envelope {"v":1,"requestId":...,
                  "result": <seen-object>}. This adapter accepts either.
      A2. `act` invocation:
          argv: [cli_path, "--serial", <serial>, "act", <ref>, <verb> [, <value>]]
          where <verb> is one of: tap, long_press, text, key, dtmf, swipe
          and <value> is present for text/key/dtmf (and omitted otherwise).
          stdout: JSON wire response envelope {"v":1,"requestId":"...",
                  "result": <actionResult>} on success OR
                  {"v":1,"requestId":"...","error":{code,message,...}} on failure.
      A3. Exit code is not relied on for semantics; JSON envelope is authoritative.
      A4. CLI prints JSON to stdout; stderr is diagnostic only.

    All argv construction goes through build_seen_argv/build_act_argv so the
    contract can be adjusted in one place when W1 lands.
    """

    def __init__(self, cli_path: str = "scripts/es-remote", runner: Optional[Runner] = None):
        self.cli_path = cli_path
        self.runner = runner or _default_runner

    # -- argv builders (single point of adjustment) --
    def build_seen_argv(self, serial: str) -> List[str]:
        return [self.cli_path, "--serial", serial, "seen"]

    def build_act_argv(self, serial: str, kind: str, ref: str, value: Any = None) -> List[str]:
        argv = [self.cli_path, "--serial", serial, "act", ref, kind]
        if value is not None:
            argv.append(str(value))
        return argv

    def _run_json(self, argv: Sequence[str]) -> dict:
        proc = self.runner(list(argv))
        out = (proc.stdout or "").strip()
        if not out:
            raise RuntimeError(
                f"CLI produced no stdout (rc={getattr(proc, 'returncode', None)}): {getattr(proc, 'stderr', '')!r}"
            )
        return json.loads(out)

    def seen(self, serial: str) -> dict:
        obj = self._run_json(self.build_seen_argv(serial))
        # Accept either bare seen object or wire response envelope with result.
        if isinstance(obj, dict) and "result" in obj and "nodes" not in obj and "children" not in obj:
            # envelope wrapping a seen result
            res = obj["result"]
            if isinstance(res, dict):
                return res
        return obj

    def act(self, serial: str, kind: str, ref: str, value: Any = None) -> dict:
        return self._run_json(self.build_act_argv(serial, kind, ref, value))


# ---------------------------------------------------------------------------
# Subprocess adb transport
# ---------------------------------------------------------------------------
class SubprocessAdbTransport:
    """Real adb transport. argv construction isolated for clarity/testability."""

    def __init__(self, adb: str = "adb", runner: Optional[Runner] = None):
        self.adb = adb
        self.runner = runner or _default_runner

    def build_tap_argv(self, serial: str, x: int, y: int) -> List[str]:
        return [self.adb, "-s", serial, "shell", "input", "tap", str(int(x)), str(int(y))]

    def build_text_argv(self, serial: str, text: str) -> List[str]:
        # Single-invocation form; only valid when the text needs one segment
        # (see _adb_text_segments). Raises ValueError otherwise.
        segments = _adb_text_segments(text)
        if len(segments) != 1:
            raise ValueError(
                "text needs multiple input-text invocations "
                f"({len(segments)} segments); use build_text_argvs()"
            )
        return [self.adb, "-s", serial, "shell", "input", "text", segments[0]]

    def build_text_argvs(self, serial: str, text: str) -> List[List[str]]:
        return [
            [self.adb, "-s", serial, "shell", "input", "text", segment]
            for segment in _adb_text_segments(text)
        ]

    def build_screencap_argv(self, serial: str) -> List[str]:
        return [self.adb, "-s", serial, "exec-out", "screencap", "-p"]

    def build_dump_ui_argv(self, serial: str) -> List[str]:
        # dump to device then cat; but simpler: uiautomator dump /dev/tty is not
        # portable. Use exec-out of the dump file via a shell command.
        return [self.adb, "-s", serial, "shell", "uiautomator", "dump", "/sdcard/_eq_uidump.xml", "&&", self.adb]

    def tap(self, serial: str, x: int, y: int) -> None:
        proc = self.runner(self.build_tap_argv(serial, x, y))
        if getattr(proc, "returncode", 0) != 0:
            raise RuntimeError(f"adb tap failed rc={proc.returncode}: {getattr(proc, 'stderr', '')}")

    def input_text(self, serial: str, text: str) -> None:
        for argv in self.build_text_argvs(serial, text):
            proc = self.runner(argv)
            if getattr(proc, "returncode", 0) != 0:
                raise RuntimeError(f"adb input text failed rc={proc.returncode}: {getattr(proc, 'stderr', '')}")

    def screencap(self, serial: str) -> bytes:
        # screencap is binary; default runner uses text=True which mangles bytes.
        # Use a direct subprocess call for binary.
        proc = subprocess.run(self.build_screencap_argv(serial), capture_output=True, check=False)
        if proc.returncode != 0:
            raise RuntimeError(f"adb screencap failed rc={proc.returncode}: {proc.stderr!r}")
        return proc.stdout

    def dump_ui(self, serial: str) -> str:
        # two-step: dump then cat
        dump = subprocess.run(
            [self.adb, "-s", serial, "shell", "uiautomator", "dump", "/sdcard/_eq_uidump.xml"],
            capture_output=True, text=True, check=False,
        )
        cat = subprocess.run(
            [self.adb, "-s", serial, "shell", "cat", "/sdcard/_eq_uidump.xml"],
            capture_output=True, text=True, check=False,
        )
        if cat.returncode != 0:
            # return whatever we got as evidence
            return (dump.stdout or "") + "\n" + (dump.stderr or "") + "\n" + (cat.stderr or "")
        return cat.stdout


def _adb_text_segments(text: str) -> List[str]:
    """Split text into `input text` segments that type exactly `text`.

    AOSP Input.sendText converts ONLY the two-char sequence "%s" to a
    space; a literal '%' is typed as-is and '%25' is typed literally as
    "%25" (there is no URL decoding). So: spaces encode as %s, a literal
    '%' passes through UNLESS followed by 's' — a literal "%s" would be
    mistyped as a space, so segments split right after that '%' (each
    segment is a separate invocation; a trailing '%' types literally).
    Shell-sensitive chars are backslash-escaped as before."""
    segments: List[str] = []
    out: List[str] = []
    i = 0
    while i < len(text):
        ch = text[i]
        if ch == '%' and i + 1 < len(text) and text[i + 1] == 's':
            out.append('%')
            segments.append(''.join(out))
            out = []
            i += 1  # '%' consumed; the 's' starts the next segment
            continue
        if ch == ' ':
            out.append('%s')
        elif ch in "\\'\"()&|;<>\t":
            out.append('\\' + ch)
        else:
            out.append(ch)
        i += 1
    segments.append(''.join(out))
    return segments


def _escape_adb_text(text: str) -> str:
    """Legacy single-string form: first segment only (see _adb_text_segments)."""
    return _adb_text_segments(text)[0]


# ---------------------------------------------------------------------------
# Normalization
# ---------------------------------------------------------------------------

def normalize_seen(seen: Any) -> Any:
    """
    Return a canonical comparable form of a seen JSON object.

    - Recursively strips volatile keys (see VOLATILE_EXACT_KEYS / _is_volatile_key).
    - Sorts dict keys (by returning a new dict in sorted-key order).
    - For node lists, keeps order (tree order is significant) but normalizes
      each node's contents recursively.
    - Supports both DTO-v2 nested root tree (children nested) and wire seenTree
      flat `nodes` list.
    """
    if isinstance(seen, dict):
        out: Dict[str, Any] = {}
        for k in sorted(seen.keys()):
            if _is_volatile_key(k):
                continue
            out[k] = normalize_seen(seen[k])
        return out
    if isinstance(seen, list):
        # Keep order (significant for tree / node lists). Normalize elements.
        return [normalize_seen(item) for item in seen]
    # primitives: str/int/float/bool/None
    return seen


# ---------------------------------------------------------------------------
# Bounds / node helpers
# ---------------------------------------------------------------------------
BoundsLike = Union[Dict[str, Any], Sequence[Any]]


def node_center(bounds: BoundsLike) -> Tuple[int, int]:
    """
    Compute center (x,y) from bounds. Supported forms:
      - dict {left, top, right, bottom}
      - dict {x, y, width, height}
      - list/tuple [left, top, right, bottom] (length 4)
    Returns integer (x,y) rounded to nearest int.
    Raises ValueError for unsupported/missing forms.
    """
    if isinstance(bounds, dict):
        if all(k in bounds for k in ("left", "top", "right", "bottom")):
            left = float(bounds["left"])
            top = float(bounds["top"])
            right = float(bounds["right"])
            bottom = float(bounds["bottom"])
            return (int(round((left + right) / 2.0)), int(round((top + bottom) / 2.0)))
        if all(k in bounds for k in ("x", "y", "width", "height")):
            x = float(bounds["x"])
            y = float(bounds["y"])
            w = float(bounds["width"])
            h = float(bounds["height"])
            return (int(round(x + w / 2.0)), int(round(y + h / 2.0)))
        raise ValueError(f"Unsupported bounds dict keys: {sorted(bounds.keys())!r}")
    if isinstance(bounds, (list, tuple)):
        if len(bounds) == 4:
            left, top, right, bottom = (float(v) for v in bounds)
            return (int(round((left + right) / 2.0)), int(round((top + bottom) / 2.0)))
        raise ValueError(f"Bounds list must have 4 elements [l,t,r,b], got len={len(bounds)}")
    raise ValueError(f"Unsupported bounds type: {type(bounds).__name__}")


def _node_matches_ref(node: dict, ref: str) -> bool:
    # DTO-v2 nodes may use testTag or nodeId; wire seenTree uses ref.
    for key in ("ref", "testTag", "nodeId", "id"):
        v = node.get(key)
        if v is not None and str(v) == ref:
            return True
    return False


def find_node(seen: Any, ref: str) -> Optional[dict]:
    """
    Find a node by ref in either:
      - DTO-v2 nested root tree (node has 'children' list, match on testTag/nodeId/ref)
      - wire seenTree flat form ({nodes: [...]}, match on ref)
    Returns the node dict or None.
    """
    if not isinstance(seen, dict):
        return None
    # Wire flat form: top-level "nodes" list of dicts
    nodes = seen.get("nodes")
    if isinstance(nodes, list):
        for n in nodes:
            if isinstance(n, dict) and _node_matches_ref(n, ref):
                return n
            # nodes might themselves be nested (defensive)
            found = _find_node_in_tree(n, ref)
            if found is not None:
                return found
    # DTO nested tree: the root itself may match, or search children recursively
    return _find_node_in_tree(seen, ref)


def _find_node_in_tree(node: Any, ref: str) -> Optional[dict]:
    if not isinstance(node, dict):
        return None
    if _node_matches_ref(node, ref):
        return node
    children = node.get("children")
    if isinstance(children, list):
        for child in children:
            found = _find_node_in_tree(child, ref)
            if found is not None:
                return found
    # Some DTOs may nest under "root"
    root = node.get("root")
    if isinstance(root, dict):
        found = _find_node_in_tree(root, ref)
        if found is not None:
            return found
    return None


def _extract_bounds(node: dict) -> Optional[Any]:
    b = node.get("bounds")
    if b is not None:
        return b
    # Some uiautomator-like nodes may carry boundsInScreen etc; not in schema, but defensive.
    for k in ("boundsInScreen", "boundsInParent", "rect"):
        if k in node:
            return node[k]
    return None


# ---------------------------------------------------------------------------
# Screenshot equivalence
# ---------------------------------------------------------------------------

def _sha256(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def screenshot_equivalent(a: bytes, b: bytes) -> Tuple[bool, Dict[str, Any]]:
    """
    Compare two screenshots.
    - Exact byte equality is the primary criterion.
    - If not byte-equal and PIL is available, decode and compare mean-abs-pixel-diff == 0.
    - Else byte equality only (limitation recorded).
    Returns (equal, info_dict).
    """
    ha = _sha256(a)
    hb = _sha256(b)
    info: Dict[str, Any] = {
        "api_sha256": ha,
        "real_sha256": hb,
        "api_bytes": len(a),
        "real_bytes": len(b),
        "method": "sha256",
        "equal": ha == hb,
    }
    if ha == hb:
        return True, info
    # Try PIL pixel comparison
    try:
        from PIL import ImageChops, ImageStat, Image  # type: ignore
        import io
        ia = Image.open(io.BytesIO(a)).convert("RGBA")
        ib = Image.open(io.BytesIO(b)).convert("RGBA")
        if ia.size != ib.size:
            info["method"] = "pil_pixel_diff"
            info["pixel_equal"] = False
            info["size_a"] = list(ia.size)
            info["size_b"] = list(ib.size)
            info["equal"] = False
            return False, info
        diff = ImageChops.difference(ia, ib)
        stat = ImageStat.Stat(diff)
        # mean absolute diff per channel
        mean_abs = sum(stat.mean) / len(stat.mean) if stat.mean else 0.0
        info["method"] = "pil_pixel_diff"
        info["mean_abs_pixel_diff"] = mean_abs
        info["pixel_equal"] = (mean_abs == 0.0)
        info["equal"] = bool(mean_abs == 0.0)
        return bool(mean_abs == 0.0), info
    except Exception as e:
        # PIL not available or decode failed: fall back to byte equality (False here)
        info["method"] = "sha256_only"
        info["pil_fallback_error"] = str(e)
        info["equal"] = False
        return False, info


# ---------------------------------------------------------------------------
# JSON diff helper
# ---------------------------------------------------------------------------

def first_diff_path(a: Any, b: Any, path: str = "$") -> Optional[str]:
    """
    Return the first JSON path where a and b differ, or None if equal.
    Dict key order does not matter (we compare by key sets / sorted keys).
    List order DOES matter (tree/node order significant).
    """
    if type(a) != type(b):
        # allow int/float numeric comparison? keep strict to avoid hiding bugs
        if isinstance(a, (int, float)) and isinstance(b, (int, float)) and not isinstance(a, bool) and not isinstance(b, bool):
            if a != b:
                return path
            return None
        return path
    if isinstance(a, dict):
        keys_a = list(a.keys())
        keys_b = list(b.keys())
        all_keys = sorted(set(keys_a) | set(keys_b))
        for k in all_keys:
            p = f"{path}.{k}"
            if k not in a:
                return p + " (missing in api)"
            if k not in b:
                return p + " (missing in real)"
            d = first_diff_path(a[k], b[k], p)
            if d is not None:
                return d
        return None
    if isinstance(a, list):
        if len(a) != len(b):
            return f"{path}[len:{len(a)}!={len(b)}]"
        for i, (ea, eb) in enumerate(zip(a, b)):
            d = first_diff_path(ea, eb, f"{path}[{i}]")
            if d is not None:
                return d
        return None
    # primitives
    if a != b:
        return path
    return None


# ---------------------------------------------------------------------------
# Core equivalence harness
# ---------------------------------------------------------------------------

class ActionEquivalenceError(RuntimeError):
    pass


def _is_error_envelope(resp: Any) -> bool:
    return isinstance(resp, dict) and "error" in resp and resp.get("error") is not None


def _error_code(resp: dict) -> Optional[str]:
    err = resp.get("error")
    if isinstance(err, dict):
        code = err.get("code")
        return str(code) if code is not None else None
    return None


def _perform_real_action(
    adb: AdbTransport,
    serial: str,
    action: Dict[str, Any],
    node: Optional[dict],
) -> Dict[str, Any]:
    """
    Perform the real-finger equivalent of an action via adb.
    Returns info dict describing what was done.
    verb behaviors:
      - tap/long_press: tap at node center (long_press real equivalent is also a
        tap here unless extended; documented limitation). For long_press we
        attempt adb shell input swipe x y x y duration if available via a
        dedicated method, else fall back to tap and record limitation.
      - text: tap the field first (to focus) then adb input text <value>.
        (Per spec: "Text actions via real path: adb input text (escape %) —
        represent verb=text real equivalent as tap field first then input text;
        document.")
      - key/dtmf: adb shell input keyevent / input text for dtmf digit. No node
        center tap needed; if node is given we ignore it.
    """
    verb = action.get("verb")
    ref = action.get("ref")
    value = action.get("value")
    info: Dict[str, Any] = {"verb": verb, "ref": ref}

    def _center_for_node() -> Tuple[int, int]:
        if node is None:
            raise ActionEquivalenceError(f"node not found for ref={ref!r}")
        bounds = _extract_bounds(node)
        if bounds is None:
            raise ActionEquivalenceError(f"node {ref!r} has no bounds")
        return node_center(bounds)

    if verb in ("tap",):
        x, y = _center_for_node()
        adb.tap(serial, x, y)
        info.update({"real_action": "tap", "x": x, "y": y})
        return info

    if verb in ("long_press",):
        x, y = _center_for_node()
        # Prefer a long_press method if transport provides it; else emulate via
        # swipe same-point (adb shell input swipe x y x y 800) if runner-based.
        if hasattr(adb, "long_press"):
            adb.long_press(serial, x, y)  # type: ignore[attr-defined]
            info.update({"real_action": "long_press", "x": x, "y": y})
        elif hasattr(adb, "swipe"):
            adb.swipe(serial, x, y, x, y, 800)  # type: ignore[attr-defined]
            info.update({"real_action": "swipe_long_press", "x": x, "y": y, "durationMs": 800})
        else:
            # Fallback: plain tap (limitation: not a true long press). Recorded.
            adb.tap(serial, x, y)
            info.update({"real_action": "tap_fallback_for_long_press", "x": x, "y": y,
                         "limitation": "no long_press/swipe on transport; used tap"})
        return info

    if verb in ("text", "text_input"):
        # Tap field first to focus, then input text.
        if node is not None:
            x, y = _center_for_node()
            adb.tap(serial, x, y)
            info.update({"focus_tap": {"x": x, "y": y}})
        if not hasattr(adb, "input_text"):
            raise ActionEquivalenceError("adb transport has no input_text method for text verb")
        adb.input_text(serial, "" if value is None else str(value))  # type: ignore[attr-defined]
        info.update({"real_action": "tap_then_input_text", "value": value})
        return info

    if verb in ("key",):
        keycode = value
        if keycode is None:
            raise ActionEquivalenceError("key verb requires value/keyCode")
        if hasattr(adb, "keyevent"):
            adb.keyevent(serial, str(keycode))  # type: ignore[attr-defined]
            info.update({"real_action": "keyevent", "keycode": keycode})
        elif hasattr(adb, "input_text") and str(keycode).upper() not in {
            "BACK", "ENTER", "DPAD_UP", "DPAD_DOWN", "DPAD_LEFT", "DPAD_RIGHT",
            "DPAD_CENTER", "ESCAPE", "TAB", "HOME",
        }:
            # Fallback for single-char keys: type them.
            adb.input_text(serial, str(keycode))  # type: ignore[attr-defined]
            info.update({"real_action": "input_text_fallback_for_key", "keycode": keycode})
        else:
            # Use adb shell input keyevent via runner if SubprocessAdbTransport-like
            if isinstance(adb, SubprocessAdbTransport):
                proc = subprocess.run(
                    [adb.adb, "-s", serial, "shell", "input", "keyevent", str(keycode)],
                    capture_output=True, text=True, check=False,
                )
                if proc.returncode != 0:
                    raise ActionEquivalenceError(f"adb keyevent failed: {proc.stderr!r}")
                info.update({"real_action": "adb_keyevent", "keycode": keycode})
            else:
                raise ActionEquivalenceError(f"no keyevent support on transport for key {keycode!r}")
        return info

    if verb in ("dtmf",):
        digit = value
        if digit is None:
            raise ActionEquivalenceError("dtmf verb requires value (digit)")
        # Real equivalent: tap the DTMF key on-screen if node provided, else keyevent.
        if node is not None:
            x, y = _center_for_node()
            adb.tap(serial, x, y)
            info.update({"real_action": "tap_dtmf", "x": x, "y": y, "digit": digit})
        else:
            # fallback: input text of the digit
            if hasattr(adb, "input_text"):
                adb.input_text(serial, str(digit))  # type: ignore[attr-defined]
                info.update({"real_action": "input_text_dtmf", "digit": digit})
            else:
                raise ActionEquivalenceError("dtmf with no node and no input_text")
        return info

    raise ActionEquivalenceError(f"unsupported verb: {verb!r}")


def run_equivalence(
    api: ApiTransport,
    adb: AdbTransport,
    serial: str,
    actions: Sequence[Dict[str, Any]],
    reset: Callable[[], Any],
) -> Dict[str, Any]:
    """
    Run action-equivalence for each action.

    actions: list of dicts {ref, verb: tap|text|key|dtmf, value?, setup?, expect_seen_change?: bool}
      - setup: optional callable invoked before this action's flow (after reset baseline is
        established by the flow itself) OR ignored if None. (kept for flexibility)
    reset: caller-supplied callable that restores device/app to the baseline state.

    Flow per action (per spec):
      reset(); s0=api.seen(); node=find_node(s0,ref) (if verb needs ref);
      api_result=api.act(...); s1=api.seen(); shot1=adb.screencap();
      reset() again to s0-equivalent state; perform real equivalent; s2=api.seen(); shot2=adb.screencap();
      verdict: PASS if normalize(s1)==normalize(s2) and screenshot_equivalent(shot1,shot2);
               FAIL with diff summary (first differing JSON path + screenshot hashes/sizes).
               ERROR on api.act error envelope or harness exception (recorded, no crash).

    Returns report dict:
      {serial, results:[{ref,verb,verdict,api_error?,json_equal,screenshot:{...}, first_diff_path?, ...}], passed, failed}
    """
    results: List[Dict[str, Any]] = []
    passed = 0
    failed = 0

    for action in actions:
        ref = action.get("ref")
        verb = action.get("verb")
        value = action.get("value")
        entry: Dict[str, Any] = {
            "ref": ref,
            "verb": verb,
            "value": value,
            "verdict": None,
        }
        try:
            # --- API path ---
            reset()
            s0 = api.seen(serial)
            node = find_node(s0, ref) if ref is not None else None
            if ref is not None and verb in ("tap", "long_press", "text", "text_input", "dtmf", "swipe") and node is None:
                entry["verdict"] = "ERROR"
                entry["api_error"] = {"code": "REF_NOT_FOUND_LOCALLY", "message": f"ref {ref!r} not found in seen"}
                entry["json_equal"] = None
                entry["screenshot"] = None
                results.append(entry)
                failed += 1
                continue

            api_result = api.act(serial, verb, ref, value)
            entry["api_response"] = api_result
            if _is_error_envelope(api_result):
                entry["verdict"] = "ERROR"
                entry["api_error"] = api_result.get("error")
                entry["api_error_code"] = _error_code(api_result)
                entry["json_equal"] = None
                entry["screenshot"] = None
                results.append(entry)
                failed += 1
                continue

            s1 = api.seen(serial)
            shot1 = adb.screencap(serial)

            # --- Real path ---
            reset()
            # After reset, re-read seen to locate node for real tap (bounds may be identical,
            # but we re-find to be honest; use s0-equivalent baseline).
            s0b = api.seen(serial)
            node_real = find_node(s0b, ref) if ref is not None else node
            if ref is not None and verb in ("tap", "long_press", "text", "text_input", "dtmf", "swipe") and node_real is None:
                entry["verdict"] = "ERROR"
                entry["api_error"] = {"code": "REF_NOT_FOUND_LOCALLY_REAL", "message": f"ref {ref!r} not found in seen after reset"}
                entry["json_equal"] = None
                entry["screenshot"] = None
                results.append(entry)
                failed += 1
                continue

            real_info = _perform_real_action(adb, serial, action, node_real)
            entry["real_action"] = real_info
            s2 = api.seen(serial)
            shot2 = adb.screencap(serial)

            # --- Compare ---
            n1 = normalize_seen(s1)
            n2 = normalize_seen(s2)
            json_equal = (n1 == n2)
            diff_path = None if json_equal else first_diff_path(n1, n2)
            shot_equal, shot_info = screenshot_equivalent(shot1, shot2)

            entry["json_equal"] = json_equal
            entry["first_diff_path"] = diff_path
            entry["screenshot"] = shot_info
            # include small normalized hashes for evidence without dumping whole seen
            entry["normalized_api_sha256"] = _sha256(json.dumps(n1, sort_keys=True, separators=(",", ":")).encode("utf-8"))
            entry["normalized_real_sha256"] = _sha256(json.dumps(n2, sort_keys=True, separators=(",", ":")).encode("utf-8"))

            if json_equal and shot_equal:
                entry["verdict"] = "PASS"
                passed += 1
            else:
                entry["verdict"] = "FAIL"
                # diff summary
                summary_parts = []
                if not json_equal:
                    summary_parts.append(f"json differs at {diff_path}")
                if not shot_equal:
                    summary_parts.append(
                        f"screenshot differs (api={shot_info.get('api_sha256')[:12]} real={shot_info.get('real_sha256')[:12]} method={shot_info.get('method')})"
                    )
                entry["diff_summary"] = "; ".join(summary_parts)
                failed += 1

        except Exception as e:
            # Harness must not crash on action errors; record as ERROR.
            entry["verdict"] = "ERROR"
            entry["api_error"] = {"code": "HARNESS_EXCEPTION", "message": f"{type(e).__name__}: {e}"}
            entry.setdefault("json_equal", None)
            entry.setdefault("screenshot", None)
            failed += 1

        results.append(entry)

    return {
        "serial": serial,
        "results": results,
        "passed": passed,
        "failed": failed,
        "total": len(results),
    }
