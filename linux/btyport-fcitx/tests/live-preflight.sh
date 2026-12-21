#!/usr/bin/env bash
# Read-only inspection on the Ubuntu desktop that will receive live phone input.
set -u

if [[ -r /etc/os-release ]]; then
    . /etc/os-release
    printf 'OS: %s\n' "${PRETTY_NAME:-unknown}"
fi
printf 'Architecture: %s\n' "$(dpkg --print-architecture)"
printf 'Packages:\n'
dpkg-query -W -f='${binary:Package} ${Version} ${Architecture}\n' \
    fcitx5 libfcitx5core7 libfcitx5utils2 btyport-fcitx 2>/dev/null || true

if pgrep -x fcitx5 >/dev/null; then
    printf 'Fcitx5 process: running\n'
else
    printf 'Fcitx5 process: not running\n'
fi
printf 'Bluetooth service: '
systemctl is-active bluetooth 2>/dev/null || true
shopt -s nullglob
adapters=(/sys/class/bluetooth/hci*)
printf 'Bluetooth adapters: %s\n' "${#adapters[@]}"

if [[ -r /usr/share/fcitx5/addon/btyport.conf ]]; then
    printf 'Installed addon metadata:\n'
    sed -n '/^Version=/p; /^OnDemand=/p' /usr/share/fcitx5/addon/btyport.conf
fi
while IFS= read -r addon; do
    if [[ -r "$addon" ]]; then sha256sum "$addon"; fi
done < <(dpkg-query -L btyport-fcitx 2>/dev/null | sed -n '/\/btyport\.so$/p')
