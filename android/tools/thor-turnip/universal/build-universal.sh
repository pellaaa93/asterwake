#!/bin/bash
# build-universal.sh <clean mesa worktree> <work dir>: a Turnip for Adreno 6xx/7xx/8xx (the default driver).
# Mesa c5ef4bd (the commit StevenMXZ/Adreno-Tools-Drivers v40 "Turnip v27.0.0-R3" was built from) with that repo's device-support
# patches (PICK.txt: branch A8xx with four files from v40 that fit this Mesa; its later A8xx context recovery and Gen8 profiles), minus the two
# Adreno 740 UBWC patches behind its open reports (#13 second-screen white lines on the Thor Max, #6 flicker on the Retroid Pocket 6,
# #5 a candidate): a7xx/0001-oneui-ubwc-hint and common/tu-vauzi-mutable-ubwc. Then ours: quickcap, pcache-ref, oqnowfi (off:
# the A740's GPU hung twice with it; TU_OQ_NO_WFI=1 turns it on), and four for memory and speed (anon-pages, spill-memory, shader-memory, compute-state). tu-build-id is fixed from the Mesa commit and every patch that can change
# compiled shaders or pipeline objects, so a rebuild that only changes loading or command streams keeps players' pipeline caches.
# Needs ANDROID_NDK_HOME (r28), meson, ninja and bison 3 or newer on PATH. A rebuild does not reproduce the zip byte for byte: put its SHA-256 in build.gradle.
set -euo pipefail
MESA_COMMIT=c5ef4bdfabf2e1a76d5e41ab8e5d75ddbc121275
API=35
src=$1 work=$2 here=$(cd "$(dirname "$0")" && pwd)
base=$here/patches ours=$here/..
bin=$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/$(uname -s | tr '[:upper:]' '[:lower:]')-x86_64/bin
[ "$(git -C "$src" rev-parse HEAD)" = "$MESA_COMMIT" ] || { echo "mesa tree is not at $MESA_COMMIT" >&2; exit 1; }
[ -z "$(git -C "$src" status --porcelain)" ] || { echo "mesa tree is not clean: make a fresh worktree" >&2; exit 1; }
mkdir -p "$work/zip"
ids=()   # files folded into tu-build-id
ap() { echo "patch $1"; git -C "$src" apply "$2"; ids+=("$2"); }
py() { echo "script $1"; (cd "$src" && python3 -B "$base/$1"); ids+=("$base/$1"); }

ap a8xx/0001 "$base/a8xx/0001-device-compatibility.patch"
for s in a8xx/apply_a8xx_gpus.py a8xx/a8xx_gpu_ids.py a7xx/apply_a7xx_gen1_quirks.py; do py "$s"; done
for s in android/fix_gralloc_flushall.py android/add_aimapper_gralloc.py android/add_ubwc_swapchain_usage.py; do   # Android image handling: no shader effect
  echo "script $s"; (cd "$src" && python3 -B "$base/$s")
done
for p in "$base"/a8xx/mesh-and-compute/*.patch; do ap "mesh/$(basename "$p")" "$p"; done   # (v40's; PICK.txt)
ap a8xx/0002 "$base/a8xx/0002-scope-pipeline-and-mesh-to-a8xx.patch"
# a6xx/0001 (D32S8 LRZ fast-clear, experimental) not applied: it removes upstream's A630/A650 hang workaround, and no 6xx is here to test it
ap a6xx/0002 "$base/a6xx/0002-kgsl-context-recovery.patch"
py a8xx/restore_gen8_profiles.py
for s in a8xx/apply_a8xx_cat4_rpt.py a8xx/a8xx_resolve_cr_cntl.py a8xx/a8xx_lrz_color_mask.py; do py "$s"; done
ap quickcap "$ours/quickcap.patch"
echo "patch pcache-ref"; git -C "$src" apply "$ours/pcache-ref.patch"   # loading only: not in the build id
echo "patch oqnowfi"; git -C "$src" apply "$ours/oqnowfi.patch"   # its default: on (oq) or off
echo "patch anon-pages"; git -C "$src" apply "$ours/anon-pages.patch"   # image memory of the app's own pages, where the app asks (DM_VK_IMG_ANON): not in the build id
echo "patch spill-memory"; git -C "$src" apply "$ours/spill-memory.patch"   # the register allocator's tables in far less memory (same code out): not in the build id
echo "patch shader-memory"; git -C "$src" apply "$ours/shader-memory.patch"   # one copy of each shader's code in place of two: not in the build id
echo "patch compute-state"; git -C "$src" apply "$ours/compute-state.patch"   # a compute program already bound is not emitted again: not in the build id
name=turnip-c5ef-universal meta=meta-universal.json   # (the driver's own name keeps the test builds' _oq: players' picks and pipeline caches are stored under it)
sed -i '' 's/DEBUG_GET_ONCE_BOOL_OPTION(tu_oq_no_wfi, "TU_OQ_NO_WFI", true)/DEBUG_GET_ONCE_BOOL_OPTION(tu_oq_no_wfi, "TU_OQ_NO_WFI", false)/' "$src/src/freedreno/vulkan/tu_query_pool.cc"
grep -q "\"TU_OQ_NO_WFI\", false)" "$src/src/freedreno/vulkan/tu_query_pool.cc"
build_id=$( { echo "$MESA_COMMIT"; cat "${ids[@]}"; } | shasum -a 1 | cut -d' ' -f1)
echo "tu-build-id $build_id"

cat > "$work/cross.ini" <<EOF
[binaries]
ar = '$bin/llvm-ar'
c = ['$bin/aarch64-linux-android$API-clang']
cpp = ['$bin/aarch64-linux-android$API-clang++', '-fno-exceptions', '-fno-unwind-tables', '-fno-asynchronous-unwind-tables', '-static-libstdc++']
c_ld = 'lld'
cpp_ld = 'lld'
strip = '$bin/llvm-strip'
pkg-config = ['/usr/bin/false']

[host_machine]
system = 'android'
cpu_family = 'aarch64'
cpu = 'armv8'
endian = 'little'
EOF
meson setup "$work/build" "$src" --cross-file="$work/cross.ini" -Dbuildtype=release -Db_lto=false -Dstrip=false -Db_ndebug=true \
  -Dplatforms=android -Dplatform-sdk-version=$API -Dandroid-stub=true -Dandroid-libbacktrace=disabled -Dgallium-drivers= -Dvulkan-drivers=freedreno \
  -Dfreedreno-kmds=kgsl -Dvulkan-beta=true -Dllvm=disabled -Dgles1=disabled -Dgles2=disabled -Dopengl=false -Dglx=disabled -Degl=disabled -Dzstd=disabled \
  -Dexpat=disabled -Dvalgrind=disabled -Dlibunwind=disabled -Dperfetto=false -Dvideo-codecs= -Dtu-build-id="$build_id" "-Dcpp_args=-Wno-c++11-narrowing"
ninja -C "$work/build" src/freedreno/vulkan/libvulkan_freedreno.so
"$bin/llvm-strip" -o "$work/zip/libvulkan_freedreno.so" "$work/build/src/freedreno/vulkan/libvulkan_freedreno.so"
cp "$here/$meta" "$work/zip/meta.json"
rm -f "$work/$name.zip"
(cd "$work/zip" && zip -q -X "../$name.zip" libvulkan_freedreno.so meta.json)
shasum -a 256 "$work/$name.zip"
