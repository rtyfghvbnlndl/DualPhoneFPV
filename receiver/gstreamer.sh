#!/usr/bin/env bash
# GStreamer 版接收（延迟比默认低，rtpjitterbuffer 必须显式 latency=0）。
# 依赖: gstreamer1.0-plugins-good/bad/ugly、gstreamer1.0-libav
gst-launch-1.0 -v udpsrc port=5000 \
  caps="application/x-rtp,media=video,encoding-name=H264,payload=96,clock-rate=90000" \
  ! rtpjitterbuffer latency=0 drop-on-latency=true \
  ! rtph264depay ! h264parse ! avdec_h264 \
  ! videoconvert ! autovideosink sync=false
