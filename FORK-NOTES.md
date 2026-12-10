# Fork notes: Odin 3 / Adreno 830 work on top of Banana Native

This branch is Banana Native (`android` branch) plus three pieces of work done on an AYN Odin 3 (Snapdragon 8 Elite, Adreno 830, Turnip "Rutabaga"). They are separate in the history, so any of them can be taken alone.

1. **Mesh draws through compute: two logical workgroups in each 64-lane wave** (`vka_memu_cs_pack`, `DM_VK_MEMU_PACK`, default on). Ocarina of Time's Kokiri Forest: GPU frame about 52 to 48.5 ms, 18 to 19 fps; reference entry in `docs/reference/rendering.md`.
2. **FSR 4.1 Lite on the phone's NPU** (`dm/gfx/vk_android/fsr4npu`, `vka_ndsr_fsr4.inc`, `DM_VK_NDSR=5`, in the launcher's Upscaler). The code is from Winlator-NeuralScale / GameNative (GPL-3.0-or-later, licence in the folder). It needs Qualcomm's QNN HTP runtime (`libQnn*.so`), which is **not** in this repository and cannot be redistributed: put the files under `<dir>/arm64-v8a` and build with `-PnxFsr4Jni=<dir>`. Without them the mode is unavailable and the other upscalers work as before.
3. **Launcher and build changes** that go with it (strings in every language, `build.gradle`, manifest).

Building the 17-title APK: `-PnxGames=<comma separated title IDs>` (see `android/README.md`), plus `-PnxFsr4Jni=<dir>` for the NPU mode. Test results are in the commit messages. Checked on one phone, on the Turnip driver only, with Zelda: Ocarina of Time (FSR 4.1, packing) and Donkey Kong Bananza / Fast Fusion (FSR 4.1 only, briefly); not on the system driver, not on macOS.
