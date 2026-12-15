# iDroid on Nothing Phone (2a): GPU acceleration notes (branch `nothing-2a`)

Status as of 2026-12-15, build 555 (performance mode). Work in progress.

## Device
- Nothing Phone (2a), model A142, codename Pacman, MediaTek Dimensity 7200 Pro (mt6886)
- GPU: Mali-G610 MC4 (Valhall CSF), kbase kernel driver, coherency NONE
- Android 16, rooted with Magisk. Display 1084x2412 @ 120 Hz
- GPU clock via MTK GED: `/sys/kernel/ged/hal/{current_freqency,gpu_utilization,gpu_boost_level,custom_boost_gpu_freq}`, OPPs 360 to 1010 MHz

## Approach
- The vendor Mali Vulkan driver lacks `shaderInt64`, so the PanVK route was used (based on upstream PR #1366, Mesa PanVK over kbase).
- Guest iOS components are reused from the upstream beta APK (commit 3977ca2); no Mac/Xcode build needed.
- Install: keep firmware, swap the app with root. Later builds via `adb install -r` with the same debug key (`-d` to downgrade).
- Signing cert SHA-256: 9fe09d10090eb15368f97ae187c487fa3b35ef8780898d619c87809d8746fe5f
- Skipped upstream PRs: #1260, #1834, #1835, #1832, #1833, #1552, #1829, #1703.

## Commits on this branch (newest last, after the initial bring-up 2e09b7b..6f9058e)
- a892945 panvk 0011: import host memory with BASE_MEM_CACHED_CPU (kbase requires CPU-cached user buffers; fixes HOSTIMP errors)
- b72f700 drag.sh scales to `wm size`
- f4165a1 panvk 0012: variant A (552)
- e0bb6e5 reims-vgpu 0029: skip the host pointer import on panfrost (variant B, 553; user found it smoothest)
- 0c23a91 optimal tiled surfaces under PanVK (`IDROID_SURFACES_OPTIMAL=0` reverts)
- 68f1131, e64028b, 6e9ee34 root performance mode (555)

## Performance mode (555)
Settings toggle "Performance mode (root)", default on for mt6886/pacman/A142. Needs Magisk su grant for the app uid.
While iDroid is in front: `am kill-all`, trim-memory to background apps, oom_score_adj -900 and top-app cpuset/uclamp for iDroid processes, `gpu_boost_level=1`.
State saved in `/data/local/tmp/idroid-perf`. Restore: `sh /data/data/dev.idroid.panel/files/idroid-perf.sh restore`.
Deliberately not done: `drop_caches`, killing apps by name.

## Runtime knobs
- `files/gpu-host.args` (one per line, must include `-v`): `--env IDROID_SURFACES_OPTIMAL=0`, `--env PANVK_DEBUG=noafbc`, `--env M2V_TRACE_PASSES=16`, `--surface-ram 512`
- `files/ikernel.args`: `--log`, `frames` (per-swap timing)
- ikernel args used: `--phone-display 780x1688@2 --refresh 120`; env `CA_DISABLE_COMPUTE_BLUR=1`, `CA_DISABLE_BACKDROP_COMPUTE=1`
- Pipeline cache persists in `files/gpu/.cache`
- Reduce Transparency in guest Settings > Accessibility may help (untested)

## Benchmark method
8 swipes `su -c 'input swipe 921 1206 163 1206 500'` and back with iDroid focused; read the `iDroid panel#N` layer from `dumpsys SurfaceFlinger --latency` plus gpu-host "frame hint" lines.

| Build | fps | Frame hint |
|---|---|---|
| 549 baseline | 20.2 | 22-33 ms |
| 551 (host import fix) | ~19 | ~73 ms |
| 552 A | 16-20 | 84-87 ms |
| 553 B | 19-23 | 83-89 ms |
| 554 | 20-23.5 | 58-66 ms |
| 555 perf mode | 10.5-21.6 | 66-68 ms |

Expectations: 60 fps unlikely on MC4; ~30 steady looks reachable. Reference: Xiaomi 13T G610 MC6 46-47 fps (PR #1941), Redmi K50 G610 MC6 35-45 fps.

## Key finding / next step
gpu-host "delivery" lines show completions reach backboardd p50 27-63 ms (p95 up to 150 ms) after the GPU finished them. The bottleneck is completion/fence delivery latency (polling or sleep loop in the wait path across gpu-host / reims-vgpu / PanVK kbase CSF sync), not shading. backboardd submits ~10-40 command buffers/s, 54-143 render passes, 650-1800 draws per second. GPU timestamps read 0.0 ms (uncalibrated on PanVK/G610).
Next: fix the wait path to get delivery p50 under 5 ms (planned build 556), make GPU timestamps work.

## Other observations
- Memory pressure: PSI full avg60 ~17%, kswapd ~92% CPU, ~2.4 GB zram; LMKD killed guest extensions. Close apps, avoid live wallpapers.
- Camera works (earlier failure was likely memory pressure). Format 546 (MTLPixelFormatRGB10_420_2P_PACKED) is unsupported.
- Spotlight / Control Center crashed once on 555, then worked.

## Safety notes
- Never uninstall `dev.idroid.panel` without first moving `files` and `shared_prefs` to `/data/data/.idroid-keep*` (not `/data/local/tmp`: EXDEV copy, 128 GB sparse disk).

## Build 556 (built, pending phone test)
- Finding: the "delivery" p50 27-63 ms numbers are unreliable. `kbase_kmod.c:492` sets `timestamp_frequency = 0`, so PanVK reports `timestampPeriod` 0, metal2vulkan (`times.rs`) turns every GPU span into 0 and places GPU end at GPU start; gpu-host `note_delivery` therefore measures from GPU start (includes queueing and GPU work).
- Fix 1: kbase measures the GPU timestamp frequency at startup via `KBASE_IOCTL_GET_CPU_GPU_TIMEINFO` (two samples 20 ms apart, rounded to 13/19.2/24/26/38.4 MHz). Log: `kbase: GPU timestamp frequency N Hz`.
- Fix 2: event-driven wait-any for emulated timeline semaphores (`vk_sync_timeline_wait_many`, ported from mali-panvk PR #42) replaces a busy spin in `vk_sync.c` used by the completion thread.
- Remaining suspects if delivery is still high: kbase sync wait-any loops with `sched_yield` (`panvk_physical_device.c:954`); 20 ms inline wait slices.
- APK sha256 863b493e18a0456d8d5bf2264baf604c1963fe6f8101bdc9abe9595db68a9491; only `libvulkan_panfrost.so` differs from 555.
- To check: the frequency log line, non-zero "the GPU ran" in delivery lines, and `frames:` lines with `--log` + `frames` in `files/ikernel.args`.

### 556 result (2026-12-15 4:27 IST)
On the phone 556 felt worse than 555, and Spotlight and Control Center broke again. Rolled back to 555 (`adb install -r -d`). The timestamp frequency fix logged 13 MHz correctly; the timeline wait-any port (vk_sync_timeline_wait_many) is the likely regression. Next: revert only the wait-any part and keep the frequency fix.

### 557 A/B (2026-12-15 ~4:50-5:00 IST)
- 557 capture: GPU work per frame is the main cost during swipes (13-17 ms GPU, 6-8 render passes, single buffers up to 50-56 ms), ~9-10 fps; real delivery p50 0-1 ms (ruled out); 0x105 Submit waits add ~3-4 ms/frame.
- A, `IDROID_GPU_TIMESTAMPS=0`: ~22.5 fps swipes but home icons stayed blank (less drawing, so not a clean win).
- B, timestamps on + `PANVK_DEBUG=noafbc`: 5.8-6.3 ms GPU per swap, but the run was contaminated by a slow boot; needs a clean rerun.
- Home icons appear slowly after a cold boot (~2+ min) on 557.
- Write args files via adb push + su cp (not inline printf through su; the escapes get lost). Restore to 555: `adb install -r -d idroid-nothing-2a-555.apk` and remove files/gpu-host.args and files/ikernel.args.
- Next: clean noafbc rerun, find the costly passes with M2V_TRACE_PASSES, investigate 0x105 Submit blocking.

## Build 558

What the 555–557 notes measure, checked against the code:

- The window server is already on the GPU when the host is up. `kernel/loader.cpp` puts QuartzCore's software-renderer patch back, and the panel's pictures are the GPU's own buffers (`display_out.hpp` does not copy pixels on the CPU). What is still not the Mali GPU, on purpose, because turning it on has broken a boot or made swipes slower:
  - SwiftUI's RenderBox (`RB_DISABLE_GPU=1`): widgets and some rounded corners. Framebuffer fetch used to come out black; PanVK's tile-image path is fixed, but Spotlight and Control Center go through RenderBox, so this stays on.
  - Compressed CG images (`CA_DISABLE_COMPRESSED_CG_IMAGES=1`): the guest would wrap the compressed bytes as a texture in place, which this host cannot do.
  - Core Animation's blurs (`CA_DISABLE_COMPUTE_BLUR=1`, `CA_DISABLE_BACKDROP_COMPUTE=1`): still GPU render passes. The compute form emulates an imageblock and was the slower one on Adreno. On this GPU the full-screen render-pass blur is a candidate for the 50 ms command buffers; it stays the 555 path until an A/B says otherwise.
  - Guest pages are copied instead of imported by pointer (reims-vgpu patch 0029). A pointer import kbase accepts is not IO-coherent here and tripled swap-to-picture time.
  - The swapchain is linear (`CPU_READ_OFTEN`). AFBC on the window buffers was noise or black.
- Build 556's timeline wait-any stays reverted. It is what broke Spotlight and Control Center.
- Build 557 turned GPU timestamp queries on for every command buffer (a non-zero `timestampPeriod`). That is the only GPU-path difference from 555. Metal2vulkan writes a query per command buffer, which on Mali CSF splits tiler work. The ~22 fps figure with `IDROID_GPU_TIMESTAMPS=0` was taken before icons had been drawn (they take about two minutes on a cold boot, while pipelines compile); 555 draws those icons with the frequency left at 0, so the queries are not what paints them. They are what made 557 slower than 555.
- Selector `0x105` is `kRgfxAccelMethodSubmit`: creates and destroys the guest waits for, not the draw submit. While the control ring is full, gpu-host slept 50 µs and then 1 ms per spin. That is the 3–4 ms/frame, on top of the Vulkan object work itself.
- The app's rendering quality defaults to 3× (1170×2532, about 3.0 MP). The 555 swipe table was taken at `--phone-display 780x1688@2` (about 1.3 MP). At 3× the same fragment work is about 2.25× larger, which lands on the 9–10 fps 557 capture if that run did not force 2×. AFBC stays on: build 554's optimal (AFBC) surfaces beat linear in-place on swap-to-picture, and the `noafbc` 5.8 ms sample was the boot logo.

What 558 changes, each reversible:

- PanVK measures the timestamp frequency only when `IDROID_GPU_TIMESTAMPS=1` (patch 0014). The default matches 555: no per-command-buffer queries. `=1` is how a swipe is timed.
- On mt6886 / pacman / A142, rendering quality defaults to 2× when Settings has not chosen. 3× is still in Settings → Rendering quality. An `ikernel.args` `--phone-display` still wins.
- Performance mode, already the default on this phone, also writes `1010000` (1010 MHz, kHz) to `custom_boost_gpu_freq` and puts the old value back. `touch /data/local/tmp/idroid-no-gpu-lock` keeps boost level 1 only.
- gpu-host yields, then sleeps 50 µs, and uses 1 ms only if the control ring is still full. `-v` adds `control ring waited N ms` on the calls line.
- `IDROID_MERCURY_MSAA=1` (guest env) draws the wallpaper poster at one sample instead of the 4× substitute. Unset keeps 555's 4× poster.

### On-device test

Build an APK that includes this tree's `libvulkan_panfrost.so`, `libgpuhost.so` and `reims-graphics.bundle` (the Java defaults apply even without those; the timestamp and poster switches do not). Install over 555 with the same debug key: `adb install -r build/apk/idroid.apk`. Force-stop and reopen so the new scale and perf script are the ones that boot.

Do not judge a swipe until the home icons are on screen (about two minutes the first time; the Mesa and metal2vulkan caches are under `files/gpu/.cache`). Spotlight and Control Center should open, and the icons should be the same set as 555.

Leave `files/gpu-host.args` and `files/ikernel.args` absent for the default run. Then:

```sh
# Clock during swipes. Expect a figure near 1010, and the busy percentage.
adb shell su -c 'cat /sys/kernel/ged/hal/current_freqency /sys/kernel/ged/hal/gpu_boost_level /sys/kernel/ged/hal/custom_boost_gpu_freq'
# 8 swipes, as in the table above. iDroid must be in front.
su -c 'input swipe 921 1206 163 1206 500'   # and back; or gpu/perf/drag.sh home
adb shell dumpsys SurfaceFlinger --latency 'iDroid panel#N'
```

`files/ikernel.log` should contain `phone-display` handling of `780x1688@2` (log the ikernel command from the app, or check Settings shows 2× · 780x1688). Expect swipe fps in 555's band or better (about 15–22), not 557's 9–10, with icons visible. gpu-host.log should not contain `kbase: GPU timestamp frequency` on this run.

A/B, one change at a time, icons up, same swipes. Write the args with `adb push` and `su cp` into the app's `files/` (a `printf` piped through `su` drops the escapes). Roll back with `adb install -r -d` of the 555 APK and by deleting `files/gpu-host.args`, `files/ikernel.args` and `/data/local/tmp/idroid-no-gpu-lock`.

1. Timestamps, to name the costly passes. `files/gpu-host.args` (must include `-v`):
   ```
   -v
   --env IDROID_GPU_TIMESTAMPS=1
   --env M2V_TRACE_PASSES=1
   ```
   `files/ikernel.args`: `--log` and `frames`, each on its own line. Expect `kbase: GPU timestamp frequency` near 13000000, delivery lines whose "the GPU ran" is non-zero, and pass lines. A pass near 50 ms is the one to keep; the boot logo is not that pass.
2. AFBC off, timestamps still on so the same passes can be compared. Add `--env PANVK_DEBUG=noafbc` to `files/gpu-host.args`. Expect the swipe GPU time to drop if AFBC was the tax, and the picture to stay intact (no black glass, no noise). `IDROID_SURFACES_OPTIMAL=0` is the linear-in-place fallback from 554 and was slower; leave it unset.
3. Poster at one sample. Add to `files/ikernel.args`: `--system-env IDROID_MERCURY_MSAA=1`. The wallpaper should still be there, with harder edges, and its pass should shrink. If the wallpaper is black, remove the line.
4. GPU clock pin off: `adb shell su -c 'touch /data/local/tmp/idroid-no-gpu-lock'`, force-stop, reopen. If `current_freqency` was not near 1010 MHz with the pin, the GED node did not take kHz and the pin should stay off.
5. RenderBox on the GPU, or compute blurs, only after the default run is intact. `files/gpu-flags`, one word a line: `renderbox-gpu` omits `RB_DISABLE_GPU=1` (widgets; Spotlight and Control Center draw this way, so stop if either breaks), `compute-blur` omits `CA_DISABLE_COMPUTE_BLUR` and `CA_DISABLE_BACKDROP_COMPUTE` (still the GPU, the imageblock form). Delete the file to return to 555's CPU RenderBox and render-pass blurs. A later `--system-env CA_DISABLE_COMPUTE_BLUR=0` does not turn the blur back on: Core Animation treats the variable as present.
