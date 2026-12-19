#!/usr/bin/env bash
# real_tap_pass.sh - EvenSteven #489 W6 real-tap UI pass.
#
# Steve 22:25Z: the API does not replace real UI testing. This script drives the
# UI ONLY with `adb shell input tap/swipe/text/keyevent`; `uiautomator dump` and
# `screencap` provide the UI truth; `es-remote seen` is used ONLY to cross-check
# what the API reports against the real UI. No `es-remote act` in the driving path.
#
# Usage:
#   SERIAL=100.109.232.73:5555 \
#   ES_REMOTE_CLI='python3 /path/to/EvenSteven489/scripts/es-remote' \
#   OUTDIR=./realtap-out ./real_tap_pass.sh
#
# Env:
#   SERIAL               (required) adb serial of the owned handset
#   OUTDIR               artifact dir (default ./realtap-out-<utc>)
#   ES_REMOTE_CLI        es-remote command prefix (default: es-remote)
#   ES_REMOTE_KEY_ID     signing key id (default rc-integrate-cli)
#   ES_REMOTE_EXTRA_ARGS extra args before `seen` (e.g. '--port 5555')
#   ADB                  adb binary (default adb)
#   APP_PKG / APP_ACTIVITY  app under test
#   DIAL_NUMBER          digits tapped on the keypad (default 5550100, lab range)
#   STRICT_SEEN          1 (default): seen failure = FAIL; 0: downgrade to WARN
#   SETTLE_TRIES/SETTLE_SLEEP  wait-loop tuning
#   KEEP_GOING           1: run later flows after a failure (default 0 = stop)
#
# Safety: refuses emergency-looking numbers, refuses when a call is active or
# the emergency dialer is up, never taps call/answer/hangup controls, restores
# any toggled setting, never reboots/wipes/uninstalls.
#
# Design-only deliverable: run at install time on an owned device.
set -u

SERIAL="${SERIAL:-}"
OUTDIR="${OUTDIR:-./realtap-out-$(date -u +%Y%m%dT%H%M%SZ)}"
ES_REMOTE_CLI="${ES_REMOTE_CLI:-${ES_REMOTE:-es-remote}}"
ES_REMOTE_KEY_ID="${ES_REMOTE_KEY_ID:-rc-integrate-cli}"
ES_REMOTE_EXTRA_ARGS="${ES_REMOTE_EXTRA_ARGS:-}"
ADB="${ADB:-adb}"
APP_PKG="${APP_PKG:-org.evensteven.phone}"
APP_ACTIVITY="${APP_ACTIVITY:-$APP_PKG/.ui.MainActivity}"
DIAL_NUMBER="${DIAL_NUMBER:-5550100}"
STRICT_SEEN="${STRICT_SEEN:-1}"
SETTLE_TRIES="${SETTLE_TRIES:-10}"
SETTLE_SLEEP="${SETTLE_SLEEP:-0.5}"
KEEP_GOING="${KEEP_GOING:-0}"

mkdir -p "$OUTDIR" || { echo "cannot create OUTDIR $OUTDIR" >&2; exit 2; }
LOG="$OUTDIR/run.log"
SUMMARY="$OUTDIR/summary.txt"
UIPARSE="$OUTDIR/uiparse.py"
: > "$LOG"
: > "$SUMMARY"

say() { printf '%s\n' "$*"; printf '%s\n' "$*" >> "$LOG"; }
die()  { say "ERROR: $*"; exit 2; }
refuse() { say "REFUSED: $*"; exit 2; }

if [ "${1:-}" = "--help" ] || [ "${1:-}" = "-h" ]; then
  sed -n '2,40p' "$0"
  exit 0
fi

timeout_cmd() {
  if command -v timeout >/dev/null 2>&1; then timeout 45 "$@"; else "$@"; fi
}
adb_() { timeout_cmd "$ADB" -s "$SERIAL" "$@"; }

command -v python3 >/dev/null 2>&1 || die "python3 is required for the uiautomator helper"
command -v "$ADB" >/dev/null 2>&1 || die "adb not found ($ADB)"
[ -n "$SERIAL" ] || die "SERIAL is required (adb serial of the owned handset)"
case "$SERIAL" in -*|*" "*) refuse "SERIAL '$SERIAL' is not a sane adb serial" ;; esac

# ---------------------------------------------------------------------------
# Emergency-number guard. The script must never be able to dial emergency.
# ---------------------------------------------------------------------------
EMERGENCY_RE='^(911|112|110|118|119|120|122|123|124|125|127|128|129|130|131|132|133|134|135|136|137|138|139|140|141|142|144|145|146|147|148|149|150|151|152|153|154|155|156|157|158|159|160|161|162|163|164|165|166|167|168|169|170|171|172|173|174|175|176|177|178|180|181|182|183|184|185|186|187|188|189|190|191|192|193|194|195|196|197|198|199|100|101|102|103|104|105|106|107|108|109|999|991|993|997|987|988|933|08|000)$'
assert_safe_number() {
  case "$DIAL_NUMBER" in
    *[!0-9]*|"") refuse "DIAL_NUMBER must be digits only (got '$DIAL_NUMBER')" ;;
  esac
  if printf '%s' "$DIAL_NUMBER" | grep -Eq "$EMERGENCY_RE"; then
    refuse "DIAL_NUMBER '$DIAL_NUMBER' is an emergency/service number"
  fi
  case "$DIAL_NUMBER" in
    *911*|*112*) refuse "DIAL_NUMBER '$DIAL_NUMBER' contains an emergency fragment" ;;
  esac
  if ! printf '%s' "$DIAL_NUMBER" | grep -Eq '^555[0-9]{4}$'; then
    refuse "DIAL_NUMBER '$DIAL_NUMBER' is outside the NANP 555-01xx lab range"
  fi
}
assert_safe_number

# ---------------------------------------------------------------------------
# Call-state guard (dumpsys is allowed for safety checks only, never to drive).
# ---------------------------------------------------------------------------
call_state_guard() {
  local phase="$1" telecom tel
  telecom=$(adb_ shell dumpsys telecom 2>/dev/null || true)
  if printf '%s' "$telecom" | grep -Eqi 'isEmergency[^a-z]*(true)|mIsEmergencyCall[^a-z]*(true)'; then
    refuse "$phase: emergency call state detected"
  fi
  if printf '%s' "$telecom" | grep -Eq 'state: (ACTIVE|RINGING|DIALING|CONNECTING|HOLDING|DISCONNECTING|ANSWERED|AUDIO_PROCESSING|SIMULATED_RINGING)'; then
    refuse "$phase: a call is active/ringing on $SERIAL - end it before running"
  fi
  tel=$(adb_ shell dumpsys telephony.registry 2>/dev/null | grep -m1 -o 'mCallState=[0-9]' || true)
  case "$tel" in
    mCallState=1|mCallState=2) refuse "$phase: telephony $tel (ringing/offhook)" ;;
  esac
}

# Poll until the device answers; serial must be an authorized adb device.
if ! adb_ get-state >/dev/null 2>&1; then
  die "adb cannot reach $SERIAL (get-state failed)"
fi
[ "$(adb_ get-state 2>/dev/null | tr -d '\r')" = "device" ] || die "$SERIAL is not in 'device' state"
call_state_guard "preflight"

SCREEN_W=720; SCREEN_H=1560
wm_size=$(adb_ shell wm size 2>/dev/null | tr -d '\r' | grep -oE '[0-9]+x[0-9]+' | tail -1)
if [ -n "$wm_size" ]; then
  SCREEN_W=${wm_size%x*}; SCREEN_H=${wm_size#*x}
fi
case "$SCREEN_W$SCREEN_H" in *[!0-9]*|"") SCREEN_W=720; SCREEN_H=1560 ;; esac
KEYPAD_Y_MIN=$((SCREEN_H / 3))
say "device=$SERIAL screen=${SCREEN_W}x${SCREEN_H} outdir=$OUTDIR"

# ---------------------------------------------------------------------------
# es-remote (cross-check only). Supports a multi-word command prefix.
# ---------------------------------------------------------------------------
seen_configured() {
  local first second
  first=${ES_REMOTE_CLI%% *}
  command -v "$first" >/dev/null 2>&1 || return 1
  if [ "$first" != "$ES_REMOTE_CLI" ]; then
    second=${ES_REMOTE_CLI#* }; second=${second%% *}
    case "$second" in
      -*) : ;;
      *) [ -e "$second" ] || return 1 ;;
    esac
  fi
  return 0
}
if seen_configured; then SEEN_MODE=on; else
  SEEN_MODE=skip
  say "WARN: es-remote not available ($ES_REMOTE_CLI) - cross-check will be SKIP"
fi
run_seen() {
  # shellcheck disable=SC2086
  timeout_cmd $ES_REMOTE_CLI --serial "$SERIAL" --key-id "$ES_REMOTE_KEY_ID" $ES_REMOTE_EXTRA_ARGS seen
}

# ---------------------------------------------------------------------------
# Embedded stdlib helper: uiautomator XML parsing + seen JSON cross-check.
# ---------------------------------------------------------------------------
cat > "$UIPARSE" <<'PY_HELPER'
#!/usr/bin/env python3
"""uiparse.py - stdlib helper for real_tap_pass.sh (uiautomator XML, seen JSON)."""
import argparse
import json
import re
import sys
import xml.etree.ElementTree as ET

BOUNDS_RE = re.compile(r'\[(-?\d+),(-?\d+)\]\[(-?\d+),(-?\d+)\]')
TAB_LABELS = {'favorites': 'Favorites', 'recents': 'Recents',
              'contacts': 'Contacts', 'messages': 'Messages'}


def parse_bounds(s):
    m = BOUNDS_RE.search(s or '')
    return tuple(int(v) for v in m.groups()) if m else (0, 0, 0, 0)


def load_nodes(path):
    root = ET.parse(path).getroot()
    out = []

    def walk(el):
        l, t, r, b = parse_bounds(el.get('bounds'))
        if r > l and b > t:
            out.append({
                'id': el.get('resource-id') or '',
                'text': el.get('text') or '',
                'desc': el.get('content-desc') or '',
                'cls': el.get('class') or '',
                'clickable': el.get('clickable') == 'true',
                'checked': el.get('checked'),
                'checkable': el.get('checkable') == 'true',
                'selected': el.get('selected') == 'true',
                'enabled': el.get('enabled') != 'false',
                'bounds': (l, t, r, b),
                'area': (r - l) * (b - t),
            })
        for child in el:
            walk(child)

    walk(root)
    return out


def add_selector_args(p):
    p.add_argument('--id', action='append', default=[])
    p.add_argument('--id-regex', action='append', default=[])
    p.add_argument('--text', action='append', default=[])
    p.add_argument('--text-regex', action='append', default=[])
    p.add_argument('--text-contains', action='store_true')
    p.add_argument('--desc', action='append', default=[])
    p.add_argument('--desc-regex', action='append', default=[])
    p.add_argument('--desc-contains', action='store_true')
    p.add_argument('--clickable', action='store_true')
    p.add_argument('--selected', action='store_true')
    p.add_argument('--checked', choices=['true', 'false'])
    p.add_argument('--min-area', type=int, default=0)
    p.add_argument('--y-min', type=int)
    p.add_argument('--y-max', type=int)
    p.add_argument('--index', type=int, default=0)


def node_matches(n, a):
    if a.clickable and not n['clickable']:
        return None
    if a.selected and not n['selected']:
        return None
    if a.checked is not None and n['checked'] != a.checked:
        return None
    if n['area'] < a.min_area:
        return None
    cy = (n['bounds'][1] + n['bounds'][3]) // 2
    if a.y_min is not None and cy < a.y_min:
        return None
    if a.y_max is not None and cy > a.y_max:
        return None
    score = 0
    hit = False
    for v in a.id:
        if n['id'] == v:
            hit = True
            score = max(score, 100)
    for v in a.id_regex:
        if re.search(v, n['id']):
            hit = True
            score = max(score, 90)
    for v in a.desc:
        if (v in n['desc']) if a.desc_contains else (n['desc'] == v):
            hit = True
            score = max(score, 70)
    for v in a.desc_regex:
        if re.search(v, n['desc']):
            hit = True
            score = max(score, 65)
    for v in a.text:
        if (v in n['text']) if a.text_contains else (n['text'] == v):
            hit = True
            score = max(score, 50)
    for v in a.text_regex:
        if re.search(v, n['text']):
            hit = True
            score = max(score, 45)
    if not hit:
        return None
    if n['clickable']:
        score += 20
    return score


def find_nodes(nodes, a):
    scored = []
    for n in nodes:
        s = node_matches(n, a)
        if s is not None:
            scored.append((s, n))
    scored.sort(key=lambda sn: (-sn[0], -sn[1]['area'],
                               sn[1]['bounds'][1], sn[1]['bounds'][0]))
    return [n for _, n in scored]


def fmt(n):
    l, t, r, b = n['bounds']
    return ('MATCH id=%r text=%r desc=%r bounds=[%d,%d][%d,%d] '
            'center_x=%d center_y=%d checked=%s clickable=%s area=%d'
            % (n['id'], n['text'], n['desc'], l, t, r, b,
               (l + r) // 2, (t + b) // 2, n['checked'], n['clickable'], n['area']))


def load_seen(path):
    with open(path, 'r', encoding='utf-8') as f:
        raw = json.load(f)

    def tree(d):
        return isinstance(d, dict) and any(k in d for k in
                                          ('screen', 'tab', 'dialogStack', 'nodes'))

    if tree(raw):
        return raw
    if isinstance(raw, dict):
        for k in ('result', 'seen', 'data', 'tree', 'payload'):
            if tree(raw.get(k)):
                return raw[k]
    return raw


def seen_texts(seen):
    out = []

    def walk(n):
        if not isinstance(n, dict):
            return
        for k in ('text', 'value', 'contentDescription'):
            v = n.get(k)
            if isinstance(v, str) and v:
                out.append(v)
        for c in n.get('children') or []:
            walk(c)

    for n in (seen.get('nodes') or []) if isinstance(seen, dict) else []:
        walk(n)
    return out


def crosscheck(a):
    seen = load_seen(a.seen)
    nodes = load_nodes(a.xml)
    ids = {n['id'] for n in nodes if n['id']}
    texts = {n['text'] for n in nodes if n['text']}
    descs = {n['desc'] for n in nodes if n['desc']}
    checks = []

    def check(cond, msg):
        checks.append(('ok' if cond else 'MISMATCH', msg))

    if not isinstance(seen, dict) or not any(k in seen for k in ('screen', 'tab', 'dialogStack')):
        check(False, 'seen JSON shape not recognised (no screen/tab/dialogStack)')
        ds = []
        tab = None
        scr = ''
    else:
        scr = seen.get('screen') or ''
        tab = seen.get('tab')
        ds = seen.get('dialogStack') or []
        ds = [d if isinstance(d, str) else json.dumps(d) for d in ds]
        if a.screen_substr:
            check(any(s in scr for s in a.screen_substr),
                  'seen.screen %r contains one of %r' % (scr, a.screen_substr))
        if a.tab_any:
            check(tab in TAB_LABELS, 'seen.tab %r is a known main tab' % (tab,))
            if tab in TAB_LABELS:
                label = TAB_LABELS[tab]
                check(label in texts or ('main_tab_%s' % tab) in ids,
                      'dump shows tab label %r or id main_tab_%s' % (label, tab))
        if a.tab_exact:
            check(tab == a.tab_exact, 'seen.tab %r == expected %r' % (tab, a.tab_exact))
            label = TAB_LABELS.get(a.tab_exact)
            if label:
                check(label in texts or ('main_tab_%s' % a.tab_exact) in ids,
                      'dump shows tab label %r' % label)
        for rx in a.dialog_regex:
            check(any(re.search(rx, d) for d in ds),
                  'seen.dialogStack %r has entry matching /%s/' % (ds, rx))
        if a.dialog_absent:
            check(not ds, 'seen.dialogStack empty (actual %r)' % (ds,))
        if a.seen_digits_contains:
            joined = ''.join(re.sub(r'\D', '', t) for t in seen_texts(seen))
            check(a.seen_digits_contains in joined,
                  'seen node texts contain digits %r' % a.seen_digits_contains)

    for group in a.dump_any:
        found = None
        for tok in group.split('|'):
            kind, _, val = tok.partition(':')
            if kind == 'id' and val in ids:
                found = tok
            elif kind == 'idre' and any(re.search(val, i) for i in ids):
                found = tok
            elif kind == 'text' and val in texts:
                found = tok
            elif kind == 'textre' and any(re.search(val, t) for t in texts):
                found = tok
            elif kind == 'desc' and val in descs:
                found = tok
            elif kind == 'descre' and any(re.search(val, d) for d in descs):
                found = tok
            if found:
                break
        check(found is not None, 'dump has any of [%s]%s' % (group, '' if found else ' -> none'))

    for st, msg in checks:
        print('  %-8s %s' % (st, msg))
    ok = all(st == 'ok' for st, _ in checks)
    print('CROSSCHECK %s %s' % (a.label, 'PASS' if ok else 'FAIL'))
    return 0 if ok else 1


def main():
    ap = argparse.ArgumentParser(prog='uiparse.py')
    sub = ap.add_subparsers(dest='cmd', required=True)

    p = sub.add_parser('find', help='print best matching node')
    add_selector_args(p)
    p.add_argument('--xml', required=True)
    p.add_argument('--all', action='store_true')

    p = sub.add_parser('exists', help='exit 0 when any node matches')
    add_selector_args(p)
    p.add_argument('--xml', required=True)

    p = sub.add_parser('checked', help='print true/false/unknown of best node')
    add_selector_args(p)
    p.add_argument('--xml', required=True)

    p = sub.add_parser('value', help='print text (or desc) of best node')
    add_selector_args(p)
    p.add_argument('--xml', required=True)

    p = sub.add_parser('list', help='list matching nodes')
    add_selector_args(p)
    p.add_argument('--xml', required=True)

    p = sub.add_parser('diff', help='nodes added in --after vs --before')
    p.add_argument('--before', required=True)
    p.add_argument('--after', required=True)

    p = sub.add_parser('crosscheck', help='seen JSON vs uiautomator dump')
    p.add_argument('--label', default='flow')
    p.add_argument('--seen', required=True)
    p.add_argument('--xml', required=True)
    p.add_argument('--screen-substr', action='append', default=[])
    p.add_argument('--tab-any', action='store_true')
    p.add_argument('--tab-exact')
    p.add_argument('--dialog-regex', action='append', default=[])
    p.add_argument('--dialog-absent', action='store_true')
    p.add_argument('--dump-any', action='append', default=[])
    p.add_argument('--seen-digits-contains')

    a = ap.parse_args()
    if a.cmd == 'crosscheck':
        return crosscheck(a)
    if a.cmd == 'diff':
        before = {(n['id'], n['text'], n['desc'], n['bounds']) for n in load_nodes(a.before)}
        after = load_nodes(a.after)
        added = [n for n in after if (n['id'], n['text'], n['desc'], n['bounds']) not in before]
        for n in added:
            print('+ %s' % fmt(n))
        print('DIFF added=%d' % len(added))
        return 0 if added else 1
    nodes = find_nodes(load_nodes(a.xml), a)
    if a.cmd == 'find':
        if not nodes:
            return 1
        if a.all:
            for n in nodes:
                print(fmt(n))
        else:
            print(fmt(nodes[min(max(a.index, 0), len(nodes) - 1)]))
        return 0
    if a.cmd == 'exists':
        print('FOUND' if nodes else 'MISSING')
        return 0 if nodes else 1
    if a.cmd == 'checked':
        if not nodes:
            print('unknown')
            return 1
        print(nodes[0]['checked'] if nodes[0]['checked'] in ('true', 'false') else 'unknown')
        return 0
    if a.cmd == 'value':
        if not nodes:
            return 1
        n = nodes[0]
        print(n['text'] or n['desc'] or '')
        return 0
    if a.cmd == 'list':
        for n in nodes:
            print(fmt(n))
        return 0 if nodes else 1
    return 1


if __name__ == '__main__':
    sys.exit(main())
PY_HELPER
python3 -m py_compile "$UIPARSE" 2>/dev/null || die "embedded uiparse.py is not valid python"

# ---------------------------------------------------------------------------
# adb primitives (UI driving is ONLY input tap/swipe/text/keyevent)
# ---------------------------------------------------------------------------
dump_ui() {
  local out=$1 tries=${2:-3} i
  for ((i = 1; i <= tries; i++)); do
    adb_ shell uiautomator dump /sdcard/realtap_dump.xml >/dev/null 2>&1 || { sleep 0.4; continue; }
    adb_ pull /sdcard/realtap_dump.xml "$out" >/dev/null 2>&1 || { sleep 0.4; continue; }
    grep -q '<hierarchy' "$out" 2>/dev/null && return 0
    sleep 0.4
  done
  return 1
}

shot() {
  local png=$1
  adb_ shell screencap -p /sdcard/realtap_shot.png >/dev/null 2>&1 || return 1
  adb_ pull /sdcard/realtap_shot.png "$png" >/dev/null 2>&1 || return 1
}

tap_xy() {
  local x=$1 y=$2
  case "$x$y" in *[!0-9-]*|"") say "REFUSE invalid tap coords ($x,$y)"; return 1 ;; esac
  [ "$x" -ge 0 ] && [ "$x" -lt "$SCREEN_W" ] && [ "$y" -ge 0 ] && [ "$y" -lt "$SCREEN_H" ] || {
    say "REFUSE out-of-screen tap ($x,$y)"; return 1; }
  adb_ shell input tap "$x" "$y" || return 1
  sleep 0.35
}

key() { adb_ shell input keyevent "$1" || return 1; sleep 0.5; }

swipe_up_sheet()  { adb_ shell input swipe $((SCREEN_W / 2)) $((SCREEN_H * 75 / 100)) $((SCREEN_W / 2)) $((SCREEN_H * 45 / 100)) 400 || return 1; sleep 0.5; }
swipe_down_sheet(){ adb_ shell input swipe $((SCREEN_W / 2)) $((SCREEN_H * 55 / 100)) $((SCREEN_W / 2)) $((SCREEN_H * 98 / 100)) 300 || return 1; sleep 0.6; }

seen_capture() {
  local json=$1 err=$2 rc=0
  if [ "$SEEN_MODE" = skip ]; then
    : > "$json"
    : > "$err"
    return 0
  fi
  run_seen > "$json" 2> "$err" || rc=$?
  if [ "$rc" -ne 0 ] || ! python3 -c 'import json,sys; json.load(open(sys.argv[1]))' "$json" 2>/dev/null; then
    say "  WARN es-remote seen failed rc=$rc (see $err)"
    return 1
  fi
  return 0
}

capture() { # prefix -> png + xml + seen json
  local p="$DIR/$1" ok=0
  shot "$p.png" || say "  WARN screenshot failed ($p.png)"
  if dump_ui "$p.xml"; then ok=0; else
    say "  WARN uiautomator dump failed ($p.xml)"
    ok=1
  fi
  seen_capture "$p.seen.json" "$p.seen.err" || true
  say "  artifacts: $p.png $p.xml $p.seen.json"
  return $ok
}

crosscheck() { # label xml seen json + helper args
  local label=$1 xml=$2 seen=$3 rc=0
  shift 3
  if [ "$SEEN_MODE" = skip ] || [ ! -s "$seen" ]; then
    if [ "$STRICT_SEEN" = 1 ] && [ "$SEEN_MODE" != skip ]; then
      say "CROSSCHECK $label FAIL (seen missing or empty)"
      return 1
    fi
    say "CROSSCHECK $label SKIP (seen unavailable)"
    return 0
  fi
  python3 "$UIPARSE" crosscheck --label "$label" --xml "$xml" --seen "$seen" "$@" || rc=$?
  return $rc
}

wait_match_tries() {
  local tries=$1 xml=$2 line i
  shift 2
  for ((i = 1; i <= tries; i++)); do
    dump_ui "$xml" || true
    if line=$(python3 "$UIPARSE" find --xml "$xml" "$@" 2>/dev/null); then
      printf '%s\n' "$line"
      return 0
    fi
    sleep "$SETTLE_SLEEP"
  done
  return 1
}
wait_match() { wait_match_tries "$SETTLE_TRIES" "$@"; }

assert_not_call_control() {
  local line=$1
  if printf '%s' "$line" | grep -Eqi "call_button|incall_|emergency|text='(Call|Dial|Answer|Hang up)'|desc='(Call|Dial|Answer|Hang up)'"; then
    say "REFUSE tap on call control: $line"
    return 1
  fi
  return 0
}

tap_match_tries() {
  local tries=$1 xml=$2 line cx cy
  shift 2
  line=$(wait_match_tries "$tries" "$xml" "$@") || return 1
  cx=$(printf '%s\n' "$line" | sed -n 's/.*center_x=\([-0-9]*\).*/\1/p')
  cy=$(printf '%s\n' "$line" | sed -n 's/.*center_y=\([-0-9]*\).*/\1/p')
  [ -n "$cx" ] && [ -n "$cy" ] || return 1
  assert_not_call_control "$line" || return 1
  tap_xy "$cx" "$cy"
}
tap_match() { tap_match_tries "$SETTLE_TRIES" "$@"; }

ui_exists() { python3 "$UIPARSE" exists "$@" >/dev/null 2>&1; }
ui_checked() { python3 "$UIPARSE" checked "$@" 2>/dev/null || true; }
ui_value() { python3 "$UIPARSE" value "$@" 2>/dev/null || true; }

# ---------------------------------------------------------------------------
# App/screen state helpers
# ---------------------------------------------------------------------------
OPEN_STATE=""          # description of what we opened and have not verified closed
mark_open() { OPEN_STATE=$1; }
mark_closed() { OPEN_STATE=""; }

start_app() {
  if adb_ shell am start -W -n "$APP_ACTIVITY" >/dev/null 2>&1; then sleep 1; return 0; fi
  adb_ shell am start -W -a android.intent.action.MAIN -c android.intent.category.LAUNCHER -p "$APP_PKG" >/dev/null 2>&1 || return 1
  sleep 1
  return 0
}

main_visible() { ui_exists --xml "$1" --id main_tab_recents --id main_tab_favorites --id main_tab_contacts --id main_tab_messages --text Recents --text Favorites; }

sheet_evidence() { # ids first, then text fingerprints (testTags may not be exposed)
  local xml=$1
  ui_exists --xml "$xml" --id-regex 'dialpad_key_[0-9]|dialpad_line_menu|dialpad_number_display|settings_header|settings_sip_section|line_picker_|sip_account_editor_|messages_thread_header|message_thread_sheet' && return 0
  ui_exists --xml "$xml" --text-regex 'Appearance|FAQ & Privacy|Add SIP account|SIP accounts' && return 0
  ui_exists --xml "$xml" --text-regex '^[0-9*#]$' --clickable --min-area 4000 && return 0
  return 1
}

ensure_main() {
  local i xml="$OUTDIR/ensure-main.xml"
  for ((i = 1; i <= 5; i++)); do
    if ! dump_ui "$xml"; then start_app || return 1; continue; fi
    if main_visible "$xml" && [ -z "$OPEN_STATE" ] && ! sheet_evidence "$xml"; then return 0; fi
    if [ -n "$OPEN_STATE" ] || sheet_evidence "$xml"; then
      say "  ensure_main: dismissing open surface ($OPEN_STATE)"
      key KEYCODE_BACK
      sleep 0.5
      continue
    fi
    start_app || return 1
  done
  dump_ui "$xml" || true
  return 1
}

dismiss_top() { # dir label + evidence selector args (same expr that proved it open)
  local dir=$1 label=$2 i xml line cx0 cy0 cx cy dist
  shift 2
  xml="$dir/dismiss-$label-0.xml"
  dump_ui "$xml" || return 1
  line=$(python3 "$UIPARSE" find --xml "$xml" "$@" 2>/dev/null) || {
    say "  $label evidence not present before dismiss"; return 0; }
  cx0=$(printf '%s\n' "$line" | sed -n 's/.*center_x=\([-0-9]*\).*/\1/p')
  cy0=$(printf '%s\n' "$line" | sed -n 's/.*center_y=\([-0-9]*\).*/\1/p')
  for ((i = 1; i <= 2; i++)); do
    key KEYCODE_BACK || return 1
    sleep 0.4
    xml="$dir/dismiss-$label-$i.xml"
    dump_ui "$xml" || return 1
    if line=$(python3 "$UIPARSE" find --xml "$xml" "$@" 2>/dev/null); then
      cx=$(printf '%s\n' "$line" | sed -n 's/.*center_x=\([-0-9]*\).*/\1/p')
      cy=$(printf '%s\n' "$line" | sed -n 's/.*center_y=\([-0-9]*\).*/\1/p')
      dist=$(( (cx - cx0) * (cx - cx0) + (cy - cy0) * (cy - cy0) ))
      if [ "$dist" -gt 6400 ]; then
        say "  dismissed $label (evidence node moved to a different element after real BACK)"
        return 0
      fi
      say "  $label still present after real BACK - swipe-down fallback"
      swipe_down_sheet || return 1
      dump_ui "$xml" || return 1
      if ! line=$(python3 "$UIPARSE" find --xml "$xml" "$@" 2>/dev/null); then
        say "  dismissed $label (swipe-down, verified by dump)"
        return 0
      fi
      cx=$(printf '%s\n' "$line" | sed -n 's/.*center_x=\([-0-9]*\).*/\1/p')
      cy=$(printf '%s\n' "$line" | sed -n 's/.*center_y=\([-0-9]*\).*/\1/p')
      dist=$(( (cx - cx0) * (cx - cx0) + (cy - cy0) * (cy - cy0) ))
      if [ "$dist" -gt 6400 ]; then
        say "  dismissed $label (evidence node moved after swipe-down)"
        return 0
      fi
    else
      say "  dismissed $label (real BACK, verified by dump)"
      return 0
    fi
  done
  say "  FAIL could not dismiss $label with real input (stopping to avoid backing out of the app)"
  return 1
}

# ---------------------------------------------------------------------------
# Settings-toggle restoration safety net
# ---------------------------------------------------------------------------
RESTORE_ACTIVE=""
RESTORE_ID=""
RESTORE_STATE=""
cleanup_restore() {
  [ -n "$RESTORE_ACTIVE" ] || return 0
  local xml="$OUTDIR/restore-exit.xml" cur
  dump_ui "$xml" || { say "WARN: exit restore could not dump UI for $RESTORE_ID"; return 1; }
  cur=$(ui_checked --xml "$xml" --id "$RESTORE_ID")
  if [ "$cur" = true ] || [ "$cur" = false ]; then
    if [ "$cur" != "$RESTORE_STATE" ]; then
      say "WARN: exit restore re-tapping $RESTORE_ID (current=$cur wanted=$RESTORE_STATE)"
      tap_match_tries 2 "$xml" --id "$RESTORE_ID" --clickable || true
    else
      RESTORE_ACTIVE=""
    fi
  fi
}
cleanup() {
  local rc=$?
  trap - EXIT
  cleanup_restore || true
  exit "$rc"
}
trap cleanup EXIT

# ---------------------------------------------------------------------------
# Flow bookkeeping
# ---------------------------------------------------------------------------
FLOW_NO=0
PASSES=0; FAILS=0; SKIPS=0
DIR="$OUTDIR"
flow_begin() {
  FLOW_NO=$1
  DIR="$OUTDIR/flow-$1-$2"
  mkdir -p "$DIR"
  say ""
  say "=== FLOW $1 $2 ==="
}
record() { # name verdict
  printf 'FLOW %s %s\n' "$1" "$2" >> "$SUMMARY"
  case "$2" in
    PASS) PASSES=$((PASSES + 1)) ;;
    FAIL) FAILS=$((FAILS + 1)) ;;
    SKIP) SKIPS=$((SKIPS + 1)) ;;
  esac
  say "FLOW $1 $2"
}

# ---------------------------------------------------------------------------
# Flow 1: launch + home/recents
# ---------------------------------------------------------------------------
flow_home() {
  flow_begin 1 home
  local rc=0
  start_app || { capture home-launch-fail || true; record home FAIL; return 1; }
  wait_match "$DIR/home.xml" --id main_tab_recents --id main_tab_favorites --text Recents --text Favorites >/dev/null || {
    say "  main shell not found (locked device, permission dialog, or wrong activity)"
    capture home-shell-missing || true
    record home FAIL
    return 1
  }
  capture home || rc=1
  crosscheck home "$DIR/home.xml" "$DIR/home.seen.json" \
    --screen-substr MainActivity --tab-any --dialog-absent \
    --dump-any 'id:main_tab_recents|id:main_tab_favorites|text:Recents|text:Favorites' || rc=1
  if [ $rc -eq 0 ]; then record home PASS; else record home FAIL; fi
  return $rc
}

# ---------------------------------------------------------------------------
# Dialpad helpers
# ---------------------------------------------------------------------------
KEY_MODE=""
open_dialpad() {
  ensure_main || return 1
  tap_match "$DIR/open-dialpad.xml" --id main_fab_open_dialpad --clickable \
    || tap_match_tries 3 "$DIR/open-dialpad.xml" --id main_fab_open_dialpad \
    || tap_match_tries 3 "$DIR/open-dialpad.xml" --desc Dialpad --clickable \
    || { say "  could not tap dialpad FAB"; return 1; }
  mark_open dialpad_sheet
  if wait_match "$DIR/dialpad-open.xml" --id-regex '^dialpad_key_[0-9]$' >/dev/null; then
    KEY_MODE=id
  elif wait_match "$DIR/dialpad-open.xml" --text-regex '^[0-9]$' --clickable --min-area 4000 --y-min "$KEYPAD_Y_MIN" >/dev/null; then
    KEY_MODE=text
  else
    say "  dialpad keypad not found"
    return 1
  fi
  say "  dialpad open (key selector mode: $KEY_MODE)"
  return 0
}

key_evidence_args() {
  if [ "$KEY_MODE" = id ]; then
    printf '%s\n' --id-regex '^dialpad_key_[0-9]$'
  else
    printf '%s\n' --text-regex '^[0-9]$' --clickable --min-area 4000 --y-min "$KEYPAD_Y_MIN"
  fi
}

tap_digit() {
  local d=$1
  if [ "$KEY_MODE" = id ]; then
    tap_match_tries 3 "$DIR/key-$d.xml" --id "dialpad_key_$d" && return 0
  fi
  tap_match_tries 3 "$DIR/key-$d.xml" --text "$d" --clickable --min-area 4000 --y-min "$KEYPAD_Y_MIN" && return 0
  tap_match_tries 3 "$DIR/key-$d.xml" --desc "$d" --clickable --min-area 4000 --y-min "$KEYPAD_Y_MIN"
}

digits_of() { printf '%s' "$1" | tr -cd '0-9'; }

clear_digits() {
  local xml="$DIR/clear.xml" disp digits i
  dump_ui "$xml" || return 1
  disp=$(ui_value --xml "$xml" --id dialpad_number_display --id dialpad_number_textfield --text-regex '[0-9]')
  digits=$(digits_of "$disp")
  if [ -z "$disp" ]; then
    say "  number display not readable - clearing blindly (backspace is a no-op when empty)"
    for ((i = 0; i < ${#DIAL_NUMBER} + 2; i++)); do
      tap_match_tries 1 "$xml" --id dialpad_backspace --clickable || key KEYCODE_DEL
      dump_ui "$xml" || true
    done
    return 0
  fi
  i=0
  while [ -n "$digits" ] && [ "$i" -lt 14 ]; do
    if ! tap_match_tries 2 "$xml" --id dialpad_backspace --clickable; then
      tap_match_tries 2 "$xml" --id dialpad_number_display --id dialpad_number_textfield --text-regex '[0-9]' || true
      key KEYCODE_MOVE_END
      key KEYCODE_DEL
    fi
    i=$((i + 1))
    dump_ui "$xml" || break
    disp=$(ui_value --xml "$xml" --id dialpad_number_display --id dialpad_number_textfield --text-regex '[0-9]')
    digits=$(digits_of "$disp")
  done
  [ -z "$digits" ]
}

# ---------------------------------------------------------------------------
# Flow 2: dialpad + lab number typed (NO call placed)
# ---------------------------------------------------------------------------
flow_dialpad() {
  flow_begin 2 dialpad
  local rc=0 i d disp digits
  open_dialpad || { capture dialpad-open-fail || true; record dialpad FAIL; return 1; }
  capture dialpad-open || rc=1
  crosscheck dialpad-open "$DIR/dialpad-open.xml" "$DIR/dialpad-open.seen.json" \
    --dialog-regex 'dialpad_sheet' \
    --dump-any 'idre:^dialpad_key_[0-9]$|textre:^[0-9]$' || rc=1
  for ((i = 0; i < ${#DIAL_NUMBER}; i++)); do
    d=${DIAL_NUMBER:i:1}
    if ! tap_digit "$d"; then
      say "  FAIL could not tap digit $d"
      capture dialpad-digit-fail || true
      record dialpad FAIL
      return 1
    fi
  done
  capture dialpad-typed || rc=1
  disp=$(ui_value --xml "$DIR/dialpad-typed.xml" --id dialpad_number_display --id dialpad_number_textfield --text-regex '[0-9]')
  digits=$(digits_of "$disp")
  if [ -n "$disp" ]; then
    case "$digits" in
      *"$DIAL_NUMBER"*) say "  number display shows $DIAL_NUMBER" ;;
      *) say "  FAIL number display '$disp' does not contain $DIAL_NUMBER"; rc=1 ;;
    esac
  else
    say "  WARN number display not readable - relying on per-key taps"
  fi
  call_state_guard "after typing" || { record dialpad FAIL; return 1; }
  clear_digits || { say "  WARN could not verify keypad cleared"; }
  if ! dismiss_top "$DIR" dialpad $(key_evidence_args); then
    capture dialpad-dismiss-fail || true
    record dialpad FAIL
    return 1
  fi
  mark_closed
  if [ $rc -eq 0 ]; then record dialpad PASS; else record dialpad FAIL; fi
  return $rc
}

# ---------------------------------------------------------------------------
# Flow 3: line picker from dialpad
# ---------------------------------------------------------------------------
flow_line_picker() {
  flow_begin 3 line_picker
  local rc=0
  open_dialpad || { capture line-picker-open-dialpad-fail || true; record line_picker FAIL; return 1; }
  if ! tap_match "$DIR/line-selector.xml" --id dialpad_line_selector --clickable; then
    tap_match_tries 3 "$DIR/line-selector.xml" --text SIM --clickable \
      || tap_match_tries 3 "$DIR/line-selector.xml" --text All --clickable \
      || tap_match_tries 3 "$DIR/line-selector.xml" --text SIP --clickable \
      || { say "  could not find line selector/chip"; capture line-picker-tap-fail || true; record line_picker FAIL; return 1; }
  fi
  if ! wait_match "$DIR/line-picker-open.xml" --id line_picker_cancel_button --id line_picker_dialog --id-regex '^dialpad_line_menu' --text Cancel >/dev/null; then
    say "  line picker/menu did not appear"
    capture line-picker-missing || true
    dismiss_top "$DIR" dialpad $(key_evidence_args) || true
    mark_closed
    record line_picker FAIL
    return 1
  fi
  capture line-picker-open || rc=1
  crosscheck line-picker-open "$DIR/line-picker-open.xml" "$DIR/line-picker-open.seen.json" \
    --dialog-regex 'line|picker|menu' \
    --dump-any 'id:line_picker_cancel_button|id:line_picker_dialog|idre:^dialpad_line_menu|text:Cancel' || rc=1
  if ! dismiss_top "$DIR" line-picker --id line_picker_cancel_button --id line_picker_dialog --id-regex '^dialpad_line_menu' --text Cancel; then
    capture line-picker-dismiss-fail || true
    rc=1
  fi
  dismiss_top "$DIR" dialpad $(key_evidence_args) || rc=1
  mark_closed
  if [ $rc -eq 0 ]; then record line_picker PASS; else record line_picker FAIL; fi
  return $rc
}

# ---------------------------------------------------------------------------
# Flow 4: Lines & Settings sheet + harmless toggle OFF->ON->restore
# ---------------------------------------------------------------------------
SETTINGS_SWITCH_IDS="settings_glyph_switch settings_dynamic_color_switch settings_auto_start_switch"

find_settings_switch() { # xml -> echoes id when checked state is readable
  local xml=$1 sid st attempt
  for ((attempt = 1; attempt <= 6; attempt++)); do
    dump_ui "$xml" || return 1
    for sid in $SETTINGS_SWITCH_IDS; do
      st=$(ui_checked --xml "$xml" --id "$sid")
      if [ "$st" = true ] || [ "$st" = false ]; then
        printf '%s %s\n' "$sid" "$st"
        return 0
      fi
    done
    say "  settings switch not on screen - scrolling sheet ($attempt)"
    swipe_up_sheet || return 1
  done
  return 1
}

set_switch_state() { # xml id want
  local xml=$1 sid=$2 want=$3 i st
  for ((i = 1; i <= 4; i++)); do
    tap_match_tries 3 "$xml" --id "$sid" --clickable || return 1
    sleep 0.4
    dump_ui "$xml" || return 1
    st=$(ui_checked --xml "$xml" --id "$sid")
    [ "$st" = "$want" ] && return 0
  done
  return 1
}

open_settings() {
  ensure_main || return 1
  tap_match "$DIR/open-settings.xml" --id main_lines_settings_button --clickable \
    || tap_match_tries 3 "$DIR/open-settings.xml" --id main_lines_settings_button \
    || tap_match_tries 3 "$DIR/open-settings.xml" --desc 'Lines & Settings' --clickable \
    || { say "  could not tap Lines & Settings"; return 1; }
  mark_open settings_sheet
  wait_match "$DIR/settings-open.xml" --id settings_header --id settings_sip_section --text Appearance --text 'FAQ & Privacy' >/dev/null || {
    say "  settings sheet content not found"
    return 1
  }
  return 0
}

flow_settings_toggle() {
  flow_begin 4 settings_toggle
  local rc=0 found sid orig target
  open_settings || { capture settings-open-fail || true; record settings_toggle FAIL; return 1; }
  capture settings-open || rc=1
  crosscheck settings-open "$DIR/settings-open.xml" "$DIR/settings-open.seen.json" \
    --dialog-regex 'settings_sheet' \
    --dump-any 'id:settings_header|text:Appearance|text:FAQ & Privacy' || rc=1
  found=$(find_settings_switch "$DIR/settings-switch.xml") || found=""
  if [ -z "$found" ]; then
    say "  no harmless switch (${SETTINGS_SWITCH_IDS}) found - toggle skipped"
    capture settings-no-switch || true
    dismiss_top "$DIR" settings --id settings_header --text Appearance --text 'FAQ & Privacy' || rc=1
    mark_closed
    if [ $rc -eq 0 ]; then
      record settings_toggle SKIP
      return 2
    fi
    record settings_toggle FAIL
    return 1
  fi
  sid=${found%% *}; orig=${found##* }
  if [ "$orig" = true ]; then target=false; else target=true; fi
  say "  toggling $sid from $orig -> $target -> $orig"
  RESTORE_ACTIVE=1; RESTORE_ID=$sid; RESTORE_STATE=$orig
  if ! set_switch_state "$DIR/settings-switch.xml" "$sid" "$target"; then
    say "  FAIL could not toggle $sid to $target"
    rc=1
  fi
  if ! set_switch_state "$DIR/settings-switch.xml" "$sid" "$orig"; then
    say "  FAIL could not restore $sid to $orig"
    rc=1
  else
    RESTORE_ACTIVE=""
    say "  $sid restored to $orig"
  fi
  capture settings-after || rc=1
  dismiss_top "$DIR" settings --id "$sid" --id settings_header --text Appearance || rc=1
  mark_closed
  if [ $rc -eq 0 ]; then record settings_toggle PASS; else record settings_toggle FAIL; fi
  return $rc
}

# ---------------------------------------------------------------------------
# Flow 5: account editor dialog, cancel without saving
# ---------------------------------------------------------------------------
flow_account_editor() {
  flow_begin 5 account_editor
  local rc=0 attempt
  open_settings || { capture editor-open-settings-fail || true; record account_editor FAIL; return 1; }
  for ((attempt = 1; attempt <= 6; attempt++)); do
    if tap_match_tries 2 "$DIR/editor-add.xml" --id settings_sip_add --clickable; then break; fi
    say "  settings_sip_add not on screen - scrolling ($attempt)"
    swipe_up_sheet || break
  done
  if ! wait_match "$DIR/editor-open.xml" --id sip_account_editor_cancel_button --id sip_account_editor_title --text Cancel >/dev/null; then
    say "  account editor did not open"
    capture editor-missing || true
    dismiss_top "$DIR" settings --id settings_header --text Appearance || true
    mark_closed
    record account_editor FAIL
    return 1
  fi
  capture editor-open || rc=1
  crosscheck editor-open "$DIR/editor-open.xml" "$DIR/editor-open.seen.json" \
    --dialog-regex 'sip_account_editor|account_editor' \
    --dump-any 'id:sip_account_editor_cancel_button|id:sip_account_editor_title|text:Cancel' || rc=1
  if ! dismiss_top "$DIR" editor --id sip_account_editor_cancel_button --id sip_account_editor_title --text Cancel; then
    capture editor-dismiss-fail || true
    rc=1
  fi
  dismiss_top "$DIR" settings --id settings_header --text Appearance || rc=1
  mark_closed
  if [ $rc -eq 0 ]; then record account_editor PASS; else record account_editor FAIL; fi
  return $rc
}

# ---------------------------------------------------------------------------
# Flow 6: messages -> first thread
# ---------------------------------------------------------------------------
flow_message_thread() {
  flow_begin 6 message_thread
  local rc=0
  ensure_main || { record message_thread FAIL; return 1; }
  tap_match "$DIR/messages-tab.xml" --id main_tab_messages --clickable \
    || tap_match_tries 3 "$DIR/messages-tab.xml" --id main_tab_messages \
    || tap_match_tries 3 "$DIR/messages-tab.xml" --text Messages --clickable \
    || { capture messages-tab-fail || true; record message_thread FAIL; return 1; }
  if ! wait_match "$DIR/messages.xml" --id messages_thread_list --id messages_empty_state --id main_fab_compose_message --text Messages >/dev/null; then
    say "  messages tab content not found"
    capture messages-tab-missing || true
    record message_thread FAIL
    return 1
  fi
  capture messages-tab || rc=1
  crosscheck messages-tab "$DIR/messages-tab.xml" "$DIR/messages-tab.seen.json" \
    --tab-exact messages --dump-any 'id:main_tab_messages|text:Messages' || rc=1
  if ui_exists --xml "$DIR/messages-tab.xml" --id messages_empty_state --text-regex '^No messages'; then
    say "  no conversations - thread flow skipped"
    record message_thread SKIP
    return 2
  fi
  if ! tap_match "$DIR/thread-row.xml" --id messages_thread_row --clickable; then
    if ! tap_match_tries 3 "$DIR/thread-row.xml" --id messages_thread_row; then
      say "  no message thread row found"
      capture thread-row-missing || true
      record message_thread FAIL
      return 1
    fi
  fi
  mark_open message_thread_sheet
  if ! wait_match "$DIR/thread-open.xml" --id messages_thread_header_title --id messages_composer_input --text-regex '^(Reply|Message)$' >/dev/null; then
    say "  message thread did not open"
    capture thread-missing || true
    record message_thread FAIL
    return 1
  fi
  capture thread-open || rc=1
  crosscheck thread-open "$DIR/thread-open.xml" "$DIR/thread-open.seen.json" \
    --dialog-regex 'message_thread|thread_sheet' \
    --dump-any 'id:messages_thread_header_title|id:messages_composer_input|textre:^(Reply|Message)$' || rc=1
  if ! dismiss_top "$DIR" thread --id messages_thread_header_title --id messages_composer_input --text-regex '^(Reply|Message)$'; then
    capture thread-dismiss-fail || true
    rc=1
  fi
  mark_closed
  if [ $rc -eq 0 ]; then record message_thread PASS; else record message_thread FAIL; fi
  return $rc
}

# ---------------------------------------------------------------------------
# Flow 7: incoming call - SKIP (needs a PBX-originated call; manual steps below)
# ---------------------------------------------------------------------------
flow_incoming_call() {
  flow_begin 7 incoming_call
  capture incoming-call-skip || true
  {
    echo "SKIP: an incoming call must be originated by the lab PBX (VM123 sip-test-pbx)."
    echo "Manual/PBX steps (run on an owned phone seat, not part of this script):"
    echo " 1. Register the handset SIP account to the lab PBX and confirm Online in Lines & Settings."
    echo " 2. Originate a call from the PBX to the handset extension, e.g. on VM123:"
    echo "      asterisk -rx 'channel originate PJSIP/<caller-ext> extension <handset-ext>@<lab-context>'"
    echo "    (or: pjsip originate <handset-ext> from <caller-ext>) using the lab extension, never an emergency number."
    echo " 3. On the incoming-call screen, capture: adb screencap, uiautomator dump, es-remote seen (baseline)."
    echo " 4. A) Answer via API tap: es-remote act <incall_answer_button-id> tap  (control comparison only)."
    echo "    B) Repeat the call and answer via REAL tap: adb shell input tap <bounds center of incall_answer_button>."
    echo " 5. Capture the same three artifacts after each answer; compare in-call screen/dialog fields."
    echo " 6. Hang up / decline between attempts; confirm no call remains active."
    echo " 7. Expected: real tap and API tap reach the same in-call state; any difference is an API-vs-UI gap."
  } > "$DIR/MANUAL-STEPS.txt"
  say "  wrote manual/PBX steps to $DIR/MANUAL-STEPS.txt"
  record incoming_call SKIP
  return 2
}

# ---------------------------------------------------------------------------
# Main
# ---------------------------------------------------------------------------
run_flow() { # name function; PASS(0) and SKIP(2) continue, FAIL stops unless KEEP_GOING=1
  local name=$1 fn=$2 rc
  "$fn"
  rc=$?
  case $rc in
    0|2) return 0 ;;
  esac
  if [ "$KEEP_GOING" = 1 ]; then
    say "flow '$name' FAILED - continuing (KEEP_GOING=1)"
    return 0
  fi
  say "stopping after failed flow '$name' (KEEP_GOING=0)"
  return 1
}

STOP=0
run_flow home flow_home || STOP=1
if [ $STOP -eq 0 ]; then run_flow dialpad flow_dialpad || STOP=1; fi
if [ $STOP -eq 0 ]; then run_flow line_picker flow_line_picker || STOP=1; fi
if [ $STOP -eq 0 ]; then run_flow settings_toggle flow_settings_toggle || STOP=1; fi
if [ $STOP -eq 0 ]; then run_flow account_editor flow_account_editor || STOP=1; fi
if [ $STOP -eq 0 ]; then run_flow message_thread flow_message_thread || STOP=1; fi
if [ $STOP -eq 0 ]; then run_flow incoming_call flow_incoming_call || true; fi

say ""
say "SUMMARY (also in $SUMMARY)"
cat "$SUMMARY" | while IFS= read -r line; do say "$line"; done
say "RESULT pass=$PASSES fail=$FAILS skip=$SKIPS"
say "ARTIFACTS $OUTDIR"
[ "$FAILS" -eq 0 ] && exit 0
exit 1
