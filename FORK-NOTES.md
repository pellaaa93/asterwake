# Fork notes: FSR 4.1 Lite on the NPU, Odin 3 / Adreno 830

This branch is [Asterwake](https://github.com/Link-248/asterwake) 1.0.13 (`main` at `89c5ba9e`), with upstream's 1.1.1 (`main` at `13663ecf`, released 2026-12-14) merged, plus the work below, done on an AYN Odin 3 Portal (Snapdragon 8 Elite, Adreno 830) with the Turnip driver "AK Turnip 1.20 GS Rutabaga". The pieces are separate commits, so any of them can be taken alone. Nothing of Asterwake's own shader handling, packing or game profiles was changed, except the Mario Kart World profile that the third item extends.

1. **FSR 4.1 Lite on the phone's NPU** as an upscaler mode (`DM_VK_NDSR=5`, also `DM_VK_DLSS=5`; "FSR 4.1 Lite" in the launcher's Upscaler list and an overlay line). AMD's FSR 4.1.2 Lite INT8 network runs on the Hexagon NPU through Qualcomm's QNN HTP runtime, with the GPU doing the passes around it. The code in `dm/gfx/vk_android/fsr4npu` comes from Winlator-NeuralScale / GameNative (GPL-3.0-or-later, licence in the folder, the same licence as this repository). Until the NPU graph is compiled, and wherever it cannot run, the game keeps the upscaler it had (GSR 2 or SGSR 1).
2. **The files FSR 4.1 Lite needs at run time ship inside the APK** (`Fsr4Payload.java`): the pipeline's SPIR-V, the network's weights and Qualcomm's DSP skeletons (`libQnnHtpV79Skel.so` for the Snapdragon 8 Elite, `libQnnHtpV81Skel.so` for the 8 Elite Gen 5: the DSP loads the one of its own generation from `files/fsr4/adsp`) are assets that the app unpacks into `files/fsr4` when a game starts, once for each installed version. Without them the mode logs `files missing, SGSR 1 instead`.
3. **Mario Kart World 1.9.0** (`2b9cc804` of Banana Native, by Wick3dPhant0m, cherry-picked): build id, patches, shader map and pipeline pairs of the game's profile, and `mkw_wide.c`.
4. **Ocarina of Time: "Skip occlusion counts" (`DM_VK_OCCLUSION=0`) lost the device on this phone** unless the GPU breadcrumbs are on (`DM_VK_CRUMBS`, `vka_exec.c`). With that option on the GPU hung 16-18 s into play in 4 runs of 4. With the breadcrumbs at level 2 it did not in any run (several sessions, one of about 10 minutes); at level 1 one session of 70 s held and another lost the device after 32 s. `DM_VK_OCCLUSION=0` now turns level 2 on when `DM_VK_CRUMBS` is not set (`DM_VK_CRUMBS=0` turns it off, `1` is the parts only). This hides the problem and does not explain it: the commit message has the evidence and the open question. The skip is what gives most of the speed-up below.

## What it needs

- **The NPU must be enabled** on the Odin 3 Portal, with [Odin3Portal-Tools](https://github.com/The412Banner/Odin3Portal-Tools). The mode was not tried without it.
- **GPU driver: AK Turnip 1.20 GS Rutabaga** ([release](https://github.com/aydar-kamaltdinov/mesa-unified/releases/tag/ak-turnip-1.20-gs-rutabaga)). Not tried with the system driver or other Turnip builds. (Asterwake's profile recommends the system driver for Ocarina of Time on a Qualcomm driver 0x80320000 or newer: pick Rutabaga for the game in Game settings, or the system driver's pipeline compiles run the process out of memory maps while preparing.)
- Only this phone was used. Other SoCs need their own QNN libraries and DSP skeleton.

## Building

Asterwake's own build, plus two directories that are **not** in this repository because they hold Qualcomm's files:

- `-PnxFsr4Jni=<dir>`: the QNN HTP runtime, `libQnn*.so` under `<dir>/arm64-v8a`.
- `-PnxFsr4Files=<dir>`: the run-time files, as `<dir>/fsr4/adsp/libQnnHtpV79Skel.so`, `<dir>/fsr4/adsp/libQnnHtpV81Skel.so` and `<dir>/fsr4/fsr412_lite/*` (from the `fsr4` assets of Winlator-NeuralScale; `0000.spv` and `0010.spv` differ from theirs in three lines each: the `ComputeDerivativeGroupLinearKHR` capability, the `SPV_KHR_compute_shader_derivatives` extension and the execution mode are removed, because this driver does not offer the extension and the subgroup's quads do the same).

For example, a test build that installs beside the official app: `-PnxApp=aw -PnxLabel=Asterwake -PnxGames=<title IDs> -PnxFsr4Jni=<dir> -PnxFsr4Files=<dir>` (package `dev.nxnative.android.aw`).

## What was run

On the Odin 3 Portal, short runs only. With upstream's 1.1.0 release merged: Ocarina of Time into play with FSR 4.1 Lite on the NPU; the other titles were not run again. With the earlier 1.1.0 merge (`0913c14a`): Ocarina of Time into play with FSR 4.1 Lite on the NPU (5.3 ms on the overlay); Donkey Kong Bananza into play (the overlay showed the upscaler idle); Fast Fusion and Mario Kart World 1.9.0 to their title screens. Ocarina of Time's frame-rate figures in the release notes are from the 1.0.13 base.

## Known issue: Ocarina of Time loses the GPU on the way to the next area

On the Odin 3 Portal, walking from the first forest area towards the next one and turning the camera there, the game closes: a GPU hang (kernel `RBBM: GPC error`, at times a GPU page fault in one of the driver's buffers) after a varying time, 35 to 150 seconds or more at the spot. The cause is not known. It happened on the 1.0.13 base with FSR 4.1 Lite off, with every game option off, with occlusion counted and in several Turnip debug modes, and with 1.1.0 merged, the final release included. The official app was not tried there.

Workaround: turn **Full vegetation** off for the game (`DM_VK_VEGETATION=0`). Two runs of 170 s at the spot did not hang. Some vegetation is missing with it, and it was not tried over a long walk.

Another driver avoids most of these crashes, at the cost of some frame rate in places: from [StevenMXZ's v27-r4 release](https://github.com/StevenMXZ/Adreno-Tools-Drivers/releases/tag/v27-r4), `Turnip_Gen8_V41_patched` on the Snapdragon 8 Elite and `Turnip_v27.0.0-R4-Unified` on other devices. On the Odin 3 Portal two sessions of about 20 and 6 minutes with the first had no hang; the second was not tried there.
