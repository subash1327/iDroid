#!/bin/bash
# SPDX-License-Identifier: GPL-3.0-or-later

# drag.sh [home|settings|flick|ends]: drags between Home Screen pages (or scrolls Settings; flick:
# flings the pages, a tenth of a second each way with the finger off in between; ends: flings
# three times one way and three times back, past the last page and the first) and prints
# what ikernel logged of its swaps meanwhile (--log frames), the frames SurfaceFlinger put on
# the glass for the panel's layer, and the GPU's clock and load.
# The drags go through Android's own input, as a finger's do: only then does this vendor's
# SurfaceFlinger refresh above 60 Hz. That takes root (`su`; adb's shell may not inject
# input on this phone). The swipes' coordinates are for a 1220 x 2656 screen and are scaled to
# this phone's (`wm size`), the Settings icon's place for the Home Screen as a new Data volume
# lays it out.
# IDROID_TARGET (scripts/device.sh) says whose system: the log read is that one's (app: the
# app's files/ikernel.log, which has the swaps when files/ikernel.args says `--log` and
# `frames`, as after boot-wait.sh).
HERE=$(cd "$(dirname "$0")" && pwd)
. "$HERE/../env.sh"
gpu_target
P=$REPO/scripts/panel.sh
OUT=$GPU_OUT
mkdir -p "$OUT"
# The swipes go to whatever is in front: only when that is the panel (the phone's owner
# may have opened something else meanwhile).
if ! adb shell 'dumpsys activity activities | grep -a topResumedActivity' | grep -q 'dev.idroid.panel/'; then
  echo "drag.sh: the panel is not in front; nothing sent" >&2
  exit 1
fi
bash "$P" wake sleep 1 swipe 0.5 0.995 0.5 0.35 0.2 sleep 2 key home sleep 1.5 > /dev/null 2>&1
if [ "${1:-home}" = settings ]; then
  bash "$P" tap 0.615 0.69 sleep 3 > /dev/null 2>&1
  SW='for i in 1 2 3 4; do swipe 610 1900 610 800 500; swipe 610 800 610 1900 500; done'
elif [ "${1:-home}" = flick ]; then
  SW='for i in 1 2 3 4; do swipe 900 1328 300 1328 100; sleep 0.35; swipe 300 1328 900 1328 100; sleep 0.35; done'
elif [ "${1:-home}" = ends ]; then
  SW='for i in 1 2 3; do swipe 900 1328 300 1328 100; sleep 0.6; done; for i in 1 2 3 4; do swipe 300 1328 900 1328 100; sleep 0.6; done'
else
  SW='for i in 1 2 3 4; do swipe 1037 1328 183 1328 500; swipe 183 1328 1037 1328 500; done'
fi
swipe='swipe() {
  dumpsys window | grep -aF mCurrentFocus= | grep -qF " dev.idroid.panel/" || exit 1
  input swipe "$@" || exit 1
}'
# The swipes' coordinates above are for a 1220 x 2656 screen. Scale them to this phone's
# screen (`wm size`: its override size where one is set, else the physical size), so the same
# fractions of the screen are swiped on any phone (the Nothing Phone (2a) is 1084 x 2412).
# DRAG_SCREEN=WxH overrides the size read.
SCREEN=${DRAG_SCREEN:-$(adb shell wm size 2>/dev/null | tr -d '\r' | awk -F': ' '/Override size/{o=$2} /Physical size/{p=$2} END{print (o != "" ? o : p)}')}
SW_W=${SCREEN%x*}; SW_H=${SCREEN#*x}
case "$SW_W$SW_H" in ''|*[!0-9]*) SW_W=1220; SW_H=2656; echo "drag.sh: screen size not read; coordinates as for 1220 x 2656" >&2 ;; esac
if [ "$SW_W" != 1220 ] || [ "$SW_H" != 2656 ]; then
  SW=$(printf '%s' "$SW" | awk -v w="$SW_W" -v h="$SW_H" '{
    for (i = 1; i <= NF; i++) {
      if ($i == "swipe" && i + 4 <= NF) {
        printf "swipe %d %d %d %d", int($(i+1) * w / 1220 + 0.5), int($(i+2) * h / 2656 + 0.5), int($(i+3) * w / 1220 + 0.5), int($(i+4) * h / 2656 + 0.5)
        i += 4
      } else printf "%s", $i
      printf "%s", (i < NF ? " " : "")
    }
    printf "\n" }')
  echo "drag.sh: swipes scaled from 1220 x 2656 to ${SW_W} x ${SW_H}" >&2
fi
L=$(adb shell "dumpsys SurfaceFlinger --list | grep -a -o 'iDroid panel#[0-9]*' | head -1")
[ -n "$L" ] || { echo "drag.sh: no panel layer" >&2; exit 1; }
n0=$(dsh "grep -a -c 'frames:' $IOS_LOG")
adb shell "dumpsys SurfaceFlinger --latency-clear '$L'" >/dev/null || exit 1
(
# The GPU's clock and load, from the vendor's own node: KGSL's on Adreno, MTK's GED on
# Mali. Which one the phone has is not known here, so both are tried: the first that
# exists is read, and a phone with neither says so rather than printing nothing, which
# reads much like a GPU that never woke up.
GPU_CLOCK=
for n in /sys/class/kgsl/kgsl-3d0/gpuclk /sys/kernel/ged/hal/current_freqency; do
  if adb shell "su -c 'test -e $n'" > /dev/null 2>&1; then GPU_CLOCK=$n; break; fi
done
if [ -z "$GPU_CLOCK" ]; then
  echo "drag.sh: no GPU clock node (KGSL or MTK's GED) on this phone; the GPU's clock and load are not reported" >&2
else
  case "$GPU_CLOCK" in
    # MTK's GED: the clock as an index and a frequency in kHz (KGSL's is in Hz), the load
    # as a busy percentage and an idle one.
    */ged/*)
      adb shell "su -c 'i=0; while [ \$i -lt 20 ]; do echo \$(cat /sys/kernel/ged/hal/current_freqency) \$(cat /sys/kernel/ged/hal/gpu_utilization); sleep 0.2; i=\$((i+1)); done'" \
        | awk 'NF>=5{printf "%d/%d%% ", $2/1000, $3} END{print ""}'
      ;;
    # KGSL: the clock in kHz, the load as busy and total.
    *)
      adb shell 'su -c "i=0; while [ \$i -lt 20 ]; do echo \$(cat /sys/class/kgsl/kgsl-3d0/gpuclk) \$(cat /sys/class/kgsl/kgsl-3d0/gpubusy); sleep 0.2; i=\$((i+1)); done"' \
        | awk 'NF==3{printf "%d/%d%% ", $1/1000000, ($3>0? 100*$2/$3 : 0)} END{print ""}'
      ;;
  esac
fi
) &
clocks=$!
# SurfaceFlinger retains only about a second at 120 Hz. Read overlapping windows until
# the swipes finish, then collect the last outstanding presents. Watch our own adb
# process: on the phone the shell user cannot reliably signal a running su process.
adb shell "su -c '$swipe
  $SW'" >/dev/null &
drag=$!
status=0
{
  while kill -0 "$drag" 2>/dev/null; do
    adb shell "dumpsys SurfaceFlinger --latency '$L'" || status=1
    sleep 0.3
  done
  wait "$drag" || status=1
  sleep 0.05
  adb shell "dumpsys SurfaceFlinger --latency '$L'" || status=1
} > "$OUT/latency.txt"
wait "$clocks"
dsh "grep -a 'frames:' $IOS_LOG | tail -n +$((n0+1)) | cut -c1-${WIDTH:-100}"
if [ "$status" = 0 ]; then python3 "$HERE/present.py" "$OUT/latency.txt" || status=$?; fi
[ "${1:-home}" = settings ] && bash "$P" key home > /dev/null 2>&1
exit "$status"
