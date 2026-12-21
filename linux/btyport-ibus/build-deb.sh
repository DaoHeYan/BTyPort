#!/usr/bin/env bash
# 產出可散佈的 .deb（純 Python，Architecture: all）。
# 其他電腦安裝：sudo apt install ./ibus-btyport_*.deb
# 裝完重啟 ibus（ibus restart）或重新登入，再到「設定 → 鍵盤/輸入來源」加入「BTyPort」。
set -euo pipefail
here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# 版本單一來源：btyport-engine 的 VERSION 常數（xml 的 <version> 由下面 sed 同步）。
ver="$(tr -d '\r' < "$here/btyport-engine" | sed -n 's/^VERSION = "\([^"]*\)"$/\1/p')"
[ -n "$ver" ] || { echo "找不到 btyport-engine 的 VERSION 常數" >&2; exit 1; }
stage="$(mktemp -d)"
trap 'rm -rf "$stage"' EXIT

install -d "$stage/usr/share/ibus-btyport" "$stage/usr/share/ibus/component" \
           "$stage/usr/lib/systemd/user" "$stage/DEBIAN"
tr -d '\r' < "$here/btyport-engine" > "$stage/usr/share/ibus-btyport/btyport-engine"
chmod 755 "$stage/usr/share/ibus-btyport/btyport-engine"
tr -d '\r' < "$here/btyport_spp.py" > "$stage/usr/share/ibus-btyport/btyport_spp.py"
chmod 644 "$stage/usr/share/ibus-btyport/btyport_spp.py"
tr -d '\r' < "$here/btyport-ibus.service" > "$stage/usr/lib/systemd/user/btyport-ibus.service"
chmod 644 "$stage/usr/lib/systemd/user/btyport-ibus.service"
# component xml 的 <version> 跟著 engine 的 VERSION 走，避免三處版本各自漂移。
tr -d '\r' < "$here/btyport.xml" | sed "s|<version>[^<]*</version>|<version>$ver</version>|" \
    > "$stage/usr/share/ibus/component/btyport.xml"
chmod 644 "$stage/usr/share/ibus/component/btyport.xml"

cat > "$stage/DEBIAN/control" <<EOF
Package: ibus-btyport
Version: $ver
Section: utils
Priority: optional
Architecture: all
Depends: ibus, python3, python3-gi, gir1.2-ibus-1.0, bluez
Conflicts: btyport-fcitx
Maintainer: DaoHeYan <280325641+DaoHeYan@users.noreply.github.com>
Description: Inject phone text over Bluetooth SPP into the focused window via IBus
 Acts as a passthrough IBus engine that also receives phone text over
 Bluetooth SPP and commits it to the focused window. Mouse goes over HID.
 Conflicts with btyport-fcitx: both register the same SPP UUID with BlueZ,
 install exactly one of them.
EOF

# 安裝後：啟用 user unit（--global = 對所有使用者的下次登入生效）+ 提示啟用步驟。
cat > "$stage/DEBIAN/postinst" <<'EOF'
#!/bin/sh
set -e
# 開機自啟 SPP 監聽（lazy 啟動的話，第一次切到 BTyPort 前手機連不上）。
# 容錯：無 systemd 的環境跳過，engine 仍可由 ibus-daemon 依 component xml lazy 啟動。
systemctl --global enable btyport-ibus.service >/dev/null 2>&1 || true
echo "────────────────────────────────────────────────────────────"
echo " ibus-btyport 已安裝。裝套件只是註冊引擎，還要兩步才會生效："
echo ""
echo "   1) 重新整理 ibus（才會掃到引擎）："
echo "        ibus restart        # 或重新登入"
echo ""
echo "   2) 把 BTyPort 加進輸入來源並啟用（裝套件不會自動加，這是 per-user 設定）："
echo "        設定 → 鍵盤 → 輸入來源 → ＋ → 搜尋 BTyPort"
echo "        ⚠ BTyPort 歸在「English / 其他」分類底下，不在「中文」"
echo ""
echo "   SPP 監聽已設為登入自啟（systemd user unit）。本次登入要立即生效："
echo "        systemctl --user start btyport-ibus"
echo ""
echo "   之後用 Super+Space 切到 BTyPort，手機 SPP 文字才會注入焦點視窗。"
echo "────────────────────────────────────────────────────────────"
exit 0
EOF
chmod 755 "$stage/DEBIAN/postinst"

cat > "$stage/DEBIAN/prerm" <<'EOF'
#!/bin/sh
set -e
case "$1" in
  remove|purge)
    systemctl --global disable btyport-ibus.service >/dev/null 2>&1 || true
    ;;
esac
exit 0
EOF
chmod 755 "$stage/DEBIAN/prerm"

out="$here/ibus-btyport_${ver}_all.deb"
dpkg-deb --build --root-owner-group "$stage" "$out" >/dev/null
echo "✅ deb：$out"
