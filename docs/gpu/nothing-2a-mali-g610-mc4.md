# The Nothing Phone (2a): Mali-G610 MC4 on the Dimensity 7200 Pro (MT6886)

The 2a's GPU is the Mali-G610 MC4, the same v10 "Valhall CSF" design as the Mali-G610 MC6 of
the Redmi K50 in [mali-g610-panvk.md](mali-g610-panvk.md), with four shader cores instead of
six. It draws for iOS the same way: Mesa's PanVK over Arm's kbase kernel driver (`/dev/mali0`),
loaded by `gpu-host --driver`, without root.

## What the phone reports

From the phone (Android 16, Nothing OS B4.1-260928-1157, `ro.board.platform` `mt6886`, kernel
5.15.197-android13-8; `/dev/mali0` is `crw-rw-rw- system graphics`; kbase's gpuinfo says
"Mali-G610 4 cores r0p0 0xA867"), its vendor driver as `cmd gpu vkjson` shows it:

| | Vendor driver (Mali-G610 MC4) |
| --- | --- |
| `apiVersion` | 1.3.219 |
| `shaderInt64` | false |
| `VK_EXT_external_memory_host` | not listed |
| `VK_EXT_robustness2` | not listed |
| `dualSrcBlend`, `logicOp` | false, false |
| compute workgroup invocations | 1024 |
| subgroup size | 16 (min = max = 16) |
| memory | one device-local heap; 3 memory types |

`shaderInt64` and `VK_EXT_external_memory_host` are part of metal2vulkan's floor, so the vendor
driver is refused and PanVK is the driver that can draw. The app tries the vendor driver first,
is refused, and then tries the package's PanVK (`app/src/.../Gpu.java`); `files/gpu-driver`
remembers the one that took the device.

## What depends on the core count

Nothing in this tree is written for six cores, the Redmi K50, the MT6895 or the MC6:

- PanVK reads the shader core mask from kbase (`shader_present`) and sizes thread-local storage
  by the highest core ID in it (`pan_query_core_id_range`), so four cores, contiguous or not,
  need no setting. `PANVK_TLS_SPARSE=0` (tiann/iDroid#1260) is an option of another PanVK build
  for the MT6895's sparse mask; the PanVK built here (`gpu/sources.lock`, `gdkssm/panvk`) does
  not read it.
- The shim picks PanVK by the presence of `/dev/mali0` and `libvulkan_panfrost.so`, not by SoC.
- The refresh rate given to iOS is the panel's (`Gpu.java`, `allowedRate`), capped at 60 Hz only
  under the small floor. PanVK on the G610 is above the standard floor (tiann/iDroid#1366), so
  the 2a's panel rate applies.

So there is no MT6886 profile in code. What differs from the MC6 is throughput: two cores fewer
for the same fragment work. No measurement of the 2a has been made.

## Still to verify on the phone

- PanVK takes the device: `files/gpu-probe.log` names the driver, and `gpu-host.log` has no
  `refused`, `lost` or `CS_FAULT`. The kbase version on the 2a (kernel 5.15) is not the Redmi
  K50's (Android 13); the CSF ioctl layouts may differ.
- `nullDescriptor`: this PanVK reports it on v10. tiann/iDroid#1260 masked it on its own PanVK
  build because v10 null descriptors faulted; #1366 did not need to on the G610 MC6. Watch for
  GPU faults in the first boots.
- MediaTek gralloc: PanVK's dma-buf and swapchain import patches were written for MediaTek's
  gralloc; check for noise or black frames, and for `acquire fence did not signal` in
  `gpu-host.log`.
- `dualSrcBlend` is absent from the vendor driver. On Mali-G615 that missing feature refuses
  backboardd's `fixed_frag_lph_cph` (#472). On this PanVK the same pipeline was refused as
  `TwoPlaneBlend` on attachment format 550 (`RGB10A8_2P_XR10`): the shader blend needs
  `VK_EXT_rasterization_order_attachment_access`, which this driver does not advertise, and only
  the multiply blend is lowered without it. backboardd aborts on that refusal
  ([NOTHING-2A.md](../NOTHING-2A.md)).
- Frame rate and GPU clock/load, with `gpu/perf/drag.sh` (root; reads MTK's GED nodes), compared
  with #1366's 35 to 45 frames a second for Settings on the MC6. The swipe coordinates in
  `drag.sh` are for a 1220 x 2656 screen.
- `scripts/nothing-2a-probe.sh` collects the properties, `/dev/mali0`, kbase info and vkjson.
