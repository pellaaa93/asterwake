#!/bin/sh
# build.sh <mesa checkout> <work dir> [plain|oq|sparse]: our Turnip of Mesa 944ddb8, the bundled driver until aw404 (since then universal/build-universal.sh's). Mesa at MESA_COMMIT with quickcap.patch (pipeline libraries holding one
# shader half, the step a draw waits on, stop the shader optimizer after 2 rounds; whole pipelines get every round), a KGSL release build tuned for
# Cortex-X3, stripped and zipped with meta.json as <work dir>/turnip-944ddb8-aw.zip. With plain: the same build without the patch (meta-plain.json,
# <work dir>/turnip-944ddb8.zip), to compare against. With oq: the patched build plus oqnowfi.patch, no wait for idle after
# each occlusion query end, and pcache-ref.patch, pipeline cache entries left in the host's mapped file until a pipeline asks for them (meta-oq.json,
# <work dir>/turnip-944ddb8-oq.zip, NX_THOR_DRIVER_OQ, bundled as the backup; the Thor's default from aw391 to aw403). With sparse: the patched build plus sparse.patch,
# sparse residency images on the A740 too (meta-sparse.json, <work dir>/turnip-944ddb8-sparse.zip; not bundled since aw404). The checkout must be clean.
# Needs ANDROID_NDK_HOME (r28), meson, ninja and bison 3 or newer on PATH. A rebuild does not reproduce the zip byte for byte: put its SHA-256 in build.gradle.
set -eu
MESA_COMMIT=944ddb88a181fdc2b9545e17356b00854f2f2518
src=$1 work=$2 plain=${3:-} here=$(cd "$(dirname "$0")" && pwd)
case $plain in plain) meta=meta-plain.json out=turnip-944ddb8.zip ;; oq) meta=meta-oq.json out=turnip-944ddb8-oq.zip ;; sparse) meta=meta-sparse.json out=turnip-944ddb8-sparse.zip ;; *) meta=meta.json out=turnip-944ddb8-aw.zip ;; esac
bin=$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/$(uname -s | tr '[:upper:]' '[:lower:]')-x86_64/bin
git -C "$src" checkout -q --detach "$MESA_COMMIT"
[ "$plain" = plain ] || git -C "$src" apply "$here/quickcap.patch"
[ "$plain" != oq ] || { git -C "$src" apply "$here/oqnowfi.patch"; git -C "$src" apply "$here/pcache-ref.patch"; }
[ "$plain" != sparse ] || git -C "$src" apply "$here/sparse.patch"
mkdir -p "$work/zip"
cat > "$work/cross.ini" <<EOF
[binaries]
ar = '$bin/llvm-ar'
c = ['$bin/aarch64-linux-android34-clang']
cpp = ['$bin/aarch64-linux-android34-clang++', '-fno-exceptions', '-fno-unwind-tables', '-fno-asynchronous-unwind-tables', '-static-libstdc++']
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
  -Dplatforms=android -Dplatform-sdk-version=34 -Dandroid-stub=true -Dandroid-libbacktrace=disabled -Dgallium-drivers= -Dvulkan-drivers=freedreno \
  -Dfreedreno-kmds=kgsl -Dvulkan-beta=true -Dllvm=disabled -Dgles1=disabled -Dgles2=disabled -Dopengl=false -Dglx=disabled -Degl=disabled -Dzstd=disabled \
  -Dexpat=disabled -Dvalgrind=disabled -Dlibunwind=disabled -Dperfetto=false -Dc_args=-mtune=cortex-x3 "-Dcpp_args=-Wno-c++11-narrowing -mtune=cortex-x3"
ninja -C "$work/build" src/freedreno/vulkan/libvulkan_freedreno.so
"$bin/llvm-strip" -o "$work/zip/libvulkan_freedreno.so" "$work/build/src/freedreno/vulkan/libvulkan_freedreno.so"
cp "$here/$meta" "$work/zip/meta.json"
rm -f "$work/$out"
(cd "$work/zip" && zip -q -X "../$out" libvulkan_freedreno.so meta.json)
shasum -a 256 "$work/$out"
