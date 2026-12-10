#!/bin/sh
# Slim Mesa for MetalMC: Zink (GL) + KosmicKrisp (Vulkan on Metal), EGL surfaceless, no LLVM at runtime.
# Needs (Homebrew): meson ninja pkgconf cmake bison flex llvm libclc spirv-llvm-translator spirv-tools molten-vk
# (MoltenVK headers only: Zink's macOS build requires them). Python venv with mako, pyyaml, packaging.
set -e
REPO="$(cd "$(dirname "$0")/.." && pwd)"
WORK="$REPO/spikes/mesa"   # sources and build dirs (ignored by git)
mkdir -p "$WORK" && cd "$WORK"
V=26.3.2
[ -d venv ] || { python3 -m venv venv && ./venv/bin/pip install -q mako pyyaml packaging; }
if [ ! -d mesa-$V ]; then
  curl -sSfLO https://archive.mesa3d.org/mesa-$V.tar.xz
  echo "a517285df253e605b5f5cb3ed600c2b2d44540e32ce46aa118d244bec89b103d  mesa-$V.tar.xz" | shasum -a 256 -c
  tar xf mesa-$V.tar.xz
  # local git repo: patches are applied as commits and exported with git format-patch
  (cd mesa-$V && git init -q && git add -A && git commit -qm "Mesa $V" && git am -q "$REPO"/mesa/patches/*.patch)
fi
. "$REPO/mesa/env.sh"
COMMON="--buildtype=release -Dgles1=disabled -Dgles2=disabled -Dglx=disabled -Dgbm=disabled -Dzstd=disabled
  -Dvideo-codecs= -Dtools= -Dvulkan-layers= -Dbuild-tests=false -Dvalgrind=disabled"
# Stage 1: build-time compilers (mesa_clc, vtn_bindgen2, kk_clc) with LLVM
[ -x tools/bin/mesa_clc ] || {
  meson setup build-tools mesa-$V $COMMON --prefix="$WORK/tools" -Dplatforms= -Degl=disabled -Dopengl=false \
    -Dgallium-drivers= -Dvulkan-drivers=kosmickrisp -Dllvm=enabled \
    -Dmesa-clc=enabled -Dinstall-mesa-clc=true -Dprecomp-compiler=enabled -Dinstall-precomp-compiler=true
  ninja -C build-tools && meson install -C build-tools --quiet; }
# Stage 2: the drivers, without LLVM
[ -d build ] || meson setup build mesa-$V $COMMON --prefix="$WORK/install" -Dplatforms=macos -Degl=enabled -Dopengl=true \
  -Dgallium-drivers=zink -Dvulkan-drivers=kosmickrisp -Dllvm=disabled \
  -Dmesa-clc=system -Dprecomp-compiler=system -Dmoltenvk-dir=/opt/homebrew/opt/molten-vk
ninja -C build && meson install -C build --quiet
ls -la install/lib
