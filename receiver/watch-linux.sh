#!/usr/bin/env bash
# Linux / Orange Pi / Raspberry Pi 上的低延迟播放（需要 ffmpeg）。
cd "$(dirname "$0")"
ffplay -hide_banner -loglevel warning -fflags nobuffer -flags low_delay -framedrop \
  -probesize 32 -analyzeduration 0 -protocol_whitelist file,udp,rtp videolink.sdp
