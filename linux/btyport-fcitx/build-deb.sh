#!/usr/bin/env bash
# 產出可散佈的 .deb。其他電腦安裝：sudo apt install ./btyport-fcitx_*.deb
# 裝完重啟 fcitx（fcitx5 -r -d）或重新登入，再到輸入法設定加入「BTyPort」。
set -euo pipefail
here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
build_dir="${1:-$here/build}"
cmake -S "$here" -B "$build_dir" -DCMAKE_BUILD_TYPE=Release -DBUILD_TESTING=OFF
cmake --build "$build_dir"
# WSL's Windows mounts may ignore chmod. Stage on a Linux filesystem so the deb
# preserves normal permissions, even when the source/build lives under /mnt/c.
package_dir="$(mktemp -d /tmp/btyport-fcitx-package.XXXXXX)"
trap 'rm -rf -- "$package_dir"' EXIT
cpack --config "$build_dir/CPackConfig.cmake" -B "$package_dir" -G DEB
cp "$package_dir"/*.deb "$build_dir/"
printf '✅ deb：%s\n' "$build_dir"/*.deb
