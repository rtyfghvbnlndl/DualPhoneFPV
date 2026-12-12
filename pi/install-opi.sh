#!/usr/bin/env bash
# VideoLink Orange Pi 被控端安装脚本（Orange Pi Zero Plus2 / 全志 H5 + OV5640）
#
# 与 install.sh 的区别：
#   * 用 videolink-opi.service（--profile orangepi --mode drone）
#   * 不装 PWM 服务（无人机用不到舵机/电调输出）
#   * 依赖 ffmpeg + v4l-utils（软编 + media-ctl 设置 sensor）
set -euo pipefail

SRC="$(cd "$(dirname "$0")" && pwd)"
DEST=/opt/videolink-pi
STATE=/var/lib/videolink-pi
SUDO=""
[ "$(id -u)" -ne 0 ] && SUDO="sudo"

echo "==> 检查依赖"
if ! command -v ffmpeg >/dev/null 2>&1 || ! command -v v4l2-ctl >/dev/null 2>&1; then
    $SUDO apt-get update -qq
    $SUDO DEBIAN_FRONTEND=noninteractive apt-get install -y -qq ffmpeg v4l-utils
fi
command -v media-ctl >/dev/null 2>&1 || {
    echo "!! 缺少 media-ctl（v4l-utils），sensor 可能无法启动" >&2
    exit 1
}

echo "==> 安装到 $DEST"
$SUDO mkdir -p "$DEST" "$DEST/tools" "$STATE"
$SUDO cp "$SRC/videolink_pi.py" "$SRC/videolink_pi_setup.py" "$SRC/videolink_qr.py" "$SRC/videolink_mjpeg.c" "$DEST/"
$SUDO cp "$SRC/tools/vl_ctl.py" "$DEST/tools/"
$SUDO chmod 0755 "$DEST/videolink_pi.py" "$DEST/videolink_pi_setup.py" "$DEST/tools/vl_ctl.py"

echo "==> 编译 JPEG 采集助手"
$SUDO cc -O2 -Wall -o "$DEST/videolink_mjpeg" "$DEST/videolink_mjpeg.c"
$SUDO chmod 0755 "$DEST/videolink_mjpeg"

echo "==> 注册 systemd"
$SUDO cp "$SRC/videolink-opi.service" "$SRC/videolink-pi-setup.service" \
    "$SRC/videolink-pi-setup-force.service" /etc/systemd/system/
$SUDO systemctl daemon-reload
$SUDO systemctl daemon-reload
$SUDO systemctl enable videolink-opi.service videolink-pi-setup.service
# 配网热点/直连热点依赖 dnsmasq（NetworkManager 的 ipv4.method shared）
if ! command -v dnsmasq >/dev/null 2>&1; then
    echo "WARN: dnsmasq 未安装，VideoLink-Pi 配网热点/--direct 直连热点会启动失败"
    echo "      sudo apt-get install -y dnsmasq && sudo systemctl disable --now dnsmasq"
fi

# 已经联网的板子不要再进配网模式（否则下次开机会把 WiFi 切成热点）
if nmcli -t -f DEVICE,STATE dev status 2>/dev/null | grep -q '^wlan0:connected'; then
    $SUDO touch "$STATE/provisioned"
    echo "   检测到 wlan0 已联网，跳过配网模式"
fi

$SUDO systemctl restart videolink-opi.service
sleep 2
echo
echo "==> 服务状态"
$SUDO systemctl --no-pager --lines=10 status videolink-opi.service || true
echo
echo "==> 配对码（控制端填这个）"
$SUDO cat "$STATE/pairing"
echo
echo "日志： sudo journalctl -u videolink-opi -f"
echo "改画质： sudo systemctl edit videolink-opi（把 --quality 480p 改成 720p，约 12fps）"
echo "重新配网： sudo rm -f $STATE/provisioned && sudo systemctl restart videolink-pi-setup"
