#!/bin/bash
# SPDX-License-Identifier: GPL-3.0-or-later
#
# nothing-2a-probe.sh [OUTFILE]: collects what decides the GPU path on a Nothing Phone (2a)
# (Dimensity 7200 Pro, MT6886, Mali-G610 MC4) over adb, into one file (default
# nothing-2a-probe-<serial>-<date>.txt). Read-only on the phone. Root (su) is used only for
# the reads that need it, and skipped where su is missing.
#   ANDROID_SERIAL   the phone, where more than one is attached
set -u
command -v adb >/dev/null || { echo "adb not found" >&2; exit 1; }
SERIAL=$(adb get-serialno 2>/dev/null)
OUT=${1:-nothing-2a-probe-${SERIAL:-device}-$(date +%Y%m%d-%H%M%S).txt}
sh_() { adb shell "$@" 2>&1 | tr -d '\r'; }
root_() { adb shell "su -c '$*'" 2>&1 | tr -d '\r'; }
HAVE_ROOT=0
[ "$(root_ id -u)" = 0 ] && HAVE_ROOT=1

{
  echo "# nothing-2a-probe $(date '+%Y-%m-%d %H:%M:%S %z') serial=$SERIAL root=$HAVE_ROOT"
  echo
  echo "## properties"
  for p in ro.build.version.release ro.build.version.sdk ro.build.display.id ro.build.fingerprint \
           ro.hardware.vulkan ro.board.platform ro.soc.model ro.soc.manufacturer ro.hardware \
           ro.product.model ro.product.device ro.vendor.build.fingerprint; do
    echo "$p=$(sh_ getprop $p)"
  done
  echo
  echo "## kernel"
  sh_ uname -a
  echo
  echo "## /dev/mali0"
  sh_ ls -l /dev/mali0
  echo
  echo "## kbase version / gpu info"
  for f in /sys/module/mali_kbase/version /sys/module/mali_kbase_mt6886/version \
           /sys/class/misc/mali0/device/gpuinfo /sys/devices/platform/soc/*.mali/gpuinfo; do
    v=$(if [ $HAVE_ROOT = 1 ]; then root_ "cat $f 2>/dev/null"; else sh_ "cat $f 2>/dev/null"; fi)
    [ -n "$v" ] && echo "$f: $v"
  done
  dmesg_=$(if [ $HAVE_ROOT = 1 ]; then root_ "dmesg 2>/dev/null | grep -i -m5 'mali\|kbase'"; else sh_ "dmesg 2>/dev/null | grep -i -m5 'mali\|kbase'"; fi)
  [ -n "$dmesg_" ] && { echo "dmesg:"; echo "$dmesg_"; }
  echo
  echo "## installed iDroid"
  sh_ "dumpsys package dev.idroid.panel | grep -E 'versionName|versionCode|firstInstallTime|lastUpdateTime'"
  sh_ "pm path dev.idroid.panel"
  echo
  echo "## CPU / memory"
  sh_ "grep -c ^processor /proc/cpuinfo; grep MemTotal /proc/meminfo"
  echo
  echo "## display modes"
  sh_ "dumpsys display | grep -o -E 'fps=[0-9.]+' | sort -u"
  echo
  echo "## GPU clock nodes (MTK GED)"
  for n in /sys/kernel/ged/hal/current_freqency /sys/kernel/ged/hal/gpu_utilization; do
    echo "$n: $([ $HAVE_ROOT = 1 ] && root_ "test -e $n && echo present || echo absent" || sh_ "test -e $n && echo present || echo 'absent or unreadable'")"
  done
  echo
  echo "## cmd gpu vkjson"
  sh_ cmd gpu vkjson
} > "$OUT"
echo "wrote $OUT"
