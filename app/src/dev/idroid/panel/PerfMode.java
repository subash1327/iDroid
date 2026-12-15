// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import android.content.Context;
import android.os.Build;
import android.util.Log;
import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Performance mode (root): while the panel is in front, through su, cached background apps are
 * killed (am kill-all), other background app processes are asked to release memory (am send-trim-memory, never system, launcher, keyboard or Magisk), and iDroid's own processes (the app, gpu-host, every libikernel.so) are
 * put in the top-app cpuset with oom_score_adj -900, and the top-app group gets a uclamp floor.
 * Everything changed is recorded by the script and put back on pause, on exit, and, if the app
 * died first, at the next start. Off unless su answers; on by default on the Nothing Phone (2a).
 */
final class PerfMode {
    static final String PREFS = "panel", KEY = "perf_mode";
    private static final String TAG = "idroid-perf";
    private static final ExecutorService WORK = Executors.newSingleThreadExecutor();
    private static Boolean root;

    private static final String SCRIPT = String.join("\n",
        "#!/system/bin/sh",
        "# iDroid performance mode (root), run while the panel is in front.",
        "#   idroid-perf.sh start UID     apply, and keep re-applying to new processes",
        "#   idroid-perf.sh stop          undo everything recorded",
        "#   idroid-perf.sh restore       same, for a run a crash or kill left behind",
        "# Every value changed is recorded under $S before it is changed.",
        "S=/data/local/tmp/idroid-perf",
        "PKG=dev.idroid.panel",
        "",
        "ours() {",
        "  uid=$1",
        "  for p in /proc/[0-9]*; do",
        "    pid=${p#/proc/}",
        "    [ \"$(stat -c %u \"$p\" 2>/dev/null)\" = \"$uid\" ] || continue",
        "    cmd=$(tr '\\0' ' ' < \"$p/cmdline\" 2>/dev/null)",
        "    case \"$cmd\" in",
        "      \"$PKG\"|\"$PKG\":*|*libgpuhost.so*|*libikernel.so*|*ikernel*) echo \"$pid\" ;;",
        "    esac",
        "  done",
        "}",
        "",
        "top_cpuset() {",
        "  for d in /dev/cpuset/top-app /sys/fs/cgroup/cpuset/top-app; do",
        "    [ -e \"$d/tasks\" ] && { echo \"$d\"; return; }",
        "  done",
        "}",
        "",
        "protected_proc() {",
        "  # Never touch system_server, the launcher, the keyboard, Magisk, or anything persistent.",
        "  case \"$1\" in",
        "    \"\"|system_server|*systemui*|*launcher*|*home*|*inputmethod*|*.ime*|*latin*|*keyboard*|*magisk*|*zygote*|surfaceflinger|init) return 0 ;;",
        "  esac",
        "  return 1",
        "}",
        "",
        "trim() {",
        "  uid=$1",
        "  # Processes that are not cached (services, previous apps) are asked to release memory",
        "  # instead of being killed. Only app uids (>= 10000) are asked.",
        "  for p in /proc/[0-9]*; do",
        "    pid=${p#/proc/}",
        "    u=$(stat -c %u \"$p\" 2>/dev/null) || continue",
        "    [ \"$u\" -ge 10000 ] 2>/dev/null || continue",
        "    [ \"$u\" = \"$uid\" ] && continue",
        "    adj=$(cat \"$p/oom_score_adj\" 2>/dev/null) || continue",
        "    [ \"$adj\" -ge 500 ] 2>/dev/null || continue",
        "    cmd=$(tr '\\0' ' ' < \"$p/cmdline\" 2>/dev/null)",
        "    cmd=${cmd%% *}",
        "    protected_proc \"$cmd\" && continue",
        "    case \"$cmd\" in *.*) ;; *) continue ;; esac",
        "    am send-trim-memory \"$pid\" RUNNING_CRITICAL >/dev/null 2>&1",
        "  done",
        "}",
        "",
        "pin() {",
        "  uid=$1",
        "  top=$(top_cpuset)",
        "  for pid in $(ours \"$uid\"); do",
        "    if ! grep -qs \"^$pid \" \"$S/oom\"; then",
        "      echo \"$pid $(cat /proc/$pid/oom_score_adj 2>/dev/null)\" >> \"$S/oom\"",
        "    fi",
        "    echo -900 > /proc/$pid/oom_score_adj 2>/dev/null",
        "    if [ -n \"$top\" ]; then",
        "      if ! grep -qs \"^$pid \" \"$S/cpu\"; then",
        "        old=$(grep cpuset /proc/$pid/cgroup 2>/dev/null | head -1 | cut -d: -f3)",
        "        echo \"$pid ${old:-/foreground}\" >> \"$S/cpu\"",
        "      fi",
        "      for t in /proc/$pid/task/*; do echo \"${t##*/}\" > \"$top/tasks\" 2>/dev/null; done",
        "    fi",
        "  done",
        "  # uclamp: a floor on the top-app group, where the kernel has one.",
        "  for f in /dev/cpuctl/top-app/cpu.uclamp.min /sys/fs/cgroup/cpu/top-app/cpu.uclamp.min /sys/fs/cgroup/top-app/cpu.uclamp.min; do",
        "    [ -f \"$f\" ] || continue",
        "    grep -qs \"^ucg \" \"$S/uc\" || echo \"ucg $f $(cat \"$f\" 2>/dev/null)\" >> \"$S/uc\"",
        "    echo 30.00 > \"$f\" 2>/dev/null || echo 30 > \"$f\" 2>/dev/null",
        "    break",
        "  done",
        "}",
        "",
        "GED=/sys/kernel/ged/hal/gpu_boost_level",
        "FREQ=/sys/kernel/ged/hal/custom_boost_gpu_freq",
        "# Touch this to keep boost level 1 and not pin the top OPP (1010 MHz, in kHz).",
        "NOLOCK=/data/local/tmp/idroid-no-gpu-lock",
        "boost() {",
        "  # MTK GED GPU boost level 1 while the panel is in front; the old value is put back after.",
        "  # On the 2a the level alone does not hold the top OPP. Pin 1010 MHz unless $NOLOCK exists.",
        "  [ -f \"$GED\" ] || return 0",
        "  echo \"ged $(cat \"$GED\" 2>/dev/null)\" > \"$S/ged\"",
        "  echo 1 > \"$GED\" 2>/dev/null",
        "  if [ ! -f \"$NOLOCK\" ] && [ -f \"$FREQ\" ]; then",
        "    echo \"freq $FREQ $(cat \"$FREQ\" 2>/dev/null)\" >> \"$S/ged\"",
        "    echo 1010000 > \"$FREQ\" 2>/dev/null",
        "  fi",
        "}",
        "",
        "restore() {",
        "  [ -d \"$S\" ] || return 0",
        "  if [ -f \"$S/loop\" ]; then",
        "    lp=$(cat \"$S/loop\")",
        "    [ -n \"$lp\" ] && kill \"$lp\" 2>/dev/null",
        "    rm -f \"$S/loop\"",
        "  fi",
        "  while read pid val; do",
        "    [ -n \"$val\" ] && [ -d \"/proc/$pid\" ] && echo \"$val\" > \"/proc/$pid/oom_score_adj\" 2>/dev/null",
        "  done < \"$S/oom\" 2>/dev/null",
        "  while read pid old; do",
        "    [ -d \"/proc/$pid\" ] || continue",
        "    for d in /dev/cpuset /sys/fs/cgroup/cpuset; do",
        "      [ -e \"$d$old/tasks\" ] || continue",
        "      for t in /proc/$pid/task/*; do echo \"${t##*/}\" > \"$d$old/tasks\" 2>/dev/null; done",
        "      break",
        "    done",
        "  done < \"$S/cpu\" 2>/dev/null",
        "  while read kind f val; do",
        "    [ \"$kind\" = ucg ] && [ -n \"$val\" ] && echo \"$val\" > \"$f\" 2>/dev/null",
        "  done < \"$S/uc\" 2>/dev/null",
        "  if [ -f \"$S/ged\" ]; then",
        "    while read kind a b; do",
        "      case \"$kind\" in",
        "        ged) echo \"${a:-0}\" > \"$GED\" 2>/dev/null ;;",
        "        freq) echo \"${b:-0}\" > \"$a\" 2>/dev/null ;;",
        "      esac",
        "    done < \"$S/ged\"",
        "  fi",
        "  rm -rf \"$S\"",
        "}",
        "",
        "case \"$1\" in",
        "  start)",
        "    restore",
        "    mkdir -p \"$S\"",
        "    # Cached background apps are killed. am kill-all leaves foreground, visible,",
        "    # perceptible, persistent and system processes alone.",
        "    am kill-all >/dev/null 2>&1",
        "    trim \"$2\"",
        "    boost",
        "    pin \"$2\"",
        "    ( echo $$ > \"$S/loop\"; while [ -d \"$S\" ]; do sleep 5; [ -d \"$S\" ] || break; pin \"$2\"; [ -f \"$GED\" ] && [ \"$(cat \"$GED\" 2>/dev/null)\" != 1 ] && echo 1 > \"$GED\" 2>/dev/null; [ ! -f \"$NOLOCK\" ] && [ -f \"$FREQ\" ] && echo 1010000 > \"$FREQ\" 2>/dev/null; done ) >/dev/null 2>&1 &",
        "    ;;",
        "  stop|restore) restore ;;",
        "esac",
        "exit 0",
        "",
        "");

    static boolean defaultOn() {
        String hw = (Build.HARDWARE + " " + Build.BOARD + " " + Build.DEVICE + " " + Build.MODEL).toLowerCase();
        return hw.contains("mt6886") || hw.contains("pacman") || hw.contains("a142");
    }

    static boolean enabled(Context c) {
        return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY, defaultOn());
    }

    private static File script(Context c) throws Exception {
        File f = new File(c.getFilesDir(), "idroid-perf.sh");
        try (FileOutputStream o = new FileOutputStream(f)) {
            o.write(SCRIPT.getBytes(StandardCharsets.UTF_8));
        }
        return f;
    }

    private static boolean su(String command) {
        Process p = null;
        try {
            p = new ProcessBuilder("su", "-c", command).redirectErrorStream(true).start();
            java.io.ByteArrayOutputStream b = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = p.getInputStream().read(buf)) > 0) b.write(buf, 0, n);
            byte[] out = b.toByteArray();
            boolean ok = p.waitFor() == 0;
            if (!ok) Log.w(TAG, command + ": " + new String(out, StandardCharsets.UTF_8).trim());
            return ok;
        } catch (Exception e) {
            return false;
        } finally {
            if (p != null) p.destroy();
        }
    }

    private static synchronized boolean rooted() {
        if (root == null) root = su("id -u") && true;
        return root;
    }

    /** At the app's start: undo what a previous run that died left behind. */
    static void recover(Context c) {
        Context app = c.getApplicationContext();
        WORK.execute(() -> {
            if (new File("/data/local/tmp/idroid-perf").exists() && rooted()) {
                try { su("sh " + script(app).getPath() + " restore"); } catch (Exception e) { Log.w(TAG, "restore", e); }
            }
        });
    }

    /** The panel came to the front. */
    static void start(Context c) {
        if (!enabled(c)) return;
        Context app = c.getApplicationContext();
        int uid = android.os.Process.myUid();
        WORK.execute(() -> {
            if (!rooted()) return;
            try { su("sh " + script(app).getPath() + " start " + uid); } catch (Exception e) { Log.w(TAG, "start", e); }
        });
    }

    /** The panel left the front, or ended. */
    static void stop(Context c) {
        Context app = c.getApplicationContext();
        WORK.execute(() -> {
            if (root != null && !root) return;
            if (!new File("/data/local/tmp/idroid-perf").exists()) return;
            if (!rooted()) return;
            try { su("sh " + script(app).getPath() + " stop"); } catch (Exception e) { Log.w(TAG, "stop", e); }
        });
    }
}
