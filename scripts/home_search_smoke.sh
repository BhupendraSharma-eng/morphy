#!/usr/bin/env bash
# Compact ADB regression smoke test for Morphy Home <-> HomeSearchOverlay.
# Requires an explicit adb serial: scripts/home_search_smoke.sh <serial>
set -euo pipefail

usage() {
  echo "Usage: $0 <adb-serial>" >&2
  exit 2
}

[[ $# -eq 1 && -n "${1:-}" && "$1" != -* ]] || usage
SERIAL="$1"
PKG="bhupendra.morphy"
ACTIVITY="${PKG}/.MainActivity"
HOME_BAR_DESC="Search apps and ask Morphy"
REMOTE_XML="/data/local/tmp/morphy_smoke_ui_$$.xml"
LOCAL_XML="$(mktemp /tmp/morphy_smoke_ui.XXXXXX.xml)"
trap 'rm -f "$LOCAL_XML"; adb -s "$SERIAL" shell rm -f "$REMOTE_XML" >/dev/null 2>&1 || true' EXIT

adb_s() { adb -s "$SERIAL" "$@"; }
fail() { echo "FAIL: $*" >&2; exit 1; }

[[ "$(adb_s get-state 2>/dev/null || true)" == "device" ]] || fail "device '$SERIAL' is not online"

dump_ui() {
  local i
  for i in 1 2 3; do
    if adb_s shell uiautomator dump "$REMOTE_XML" >/dev/null 2>&1 &&
       adb_s exec-out cat "$REMOTE_XML" > "$LOCAL_XML" 2>/dev/null &&
       [[ -s "$LOCAL_XML" ]]; then
      return 0
    fi
    sleep 0.4
  done
  return 1
}

find_node() {
  python3 - "$LOCAL_XML" "$1" "$2" <<'PY'
import re, sys, xml.etree.ElementTree as ET

xml_path, mode, target = sys.argv[1], sys.argv[2], sys.argv[3]
root = ET.parse(xml_path).getroot()
matches = []
for node in root.iter("node"):
    attr = node.attrib.get("content-desc" if mode in ("desc", "desc_bottom") else "text", "")
    if attr != target:
        continue
    m = re.match(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]", node.attrib.get("bounds", ""))
    if not m:
        continue
    x1, y1, x2, y2 = map(int, m.groups())
    matches.append((y2, (x1 + x2) // 2, (y1 + y2) // 2))

if not matches:
    sys.exit(1)
if mode == "desc_bottom":
    matches.sort(key=lambda item: item[0], reverse=True)
print(f"{matches[0][1]} {matches[0][2]}")
PY
}

wait_node() {
  local mode="$1" target="$2" timeout_tenths="${3:-30}" i=0 coords
  while (( i < timeout_tenths )); do
    if dump_ui && coords="$(find_node "$mode" "$target" 2>/dev/null)"; then
      echo "$coords"
      return 0
    fi
    sleep 0.2
    i=$((i + 2))
  done
  return 1
}

tap_node() {
  local mode="$1" target="$2" coords x y
  coords="$(wait_node "$mode" "$target" "${3:-30}")" || fail "UI node not found ($mode='$target')"
  read -r x y <<<"$coords"
  adb_s shell input tap "$x" "$y"
}

ime_shown() {
  adb_s shell dumpsys input_method | grep -E 'mInputShown=true|isInputViewShown=true' >/dev/null
}

wait_ime() {
  local want="$1" i=0
  while (( i < 30 )); do
    if [[ "$want" == "true" ]] && ime_shown; then return 0; fi
    if [[ "$want" == "false" ]] && ! ime_shown; then return 0; fi
    sleep 0.2
    i=$((i + 2))
  done
  return 1
}

top_pkg() {
  adb_s shell "dumpsys activity activities; dumpsys window displays" | python3 -c '
import re, sys
text = sys.stdin.read()
for pat in (
    r"topResumedActivity=.*? ([a-zA-Z0-9._]+)/",
    r"mResumedActivity:.*? ([a-zA-Z0-9._]+)/",
    r"ResumedActivity:.*? ([a-zA-Z0-9._]+)/",
    r"mCurrentFocus=Window\{[^\n]*? ([a-zA-Z0-9._]+)/",
):
    m = re.search(pat, text)
    if m:
        print(m.group(1))
        sys.exit(0)
'
}

wait_pkg() {
  local expected="$1" hint="${2:-}" i=0 cur=""
  while (( i < 40 )); do
    cur="$(top_pkg || true)"
    [[ "$cur" == "$expected" ]] && return 0
    sleep 0.2
    i=$((i + 2))
  done
  fail "expected foreground package '$expected', got '${cur:-unknown}'${hint:+ ($hint)}"
}

echo "[1/5] Open Morphy Home and tap home search bar"
adb_s shell am start -W -a android.intent.action.MAIN -c android.intent.category.HOME -n "$ACTIVITY" >/dev/null
wait_pkg "$PKG"
tap_node desc "$HOME_BAR_DESC"

echo "[2/5] Verify HomeSearchOverlay and IME open"
wait_node desc "Back" 30 >/dev/null || fail "HomeSearchOverlay did not open"
wait_ime true || fail "IME did not open on HomeSearchOverlay"
if dump_ui && find_node desc "Clear" >/dev/null 2>&1; then
  fail "Search contains an existing draft; leaving it intact"
fi

echo "[3/5] Test typing, Clear, and Back"
adb_s shell input text "settings"
wait_node desc "Clear" 20 >/dev/null || fail "Clear button did not appear"
tap_node desc "Clear" 20
wait_node text "Open, ask, or do anything…" 20 >/dev/null || fail "input did not clear"
adb_s shell input keyevent KEYCODE_BACK
wait_ime false || fail "Back did not hide keyboard"
if dump_ui && find_node desc "Back" >/dev/null; then
  adb_s shell input keyevent KEYCODE_BACK
fi
wait_node desc "$HOME_BAR_DESC" 30 >/dev/null || fail "Back did not return to Home"
wait_ime false || fail "IME stayed open after Back"

echo "[4/5] Reopen search and launch Settings from app icon"
tap_node desc "$HOME_BAR_DESC"
wait_node desc "Back" 30 >/dev/null || fail "HomeSearchOverlay did not reopen"
adb_s shell input text "Settings"
tap_node desc_bottom "Settings" 30
wait_pkg "com.android.settings"

echo "[5/5] Swipe Home from Settings"
read -r W H < <(adb_s shell wm size | python3 -c '
import re, sys
text = sys.stdin.read()
m = re.search(r"Override size:\s*(\d+)x(\d+)", text) or re.search(r"Physical size:\s*(\d+)x(\d+)", text)
if not m:
    sys.exit(1)
print(m.group(1), m.group(2))
') || fail "could not read display size"
adb_s shell input swipe "$((W / 2))" "$((H * 99 / 100))" "$((W / 2))" "$((H * 55 / 100))" 180
wait_pkg "$PKG" "ensure Morphy is the default Home app and gesture navigation is enabled"
wait_node desc "$HOME_BAR_DESC" 30 >/dev/null || fail "Home search bar not visible after swipe Home"

echo "PASS: Home search smoke checks succeeded on $SERIAL"
