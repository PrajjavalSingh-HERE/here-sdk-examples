#!/bin/bash
# HERESUP-101742: VisualNavigator stops drawing the route and maneuver arrows after
# stopRendering()/startRendering() while the MapView is detached (app in background).
#
# Builds and installs the VisualNavigatorRebind example, then runs these scenarios on the
# connected device or emulator:
#
#   case            app does in background          expected (--sdk unfixed)  expected (--sdk fixed)
#   control         nothing                         OK                        OK
#   customer_1      1 rebind                        OK                        OK
#   customer_2      2 rebinds                       STUCK (new VN recovers)   OK
#   customer_5      5 rebinds                       STUCK (new VN recovers)   OK
#   safe_2          2 rebinds, deferred to attach   OK                        OK
#   stop_bg         stopRendering() only            UNEXPECTED (renders)      STOPPED (stays stopped)
#   customer_scene  2 x loadScene + rebind in cb    info                      info
#
# A rebind is stopRendering() + startRendering(mapView). --sdk selects the expectations: "unfixed"
# (default) for released SDKs up to 4.27.3 at least, "fixed" for an AAR built with the
# HERESUP-101742 SDK fix.
#
# Usage: ./heresup_101742_run.sh [--no-build] [--sdk unfixed|fixed] [--serial <adb serial>] [--only <case>]
# Results: heresup_runs/<timestamp>/ (summary.txt, one logcat per case, screenshots).
# Needs HERE credentials in local.properties: here.access.key.id / here.access.key.secret.

set -u
cd "$(dirname "$0")" || exit 2

PKG=com.here.visualnavigatorrebind
ACT="$PKG/.MainActivity"
BUILD=1
SERIAL=""
ONLY=""
SDK_MODE=unfixed

die() { echo "ERROR: $*" >&2; exit 2; }

while [ $# -gt 0 ]; do
    case "$1" in
        --no-build) BUILD=0 ;;
        --serial) [ $# -ge 2 ] || die "--serial needs a value"; SERIAL="$2"; shift ;;
        --only) [ $# -ge 2 ] || die "--only needs a case name"; ONLY="$2"; shift ;;
        --sdk) [ $# -ge 2 ] || die "--sdk needs unfixed or fixed"; SDK_MODE="$2"; shift ;;
        -h|--help) sed -n '2,30p' "$0"; exit 0 ;;
        *) die "unknown option $1" ;;
    esac
    shift
done

case "$SDK_MODE" in
    unfixed|fixed) ;;
    *) die "--sdk must be unfixed or fixed, got $SDK_MODE" ;;
esac

SDK_DIR=$(sed -n 's/^sdk\.dir=//p' local.properties 2>/dev/null | tail -1)
[ -n "$SDK_DIR" ] || SDK_DIR="${ANDROID_HOME:-$HOME/Library/Android/sdk}"
ADB="$SDK_DIR/platform-tools/adb"
[ -x "$ADB" ] || die "adb not found at $ADB"

ADB_CMD=("$ADB")
[ -n "$SERIAL" ] && ADB_CMD=("$ADB" -s "$SERIAL")
# Not for background jobs: "adbc ... &" would fork a subshell, and killing its pid would leave
# adb running. Use "${ADB_CMD[@]}" directly there.
adbc() { "${ADB_CMD[@]}" "$@"; }

grep -q '^here\.access\.key\.id=' local.properties 2>/dev/null ||
    echo "WARNING: here.access.key.id not set in local.properties; the map will not load."

if [ "$BUILD" -eq 1 ]; then
    STUDIO_JBR="/Applications/Android Studio.app/Contents/jbr/Contents/Home"
    if [ -z "${JAVA_HOME:-}" ] && [ -d "$STUDIO_JBR" ]; then
        export JAVA_HOME="$STUDIO_JBR"
    fi
    ./gradlew assembleDebug || die "build failed"
fi

APK=app/build/outputs/apk/debug/app-debug.apk
[ -f "$APK" ] || die "APK not found: $APK"
adbc install -r -g "$APK" >/dev/null || die "install failed"

OUT="heresup_runs/$(date +%Y%m%d_%H%M%S)"
mkdir -p "$OUT"
SUMMARY="$OUT/summary.txt"
echo "sdk=$SDK_MODE aar=$(ls app/libs | grep -v here-sdk-units | tr '\n' ' ')" | tee "$SUMMARY"
LOGCAT_PID=""

cleanup() { [ -n "$LOGCAT_PID" ] && kill "$LOGCAT_PID" 2>/dev/null; }
trap cleanup EXIT

# wait_for <file> <fixed string> <timeout s>
wait_for() {
    local i=0
    while [ "$i" -lt "$3" ]; do
        grep -qF -- "$2" "$1" 2>/dev/null && return 0
        sleep 1
        i=$((i + 1))
    done
    return 1
}

# wait_for_new <file> <fixed string> <count before> <timeout s>: waits until the string occurs
# more often than <count before>. Needed because the app also logs a "[CHECK] after attach" at start.
wait_for_new() {
    local i=0 n
    while [ "$i" -lt "$4" ]; do
        n=$(grep -cF -- "$2" "$1" 2>/dev/null)
        [ "${n:-0}" -gt "$3" ] && return 0
        sleep 1
        i=$((i + 1))
    done
    return 1
}

count_of() { grep -cF -- "$2" "$1" 2>/dev/null || true; }

# last_result <file> <fixed string prefix of a [CHECK] line> -> OK | STUCK | SKIPPED | NONE
last_result() {
    local line
    line=$(grep -F -- "$2" "$1" 2>/dev/null | tail -1)
    case "$line" in
        *": OK"*) echo OK ;;
        *": STUCK"*) echo STUCK ;;
        *": STOPPED"*) echo STOPPED ;;
        *": UNEXPECTED"*) echo UNEXPECTED ;;
        *": SKIPPED"*) echo SKIPPED ;;
        *) echo NONE ;;
    esac
}

screenshot() { adbc exec-out screencap -p > "$OUT/$1.png" 2>/dev/null; }

run_case() {
    local name=$1 strategy=$2 rebinds=$3 mode=$4 expect=$5
    [ "$SDK_MODE" = fixed ] && expect=$6
    [ -n "$ONLY" ] && [ "$ONLY" != "$name" ] && return 0
    local log="$OUT/$name.logcat"
    echo "=== $name: strategy=$strategy bg_rebinds=$rebinds bg_mode=$mode (expect $expect)"

    adbc shell am force-stop "$PKG"
    adbc logcat -c
    "${ADB_CMD[@]}" logcat -v threadtime > "$log" 2>&1 &
    LOGCAT_PID=$!

    adbc shell am start -n "$ACT" --es rebind_strategy "$strategy" --ei bg_rebinds "$rebinds" \
        --es bg_mode "$mode" >/dev/null
    if ! wait_for "$log" "[NAV] guidance started" 90; then
        echo "  guidance did not start (credentials? network?)"
        printf "%-15s result=NO_GUIDANCE\n" "$name" >> "$SUMMARY"
        kill "$LOGCAT_PID" 2>/dev/null; LOGCAT_PID=""
        return 0
    fi
    wait_for "$log" "[CHECK] after start" 10
    local start_result
    start_result=$(last_result "$log" "[CHECK] after start")
    sleep 3
    screenshot "${name}_1_before_background"

    local attach_checks request_checks
    attach_checks=$(count_of "$log" "[CHECK] after attach")
    adbc shell input keyevent KEYCODE_HOME
    # Background rebinds run 1 s, 2 s, ... after onStop; give scene loads time as well.
    sleep $((rebinds + 4))
    adbc shell am start -n "$ACT" >/dev/null

    local used_request=0
    if ! wait_for_new "$log" "[CHECK] after attach" "$attach_checks" 15; then
        echo "  WARNING: no re-attach seen after foreground; asking for a check"
        request_checks=$(count_of "$log" "[CHECK] on request")
        adbc shell am start -n "$ACT" --es demo_action check >/dev/null
        wait_for_new "$log" "[CHECK] on request" "$request_checks" 5
        used_request=1
    fi
    sleep 1
    screenshot "${name}_2_after_foreground"

    local got recovered="-" after_rebind="-" after_set_route="-" after_reset="-"
    if [ "$used_request" -eq 1 ]; then
        got=$(last_result "$log" "[CHECK] on request")
    else
        got=$(last_result "$log" "[CHECK] after attach")
    fi

    if [ "$got" = STUCK ]; then
        # Show that further rebinds on the same MapView do not help ...
        adbc shell am start -n "$ACT" --es demo_action rebind >/dev/null
        sleep 1
        request_checks=$(count_of "$log" "[CHECK] on request")
        adbc shell am start -n "$ACT" --es demo_action check >/dev/null
        wait_for_new "$log" "[CHECK] on request" "$request_checks" 5
        after_rebind=$(last_result "$log" "[CHECK] on request")
        echo "  extra rebind while attached -> $after_rebind"
        screenshot "${name}_3_after_extra_rebind"
        # Setting the route again on the same VisualNavigator ...
        request_checks=$(count_of "$log" "[CHECK] on request")
        adbc shell am start -n "$ACT" --es demo_action set_route >/dev/null
        sleep 2
        adbc shell am start -n "$ACT" --es demo_action check >/dev/null
        wait_for_new "$log" "[CHECK] on request" "$request_checks" 5
        after_set_route=$(last_result "$log" "[CHECK] on request")
        echo "  setRoute(null) + setRoute(route) -> $after_set_route"
        screenshot "${name}_3b_after_set_route"
        # ... and the customer's full reset: stop, clear route, set route, start.
        request_checks=$(count_of "$log" "[CHECK] on request")
        adbc shell am start -n "$ACT" --es demo_action customer_reset >/dev/null
        sleep 2
        adbc shell am start -n "$ACT" --es demo_action check >/dev/null
        wait_for_new "$log" "[CHECK] on request" "$request_checks" 5
        after_reset=$(last_result "$log" "[CHECK] on request")
        echo "  stop + clear route + set route + start -> $after_reset"
        screenshot "${name}_3c_after_customer_reset"
        # ... and that a new VisualNavigator does.
        adbc shell am start -n "$ACT" --es demo_action recover >/dev/null
        wait_for "$log" "[CHECK] after recovery" 10
        recovered=$(last_result "$log" "[CHECK] after recovery")
        sleep 1
        screenshot "${name}_4_after_recovery"
    fi

    sleep 1
    kill "$LOGCAT_PID" 2>/dev/null; LOGCAT_PID=""

    local bg_detached vn_attach vn_detach pass
    bg_detached=$(grep -F "[REPRO] background" "$log" | grep -c "attached=false")
    vn_attach=$(grep -cF "Saving original normalized principal point" "$log")
    vn_detach=$(grep -cF "Restoring normalized principal point" "$log")
    case "$expect" in
        info) pass=INFO ;;
        *) if [ "$got" = "$expect" ]; then pass=YES; else pass=NO; fi ;;
    esac
    printf "%-15s start=%-5s expect=%-5s got=%-7s rebind=%-5s set_route=%-5s reset=%-5s recovered=%-5s bg_rebinds_detached=%s/%s vn_attach=%s vn_detach=%s pass=%s\n" \
        "$name" "$start_result" "$expect" "$got" "$after_rebind" "$after_set_route" "$after_reset" "$recovered" \
        "$bg_detached" "$rebinds" "$vn_attach" "$vn_detach" "$pass" | tee -a "$SUMMARY"
}

#        name           strategy rebinds mode   unfixed    fixed
run_case control        customer 0 rebind OK         OK
run_case customer_1     customer 1 rebind OK         OK
run_case customer_2     customer 2 rebind STUCK      OK
run_case customer_5     customer 5 rebind STUCK      OK
run_case safe_2         safe     2 rebind OK         OK
run_case stop_bg        customer 1 stop   UNEXPECTED STOPPED
run_case customer_scene customer 2 scene  info       info

adbc shell am force-stop "$PKG"
echo
echo "Summary: $SUMMARY"
cat "$SUMMARY"
