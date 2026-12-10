#!/usr/bin/env bash
# VideoLink 树莓派被控端安装脚本：装到 /opt/videolink-pi 并注册 systemd 服务。
set -euo pipefail

SRC="$(cd "$(dirname "$0")" && pwd)"
DEST=/opt/videolink-pi
STATE=/var/lib/videolink-pi
SUDO=""
[ "$(id -u)" -ne 0 ] && SUDO="sudo"

echo "==> 安装到 $DEST"
$SUDO mkdir -p "$DEST" "$STATE"
$SUDO cp "$SRC/videolink_pi.py" "$SRC/videolink_pi_setup.py" "$SRC/videolink_pi_pwm.py" "$DEST/"
$SUDO mkdir -p "$DEST/tools"
$SUDO cp "$SRC/tools/vl_ctl.py" "$DEST/tools/"
$SUDO chmod 0755 "$DEST/videolink_pi.py" "$DEST/videolink_pi_setup.py" "$DEST/videolink_pi_pwm.py" "$DEST/tools/vl_ctl.py"

echo "==> 注册 systemd"
$SUDO cp "$SRC/videolink-pi.service" "$SRC/videolink-pi-setup.service" "$SRC/videolink-pi-pwm.service" /etc/systemd/system/
$SUDO systemctl daemon-reload
$SUDO systemctl enable pigpiod.service videolink-pi.service videolink-pi-setup.service videolink-pi-pwm.service

# 已经联网的板子不要再进配网模式（否则下次开机会把 WiFi 切成热点）
if nmcli -t -f DEVICE,STATE dev status 2>/dev/null | grep -q '^wlan0:connected'; then
    $SUDO touch "$STATE/provisioned"
    echo "   检测到 wlan0 已联网，跳过配网模式（已写 $STATE/provisioned）"
fi

# ustreamer/mjpg-streamer 会长期占用 /dev/video0，二者只能留一个
if pgrep -f "ustreamer|mjpg_streamer" >/dev/null 2>&1; then
    echo "!! 检测到 ustreamer/mjpg-streamer 正在占用摄像头："
    pgrep -af "ustreamer|mjpg_streamer" || true
    if [ "${VIDELINK_STOP_USTREAMER:-0}" = "1" ]; then
        pkill -f "ustreamer" || true
        echo "   已停止（VIDELINK_STOP_USTREAMER=1）"
    else
        echo "   如确认不再需要，可执行： sudo pkill -f ustreamer"
    fi
fi

$SUDO systemctl restart videolink-pi.service videolink-pi-pwm.service
sleep 2
echo
echo "==> 服务状态"
$SUDO systemctl --no-pager --lines=12 status videolink-pi.service || true
echo
echo "==> 配对码（控制端填这个）"
$SUDO cat "$STATE/pairing"
echo
echo "日志： sudo journalctl -u videolink-pi -f"
echo "重新配网： sudo rm -f $STATE/provisioned && sudo systemctl restart videolink-pi-setup"
