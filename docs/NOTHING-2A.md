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
- Signing cert SHA-256 of builds 555 and 557 (machine-local "CN=iDroid debug"): 9fe09d10090eb15368f97ae187c487fa3b35ef8780898d619c87809d8746fe5f
- From build 558 the APK is signed with the committed public debug key `keys/idroid-debug.p12` (alias `throwaway`, store and key password `android`, cert SHA-256 `0D:DF:63:2A:EA:C0:89:45:CF:EA:D0:02:92:50:78:2F:04:1E:05:D4:3E:6A:D8:8B:F2:C3:8B:F4:60:9C:5E:AA`, CN "THROWAWAY 558 not project key"). Later 558 builds `adb install -r` over each other. Moving from 555 or 557 needs an uninstall and a root data restore, because those APKs used the older machine-local key. This key is public and is not a release key. `IDROID_KEYSTORE` names another file.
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

### 557 clean noafbc rerun (2026-12-15 08:36–08:43 IST)
Home was settled before measuring. Two swipe runs, timestamps on, `PANVK_DEBUG=noafbc`. Icons rendered.

| | This run | 557 baseline |
| --- | --- | --- |
| GPU per command buffer | 15.3 / 17.0 ms | 13–17 ms |
| fps (ikernel swaps/s ; SurfaceFlinger) | 20.0/19.9 ; 18.8/20.0 | ~9–10 |
| passes per frame | 3.8 | ~8 |
| draws per frame | ~65 | ~69 |
| longest command buffer | 44–50 ms | 56 ms |
| delivery p50 | ~1 ms | 0–1 ms |
| 0x105 Submit | ~0.8 ms each, 0.1–0.3 ms/frame | ~2.5 ms each, ~4 ms/frame |

Per-buffer GPU time did not move, so the 5.8–6.3 ms sample was the boot logo. AFBC is not the main shading cost on a settled home screen.

Fps roughly doubled while passes per frame roughly halved. That run is not an AFBC A/B by itself: the panel was at 60 Hz (earlier captures 120 Hz) and ikernel was started with `--refresh 30` (the benchmark notes used `--refresh 120`). A 30 Hz guest beat caps Core Animation at 30 frames a second. This panel has no 30 Hz mode, so SurfaceFlinger stayed at 60, and the ~20 fps figure is the guest's own rate. The app does not default `--refresh` to 30. The last `--refresh` on the ikernel command wins, and `files/ikernel.args` is appended after the app's options. Settings → refresh rate "30 Hz" is the other way the app itself passes 30. The live command is `tr '\0' ' ' < /proc/$(pidof libikernel.so)/cmdline`.

About 210 s in, backboardd aborted (`Metal failed to build render pipeline`). gpu-host refused `fixed_frag_lph_cph` as `TwoPlaneBlend` on attachment format 550 (`RGB10A8_2P_XR10`). SpringBoard, Spotlight, PosterBoard and about 25 widget and poster extensions were killed (signal 9) and restarted. The redraw after that restart was a lighter scene (~24 fps, ~6.6 ms GPU per command buffer, 1.8 passes, 9 draws per frame). `noafbc` might have provoked the build of that pipeline; that is not confirmed. The same pipeline is what Core Animation uses to blend a wide-color layer into a two-plane XR10 target.

metal2vulkan evaluates that blend in the fragment shader only when the device has `VK_EXT_rasterization_order_attachment_access` (metal2vulkan patch 0020). The one blend lowered without that feature is multiply (`DestinationColor`, `Zero`, `Add`; patch 0033). This PanVK does not advertise rasterization-order color attachment access, so any other blend of format 550 is refused and backboardd treats the failure as fatal. On Mali-G615 the same pipeline is refused for missing `dualSrcBlend` and restarts iOS (#472); here the logged cause is `TwoPlaneBlend`. Accepting it with the wrong factors would composite wide-color layers incorrectly. Supporting it is either advertising that Vulkan feature from PanVK, where the G610 can order attachment reads, or lowering this pipeline's actual factors the way multiply was lowered. The refusal line in `gpu-host.log` is the record to keep.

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
- The app's rendering quality defaults to 3× (1170×2532, about 3.0 MP). The 555 swipe table was taken at `--phone-display 780x1688@2` (about 1.3 MP). At 3× the same fragment work is about 2.25× larger. AFBC stays on: the clean noafbc rerun left per-buffer GPU time at 15–17 ms, and build 554's optimal surfaces beat linear in-place on swap-to-picture.
- `fixed_frag_lph_cph` on format 550 is still refused (`TwoPlaneBlend`). Build 558 does not accept that pipeline. A wrong blend would paint wide-color layers incorrectly, and backboardd aborts when the build fails. The test below watches for that line.

What 558 changes, each reversible:

- The APK is signed with `keys/idroid-debug.p12` (see Approach). Builds 555 and 557 used a different machine-local key, so the first 558 install cannot `adb install -r` over them.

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
2. AFBC is closed as a per-buffer win (15–17 ms with `noafbc`, same as the 557 baseline). Do not expect GPU milliseconds to fall. Repeat it only at the same `--refresh` and panel rate as the comparison run, and grep `gpu-host.log` for `fixed_frag_lph_cph` / `TwoPlaneBlend`. `IDROID_SURFACES_OPTIMAL=0` is the linear-in-place fallback from 554 and was slower; leave it unset.
3. Refresh, before scoring fps:
   ```sh
   adb shell su -c 'tr "\0" " " < /proc/$(pidof libikernel.so)/cmdline'
   adb shell dumpsys display | grep -a -E 'fps=|refreshRate|peak_refresh'
   ```
   The last `--refresh` on that command is the guest beat. A 30 Hz beat on a 60 Hz panel is a different workload from `--refresh 120` on a 120 Hz panel. Settings → refresh rate "Auto", and no `--refresh` in `files/ikernel.args`, is the app's own rate (the panel peak, 120 Hz on this phone unless `peak_refresh_rate` says otherwise).
4. `fixed_frag_lph_cph`. After a few minutes, including opening an app and going Home:
   ```sh
   adb shell su -c 'grep -a -E "fixed_frag_lph_cph|TwoPlaneBlend" /data/data/dev.idroid.panel/files/gpu-host.log'
   ```
   A hit means backboardd was refused the format 550 blend and may have aborted. Spotlight and Control Center restart after that; a high fps in the minute after the abort is the lighter redraw, not the swipe.
5. Poster at one sample. Add to `files/ikernel.args`: `--system-env IDROID_MERCURY_MSAA=1`. The wallpaper should still be there, with harder edges, and its pass should shrink. If the wallpaper is black, remove the line.
6. GPU clock pin off: `adb shell su -c 'touch /data/local/tmp/idroid-no-gpu-lock'`, force-stop, reopen. If `current_freqency` was not near 1010 MHz with the pin, the GED node did not take kHz and the pin should stay off.
7. RenderBox on the GPU, or compute blurs, only after the default run is intact. `files/gpu-flags`, one word a line: `renderbox-gpu` omits `RB_DISABLE_GPU=1` (widgets; Spotlight and Control Center draw this way, so stop if either breaks), `compute-blur` omits `CA_DISABLE_COMPUTE_BLUR` and `CA_DISABLE_BACKDROP_COMPUTE` (still the GPU, the imageblock form). Delete the file to return to 555's CPU RenderBox and render-pass blurs. A later `--system-env CA_DISABLE_COMPUTE_BLUR=0` does not turn the blur back on: Core Animation treats the variable as present.
