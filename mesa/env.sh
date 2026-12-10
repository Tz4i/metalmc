# Build environment for the slim Mesa (zink + kosmickrisp). Source it before meson/ninja.
HERE="$(cd "$(dirname "${BASH_SOURCE[0]:-$0}")/.." && pwd)/spikes/mesa"
# llvm last: only llvm-config/clang tools for mesa_clc; Apple clang stays the compiler
export PATH="$HERE/venv/bin:$HERE/tools/bin:/opt/homebrew/opt/bison/bin:/opt/homebrew/opt/flex/bin:$PATH:/opt/homebrew/opt/llvm/bin"
export SDKROOT="$(xcrun --show-sdk-path)"
export OBJC=/usr/bin/clang CC=/usr/bin/clang CXX=/usr/bin/clang++
