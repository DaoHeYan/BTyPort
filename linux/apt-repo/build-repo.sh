#!/usr/bin/env bash
# 從「一個放滿 .deb 的目錄」產出完整的 APT repo 樹（未簽章）。
#
#   用法：build-repo.sh <放 .deb 的目錄> <輸出根目錄>
#
# 簽章「不」在這裡做——InRelease / Release.gpg 由 CI（.github/workflows/apt-repo.yml）
# 用 Actions Secret 裡的私鑰簽，避免私鑰碰到這支 script。本機要驗整條流程的話，跑完這支
# 再自己 gpg --clearsign 即可。
#
# 產出結構（amd64 桌面 Ubuntu；all 架構套件也會落在 binary-amd64 索引裡）：
#   <out>/key.gpg                                  ← CI 之後覆寫成真公鑰
#   <out>/index.html                               ← 落地頁（安裝說明）
#   <out>/pool/main/*.deb
#   <out>/dists/stable/Release                     ← CI 之後產 InRelease / Release.gpg
#   <out>/dists/stable/main/binary-amd64/Packages(.gz)
set -euo pipefail

if [[ $# -ne 2 ]]; then
  echo "用法：$0 <放 .deb 的目錄> <輸出根目錄>" >&2
  exit 2
fi
deb_dir="$1"
out="$2"

if [[ -z "$deb_dir" || -z "$out" ]]; then
  echo "錯誤：輸入與輸出目錄不可為空" >&2
  exit 2
fi
if ! command -v realpath >/dev/null 2>&1; then
  echo "找不到 realpath，無法驗證輸出路徑" >&2
  exit 1
fi
deb_abs="$(realpath -m -- "$deb_dir")"
out_abs="$(realpath -m -- "$out")"
home_abs="$(realpath -m -- "${HOME:-/}")"
pwd_abs="$(realpath -m -- "$PWD")"
case "$out_abs" in
  "" | "/" | "$home_abs")
    echo "錯誤：拒絕清除危險輸出路徑：$out ($out_abs)" >&2
    exit 2
    ;;
esac
if [[ "$out_abs" == "$pwd_abs" || "$pwd_abs" == "$out_abs/"* ]]; then
  echo "錯誤：拒絕清除目前工作目錄或其父目錄：$out ($out_abs)" >&2
  exit 2
fi
if [[ "$deb_abs" == "$out_abs" || "$deb_abs" == "$out_abs/"* ]]; then
  echo "錯誤：輸入目錄不可與輸出目錄相同或位於輸出目錄內：$deb_dir -> $out" >&2
  exit 2
fi

# repo 識別資訊（對應 sources.list 的 suite=stable / component=main / arch=amd64）。
ORIGIN="BTyPort"
LABEL="BTyPort"
SUITE="stable"
CODENAME="stable"
COMPONENT="main"
ARCH="amd64"
BASE_URL="https://daoheyan.github.io/btyport-apt"  # 公開 Pages repo；只用於 index.html 顯示

if ! command -v apt-ftparchive >/dev/null 2>&1; then
  echo "找不到 apt-ftparchive，請先安裝 apt-utils" >&2
  exit 1
fi

shopt -s nullglob
debs=("$deb_dir"/*.deb)
if [[ ${#debs[@]} -eq 0 ]]; then
  echo "在 $deb_dir 找不到任何 .deb" >&2
  exit 1
fi

# 從乾淨的輸出目錄開始，確保 stateless（每次重建整棵樹）。
rm -rf -- "$out"
mkdir -p "$out/pool/main" "$out/dists/$SUITE/$COMPONENT/binary-$ARCH"
cp -f "${debs[@]}" "$out/pool/main/"
echo "[apt-repo] 收進 ${#debs[@]} 個 .deb"

# 在輸出根目錄裡執行，Packages 的 Filename: 才會是相對路徑 pool/main/xxx.deb。
pushd "$out" >/dev/null

packages_rel="dists/$SUITE/$COMPONENT/binary-$ARCH/Packages"
apt-ftparchive packages pool > "$packages_rel"
gzip -9c "$packages_rel" > "$packages_rel.gz"

release_tmp="$(mktemp)"
trap 'rm -f -- "$release_tmp"' EXIT

# Release：列出 component/arch、雜湊各索引檔，供 apt 驗證。日期讓 apt 判斷新鮮度。
apt-ftparchive \
  -o "APT::FTPArchive::Release::Origin=$ORIGIN" \
  -o "APT::FTPArchive::Release::Label=$LABEL" \
  -o "APT::FTPArchive::Release::Suite=$SUITE" \
  -o "APT::FTPArchive::Release::Codename=$CODENAME" \
  -o "APT::FTPArchive::Release::Components=$COMPONENT" \
  -o "APT::FTPArchive::Release::Architectures=$ARCH" \
  release "dists/$SUITE" > "$release_tmp"
mv -f -- "$release_tmp" "dists/$SUITE/Release"
chmod 644 "dists/$SUITE/Release"

popd >/dev/null

# CI 會用真公鑰覆寫；先放佔位避免落地頁連結 404。
: > "$out/key.gpg"

cat > "$out/index.html" <<HTML
<!doctype html>
<html lang="zh-Hant"><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>BTyPort APT Repository</title>
<style>body{font-family:system-ui,sans-serif;max-width:760px;margin:40px auto;padding:0 16px;line-height:1.6}
pre{background:#f4f4f4;padding:12px;border-radius:6px;overflow:auto}</style></head>
<body>
<h1>BTyPort APT Repository</h1>
<p>Linux 輸入法插件（<code>ibus-btyport</code> / <code>btyport-fcitx</code>）的簽章 APT 軟體庫。加一次來源後即可用 <code>apt</code> 自動更新。</p>
<h2>安裝（amd64 Ubuntu/Debian）</h2>
<pre>curl -fsSL $BASE_URL/key.gpg | sudo gpg --dearmor -o /usr/share/keyrings/btyport-archive-keyring.gpg
echo "deb [signed-by=/usr/share/keyrings/btyport-archive-keyring.gpg] $BASE_URL $SUITE $COMPONENT" | sudo tee /etc/apt/sources.list.d/btyport.list
sudo apt update
sudo apt install ibus-btyport   # 或 btyport-fcitx</pre>
<p>裝完依插件重啟輸入法：<code>ibus restart</code>（ibus）或 <code>fcitx5 -r -d</code>（fcitx5）。</p>
<p>原始碼與 Release：<a href="https://github.com/DaoHeYan/BTyPort">github.com/DaoHeYan/BTyPort</a></p>
</body></html>
HTML

echo "[apt-repo] 完成 → $out（待 CI 簽章產生 InRelease / Release.gpg / key.gpg）"
