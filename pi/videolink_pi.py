#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
VideoLink 树莓派被控端（source / "drone" 侧）。

对端是 DualPhoneFPV 的 Android 控制端（dev.opencode.videolink.controller），
本程序在树莓派上复刻手机推流端对外的那一套协议：

  视频   UDP 5000   RFC 6184 RTP/H.264，PT=96，FU-A 分片，1 秒 GOP + IDR 前带 SPS/PPS
  控制   UDP 5001   {"p":"<json>","sig":"<hmac-sha256(配对码, p)>"}，seq 去重 + 失败封禁
  遥测   UDP 5002   每秒一条 {"type":"tele",...}，字段与手机端一致（电池/GPS 用占位）

传输默认由 ffmpeg 直接发 RTP（--rtp-direct）：编码完一帧立刻发，少一帧打包缓冲。
JPEG 直出（--codec jpeg）是实验模式，OV5640 的 JPEG 编码器较慢，默认不用。

编码优先走硬件：
  * CSI 摄像头  -> rpicam-vid --codec h264（V4L2 硬编）
  * USB 采集卡  -> ffmpeg h264_v4l2m2m（失败自动回退 libx264）
  * test        -> libx264 测试图（无摄像头时也能联调）

只依赖 Python 3.9+ 标准库；外部依赖 rpicam-vid / ffmpeg / v4l2-ctl。
"""

import argparse
import glob
import hashlib
import hmac
import json
import logging
import os
import random
import re
import select
import signal
import socket
import struct
import subprocess
import sys
import threading
import time
from pathlib import Path

try:
    from videolink_qr import DirectAp, QrServer, build_uri, local_ip, qr_bytes
except ImportError:                      # 单独拷脚本调试时也能跑
    DirectAp = QrServer = None
    build_uri = qr_bytes = None

    def local_ip():
        try:
            s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
            try:
                s.connect(("8.8.8.8", 80))
                return s.getsockname()[0]
            finally:
                s.close()
        except OSError:
            return "127.0.0.1"

LOG = logging.getLogger("videolink")

RTP_PT = 96
RTP_PT_JPEG = 26            # JPEG 直出（自定义分片：4 字节偏移 + 数据）
MAX_PAYLOAD = 1200          # 与手机端一致：1200 字节负载，超过则 FU-A 分片
ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"

# 画质档位 -> (宽, 高, 默认帧率)
SIZES = {
    "1080p": (1920, 1080, 30),
    "720p": (1280, 720, 30),
    "540p": (960, 540, 30),
    "480p": (854, 480, 30),
    "360p": (640, 360, 30),
    "ultra": (640, 480, 30),      # 兼容旧版控制端的档位 id
}
# 与控制端 ABR 的 modeRange 上限对齐，避免它一直请求「升码率」而实际升不了
DEFAULT_BPS = {"1080p": 8_000_000, "720p": 4_000_000, "540p": 2_500_000,
               "480p": 2_000_000, "360p": 1_200_000, "ultra": 2_000_000}
BITRATE_CHOICES = [1_200_000, 1_500_000, 2_000_000, 2_500_000, 3_000_000,
                   4_000_000, 6_000_000, 8_000_000, 10_000_000]
BPS_MIN, BPS_MAX = 200_000, 20_000_000

# x264 低延迟参数：repeat-headers 让每个 IDR 都带 SPS/PPS（ffmpeg 直发 RTP 时
# 控制端中途加入/丢包后能立刻恢复）；其余项和 -tune zerolatency 一致，显式写出来。
X264_LOW_LATENCY = ("repeat-headers=1:rc-lookahead=0:sync-lookahead=0:"
                    "bframes=0:sliced-threads=1")

# 设备档位：不同板子的编码能力差别很大，用 --profile 切换。
#   orangepi: Orange Pi Zero Plus2（全志 H5）+ OV5640 CSI 摄像头
#     * H5 的 VE 有硬件 H.264 编码器：cedar_ve 驱动 + Allwinner libvencoder，
#       720p 每帧约 6ms（CPU 占用很小）。装好后默认 codec=hw；
#       videolink_hwenc 缺失时自动回落到 libx264 软编。
#     * OV5640 只支持 640x480 / 1280x720 / 1920x1080 等固定尺寸，
#       854x480、960x540 这类尺寸 sensor 会直接 EINVAL
#     * 实测 640x480 采集稳定 30fps；1280x720 软编只有 ~12fps，硬编可达 ~28fps
PROFILES = {
    "default": {},
    "orangepi": {
        "sizes": {"720p": (1280, 720, 30),
                  "480p": (640, 480, 30)},
        "bps": {"720p": 4_000_000, "480p": 1_500_000},
        "bitrates": [800_000, 1_000_000, 1_500_000, 2_000_000, 2_500_000, 3_000_000],
        "source": "v4l2:/dev/video0",
        "input_format": "uyvy422",
        "media_fmt": "UYVY8_2X8",
        "mjpeg_helper": "/opt/videolink-pi/videolink_mjpeg",
        "rtp_direct": True,
        "default_quality": "480p",
        "default_codec": "hw",
        "hwenc_bin": "/opt/videolink-pi/hwenc/videolink_hwenc",
        "hwenc_dir": "/opt/videolink-pi/hwenc",
    },
}
PROFILE = {}


def apply_profile(name: str):
    """把 profile 合并进全局档位表（必须在解析 --quality 之前调用）。"""
    global PROFILE, SIZES, DEFAULT_BPS, BITRATE_CHOICES
    p = PROFILES.get(name or "default", {})
    PROFILE = dict(p)
    if p.get("sizes"):
        SIZES = dict(p["sizes"])
    if p.get("bps"):
        DEFAULT_BPS = dict(p["bps"])
    if p.get("bitrates"):
        BITRATE_CHOICES = list(p["bitrates"])


def capture_size(quality: str):
    """该档位实际的采集尺寸（sensor 模式），默认与输出尺寸相同。"""
    w, h, _ = SIZES[quality]
    return PROFILE.get("capture", {}).get(quality, (w, h))


# --------------------------------------------------------------------------- #
# 配对码 / HMAC
# --------------------------------------------------------------------------- #

def normalize_token(raw: str) -> str:
    return "".join(c for c in raw.upper() if c.isalnum())


class PairingStore:
    """8 位配对码 + HMAC-SHA256 签名，语义与 App 的 Pairing.kt 完全一致。"""

    def __init__(self, path: Path):
        self.path = path
        self.token = self._load()

    def _load(self) -> str:
        try:
            token = normalize_token(self.path.read_text().strip())
        except FileNotFoundError:
            token = ""
        if len(token) >= 8:
            return token[:8]
        return self._write_new()

    def _write_new(self) -> str:
        token = "".join(random.SystemRandom().choice(ALPHABET) for _ in range(8))
        self.path.parent.mkdir(parents=True, exist_ok=True)
        self.path.write_text(token + "\n")
        os.chmod(self.path, 0o600)
        return token

    def reset(self) -> str:
        self.token = self._write_new()
        return self.token

    @property
    def display(self) -> str:
        t = self.token
        return "-".join(t[i:i + 4] for i in range(0, len(t), 4))

    def sign(self, payload: str) -> str:
        mac = hmac.new(self.token.encode("utf-8"), payload.encode("utf-8"), hashlib.sha256)
        return mac.hexdigest()

    def verify(self, payload: str, sig: str) -> bool:
        if not sig:
            return False
        return hmac.compare_digest(self.sign(payload), sig.lower())


# --------------------------------------------------------------------------- #
# H.264 Annex-B 解析 + 访问单元组装
# --------------------------------------------------------------------------- #

class AnnexBParser:
    """流式 Annex-B 拆分，处理 3/4 字节起始码和被切在包边界的 NAL。"""

    def __init__(self):
        self.buf = bytearray()

    def feed(self, data: bytes):
        self.buf += data
        out = []
        i = self.buf.find(b"\x00\x00\x01")
        if i < 0:
            if len(self.buf) > 1 << 20:
                self.buf.clear()          # 长时间找不到起始码，视为垃圾
            return out
        if i:
            del self.buf[:i]
        while True:
            j = self.buf.find(b"\x00\x00\x01", 3)
            if j < 0:
                break
            nal = bytes(self.buf[3:j]).lstrip(b"\x00")
            if nal:
                out.append(nal)
            del self.buf[:j]
        if len(self.buf) > 8 << 20:
            self.buf.clear()
        return out


def first_mb_in_slice(nal: bytes) -> int:
    """读 slice header 的 ue(v) first_mb_in_slice；解析失败时按 0 处理。"""
    if len(nal) < 2:
        return 0
    data = nal[1:]
    total = len(data) * 8
    pos = 0

    def bit():
        nonlocal pos
        if pos >= total:
            return 0
        v = (data[pos >> 3] >> (7 - (pos & 7))) & 1
        pos += 1
        return v

    zeros = 0
    while zeros < 32 and bit() == 0:
        zeros += 1
    if zeros >= 32:
        return 0
    val = 0
    for _ in range(zeros):
        val = (val << 1) | bit()
    return (1 << zeros) - 1 + val


class AuBuilder:
    """
    把 NAL 合成一个「访问单元」（= 一帧）。

    x264 的 sliced-threads（-tune zerolatency 默认开）会把一帧切成多个
    slice，每个 slice 都是 VCL NAL。所以不能「见到 VCL 就换帧」，要看
    slice header 里的 first_mb_in_slice：只有它为 0 才是新的一帧。
    """

    def __init__(self):
        self.nals = []
        self.has_vcl = False
        self.sps = None
        self.pps = None

    def push(self, nal: bytes):
        t = nal[0] & 0x1F
        if t == 7:
            self.sps = nal
        elif t == 8:
            self.pps = nal

        done = None
        if t in (7, 8):
            if self.has_vcl:              # SPS/PPS 属于下一帧，先收尾上一帧
                done = self._take()
        elif t in (1, 5):
            # 一帧的第一片 first_mb_in_slice == 0，其余片是同一帧的续片
            new_pic = first_mb_in_slice(nal) == 0
            if new_pic and self.has_vcl:
                done = self._take()
            self.has_vcl = True
        elif t in (2, 3, 4):              # 分区 NAL，保守按新帧处理
            if self.has_vcl:
                done = self._take()
            self.has_vcl = True
        elif t == 9:                      # AUD 也当作上一帧的结束
            if self.has_vcl:
                done = self._take()

        self.nals.append(nal)
        return done

    def take(self):
        return self._take() if self.nals else None

    def _take(self):
        nals, self.nals, self.has_vcl = self.nals, [], False
        # 保险：IDR 前没有 SPS/PPS 时补上缓存的那份，保证控制端随时能起解码
        if any((n[0] & 0x1F) == 5 for n in nals) and not any((n[0] & 0x1F) == 7 for n in nals):
            prefix = [x for x in (self.sps, self.pps) if x]
            nals = prefix + nals
        return nals


# --------------------------------------------------------------------------- #
# RTP 发送
# --------------------------------------------------------------------------- #

def split_annexb(payload: bytes):
    """把一段以起始码分隔的 Annex-B 数据拆成 NAL 列表（不含起始码）。"""
    out = []
    i = payload.find(b"\x00\x00\x01")
    while i >= 0:
        start = i + 3
        j = payload.find(b"\x00\x00\x01", start)
        nal = payload[start:j] if j >= 0 else payload[start:]
        nal = nal.lstrip(b"\x00")
        if nal:
            out.append(nal)
        i = j
    return out


def read_exact(fd: int, n: int):
    """从管道读满 n 字节；对端关闭返回 None。"""
    buf = bytearray()
    while len(buf) < n:
        chunk = os.read(fd, n - len(buf))
        if not chunk:
            return None
        buf += chunk
    return bytes(buf)


class RtpSender:
    """RFC 6184：单 NAL / FU-A，12 字节头，marker 标在访问单元最后一个包上。"""

    def __init__(self, host: str, port: int, fps: int = 30):
        self.addr = (host, port)
        self.sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        try:
            self.sock.setsockopt(socket.SOL_SOCKET, socket.SO_SNDBUF, 1 << 20)
        except OSError:
            pass
        try:
            self.sock.setsockopt(socket.IPPROTO_IP, socket.IP_TOS, 0x10)   # IPTOS_LOWDELAY
        except OSError:
            pass
        self.ssrc = random.getrandbits(32)
        self.seq = random.getrandbits(16)
        self.ts = random.getrandbits(32)
        # 用墙钟推进 RTP 时间戳：软编掉帧时（Orange Pi 720p 只有 ~12fps）
        # 按帧数累加会让播放端误以为还是 30fps，延迟越积越多。
        self.t_last = time.monotonic()
        self.frames = 0
        self.bytes = 0

    def send_au(self, nals):
        if not nals:
            return
        # RTP 时间戳用墙钟（90kHz），控制端才能算真实 e2e 时延。
        # 手机端 H264Sender 也是这个约定；用单调时钟会让 e2e 显示成天文数字。
        self.ts = int(time.time() * 90000) & 0xFFFFFFFF
        last = len(nals) - 1
        for idx, nal in enumerate(nals):
            self._send_nal(nal, idx == last)
        self.frames += 1

    def _send_nal(self, nal: bytes, last_nal: bool):
        size = len(nal)
        if size <= MAX_PAYLOAD:
            pkt = self._header(last_nal) + nal
            self._send(pkt)
            return
        indicator = (nal[0] & 0xE0) | 28
        off = 1
        while off < size:
            chunk = min(MAX_PAYLOAD, size - off)
            end = off + chunk
            is_last = end >= size
            fu = (0x80 if off == 1 else 0) | (0x40 if is_last else 0) | (nal[0] & 0x1F)
            pkt = self._header(is_last and last_nal) + bytes((indicator, fu)) + nal[off:end]
            self._send(pkt)
            off = end

    def _header(self, marker: bool) -> bytes:
        self.seq = (self.seq + 1) & 0xFFFF
        return struct.pack("!BBHII", 0x80, (0x80 if marker else 0) | RTP_PT,
                           self.seq, self.ts, self.ssrc)

    def _send(self, pkt: bytes):
        try:
            self.sock.sendto(pkt, self.addr)
            self.bytes += len(pkt)
        except OSError as exc:
            LOG.debug("rtp send failed: %s", exc)

    def close(self):
        try:
            self.sock.close()
        except OSError:
            pass


class JpegSender:
    """
    JPEG 直出：RTP PT=26，负载 = 4 字节大端分片偏移 + JPEG 数据。

    不用 RFC 2435 的 8 字节头（type/Q/宽高）是因为两端都是我们自己的程序，
    偏移式分片更简单，也方便控制端按 offset 校验乱序/丢包。
    marker 标在一帧的最后一个分片上。
    """

    MAX_CHUNK = 1200

    def __init__(self, host: str, port: int):
        self.addr = (host, port)
        self.sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        try:
            self.sock.setsockopt(socket.SOL_SOCKET, socket.SO_SNDBUF, 1 << 20)
        except OSError:
            pass
        try:
            self.sock.setsockopt(socket.IPPROTO_IP, socket.IP_TOS, 0x10)
        except OSError:
            pass
        self.ssrc = random.getrandbits(32)
        self.seq = random.getrandbits(16)
        self.ts = random.getrandbits(32)
        self.t_last = time.monotonic()
        self.frames = 0
        self.bytes = 0

    def send_frame(self, jpeg: bytes):
        if not jpeg:
            return
        now = time.monotonic()
        self.ts = (self.ts + max(1, int((now - self.t_last) * 90000))) & 0xFFFFFFFF
        self.t_last = now
        total = len(jpeg)
        off = 0
        while off < total:
            n = min(self.MAX_CHUNK, total - off)
            end = off + n
            pkt = (self._header(end >= total) + struct.pack("!I", off)
                   + jpeg[off:end])
            self._send(pkt)
            off = end
        self.frames += 1

    def _header(self, marker: bool) -> bytes:
        self.seq = (self.seq + 1) & 0xFFFF
        return struct.pack("!BBHII", 0x80, (0x80 if marker else 0) | RTP_PT_JPEG,
                           self.seq, self.ts, self.ssrc)

    def _send(self, pkt: bytes):
        try:
            self.sock.sendto(pkt, self.addr)
            self.bytes += len(pkt)
        except OSError as exc:
            LOG.debug("jpeg rtp send failed: %s", exc)

    def close(self):
        try:
            self.sock.close()
        except OSError:
            pass


class JpegReader:
    """读 videolink_mjpeg 的 [4 字节长度][JPEG] 流。"""

    MAX_FRAME = 8 << 20

    def __init__(self):
        self.buf = bytearray()

    def feed(self, data: bytes):
        self.buf += data
        out = []
        while len(self.buf) >= 4:
            n = struct.unpack("!I", self.buf[:4])[0]
            if n < 4 or n > self.MAX_FRAME:
                del self.buf[:4]              # 流错位，丢掉一个长度字重同步
                continue
            if len(self.buf) < 4 + n:
                break
            out.append(bytes(self.buf[4:4 + n]))
            del self.buf[:4 + n]
        return out


class JpegSplitter:
    """ffmpeg -f mjpeg 的兜底解析：按 SOI/EOI 拆帧。"""

    def __init__(self):
        self.buf = bytearray()

    def feed(self, data: bytes):
        self.buf += data
        out = []
        while True:
            soi = self.buf.find(b"\xff\xd8")
            if soi < 0:
                if len(self.buf) > 1:
                    del self.buf[:-1]
                break
            if soi:
                del self.buf[:soi]
            eoi = self.buf.find(b"\xff\xd9", 2)
            if eoi < 0:
                if len(self.buf) > JpegReader.MAX_FRAME:
                    self.buf.clear()
                break
            out.append(bytes(self.buf[:eoi + 2]))
            del self.buf[:eoi + 2]
        return out


# --------------------------------------------------------------------------- #
# 编码管线
# --------------------------------------------------------------------------- #

def find_sensor_entity(media_dev: str) -> str:
    """在 media 拓扑里找 sensor 子设备名（ov5640 0-003c 之类）。"""
    try:
        out = subprocess.run(["media-ctl", "-d", media_dev, "-p"],
                             capture_output=True, text=True, timeout=10).stdout
    except (FileNotFoundError, subprocess.TimeoutExpired):
        return ""
    name = ""
    for line in out.splitlines():
        m = re.match(r"- entity \d+: (.+?) \(", line)
        if m:
            name = m.group(1)
        elif "subtype Sensor" in line and name:
            return name
    return ""


def set_sensor_format(media_dev: str, media_fmt: str, w: int, h: int):
    """
    OV5640 这类 sensor 的尺寸/像素格式必须显式设。

    不设的话，上一次留下的模式（比如 JPEG 或 1280x720）会让 ffmpeg
    在 VIDIOC_STREAMON 时直接 EINVAL/Broken pipe。
    """
    entity = find_sensor_entity(media_dev)
    if not entity:
        return
    spec = f'"{entity}":0[fmt:{media_fmt}/{w}x{h}]'
    try:
        p = subprocess.run(["media-ctl", "-d", media_dev, "--set-v4l2", spec],
                           capture_output=True, text=True, timeout=10)
        if p.returncode != 0:
            LOG.debug("media-ctl %s failed: %s", spec, (p.stderr or "").strip())
    except (FileNotFoundError, subprocess.TimeoutExpired) as exc:
        LOG.debug("media-ctl unavailable: %s", exc)


def build_command(source: str, quality: str, bps: int, fps: int, sw_uvc: bool,
                  denoise: str = "cdn_off", input_format: str = "mjpeg",
                  x264_params: str = X264_LOW_LATENCY):
    w, h, default_fps = SIZES[quality]
    fps = fps or default_fps

    if source == "csi":
        return [
            "rpicam-vid", "-t", "0", "-n",
            "--inline", "--codec", "h264",
            "--width", str(w), "--height", str(h), "--framerate", str(fps),
            "--bitrate", str(bps), "--intra", str(fps),
            "--profile", "baseline", "--level", "4.2",
            "--denoise", denoise,
            "--flush", "-o", "-",
        ]

    if source.startswith("v4l2:"):
        # 通用 V4L2（CSI / USB 采集卡，软件编码）。
        # copy 滤镜不能省：sun6i_csi 给的 buffer 行对齐特殊，直接喂 swscale
        # 会掉到 8fps；copy 一次让 ffmpeg 自己分配对齐的内存后就能跑满。
        dev = source.split(":", 1)[1]
        cap_w, cap_h = capture_size(quality)
        vf = "copy"
        if (cap_w, cap_h) != (w, h):
            vf += f",scale={w}:{h}"
        vf += ",format=yuv420p"
        return ["ffmpeg", "-hide_banner", "-loglevel", "error",
                "-fflags", "nobuffer", "-flags", "low_delay",
                "-f", "v4l2", "-input_format", input_format,
                "-video_size", f"{cap_w}x{cap_h}", "-framerate", str(fps), "-i", dev,
                "-vf", vf,
                "-c:v", "libx264", "-preset", "ultrafast", "-tune", "zerolatency",
                "-x264-params", x264_params,
                "-profile:v", "baseline", "-g", str(max(1, fps)),
                "-b:v", str(bps), "-maxrate", str(int(bps * 1.2)),
                "-bufsize", str(bps),
                "-flush_packets", "1", "-f", "h264", "pipe:1"]

    if source.startswith("uvc:"):
        dev = source.split(":", 1)[1]
        head = ["ffmpeg", "-hide_banner", "-loglevel", "error",
                "-fflags", "nobuffer", "-flags", "low_delay",
                "-f", "v4l2", "-input_format", "mjpeg",
                "-video_size", f"{w}x{h}", "-framerate", str(fps), "-i", dev]
        if not sw_uvc:
            return head + ["-c:v", "h264_v4l2m2m", "-b:v", str(bps), "-g", str(fps),
                           "-bf", "0", "-flush_packets", "1", "-f", "h264", "pipe:1"]
        return head + ["-c:v", "libx264", "-preset", "ultrafast", "-tune", "zerolatency",
                       "-x264-params", x264_params,
                       "-profile:v", "baseline", "-g", str(fps), "-b:v", str(bps),
                       "-flush_packets", "1", "-f", "h264", "pipe:1"]

    # test / 兜底
    return ["ffmpeg", "-hide_banner", "-loglevel", "error", "-re", "-f", "lavfi",
            "-i", f"testsrc2=size={w}x{h}:rate={fps}",
            "-c:v", "libx264", "-preset", "ultrafast", "-tune", "zerolatency",
            "-x264-params", x264_params,
            "-profile:v", "baseline", "-g", str(fps), "-b:v", str(bps),
            "-flush_packets", "1", "-f", "h264", "pipe:1"]


def build_jpeg_command(source: str, quality: str, fps: int):
    """兜底：没有 videolink_mjpeg 时用 ffmpeg 的 MJPEG 直通（带 padding）。"""
    w, h, default_fps = SIZES[quality]
    fps = fps or default_fps
    if source == "test":
        return ["ffmpeg", "-hide_banner", "-loglevel", "error", "-re", "-f", "lavfi",
                "-i", f"testsrc2=size={w}x{h}:rate={fps}",
                "-c:v", "mjpeg", "-q:v", "5", "-f", "mjpeg", "pipe:1"]
    dev = source.split(":", 1)[1] if source.startswith("v4l2:") else "/dev/video0"
    return ["ffmpeg", "-hide_banner", "-loglevel", "error",
            "-fflags", "nobuffer", "-flags", "low_delay",
            "-f", "v4l2", "-input_format", "mjpeg",
            "-video_size", f"{w}x{h}", "-framerate", str(fps), "-i", dev,
            "-c:v", "copy", "-f", "mjpeg", "pipe:1"]


def detect_source() -> str:
    """csi / uvc:/dev/videoN / v4l2:/dev/videoN / test 的自动探测。"""
    try:
        out = subprocess.run(["rpicam-hello", "--list-cameras"],
                             capture_output=True, text=True, timeout=15)
        if re.search(r"^\s*0\s*:", out.stdout, re.M):
            return "csi"
    except (FileNotFoundError, subprocess.TimeoutExpired):
        pass

    try:
        for dev in sorted(glob.glob("/dev/video*")):
            info = subprocess.run(["v4l2-ctl", "-d", dev, "--info"],
                                  capture_output=True, text=True, timeout=5)
            text = (info.stdout or "") + (info.stderr or "")
            if "uvcvideo" in text:
                return "uvc:" + dev
    except (FileNotFoundError, subprocess.TimeoutExpired):
        pass

    # 通用 CSI（Allwinner sun6i、Rockchip 等）：不是 uvcvideo，
    # 但同样能出 UYVY/MJPEG，用 ffmpeg 软编。
    try:
        out = subprocess.run(["v4l2-ctl", "--list-devices"],
                             capture_output=True, text=True, timeout=10)
        for block in (out.stdout or "").split("\n\n"):
            low = block.lower()
            if ("csi" in low or "sun6i" in low) and "/dev/video" in block:
                m = re.search(r"(/dev/video\d+)", block)
                if m:
                    return "v4l2:" + m.group(1)
    except (FileNotFoundError, subprocess.TimeoutExpired):
        pass
    return "test"


# --------------------------------------------------------------------------- #
# 推流器（单工作线程，参数变了就重启编码器）
# --------------------------------------------------------------------------- #

class Streamer:
    def __init__(self, source: str, quality: str, fps: int, bps: int,
                 live_bitrate: str = "down", denoise: str = "cdn_off",
                 input_format: str = "mjpeg", media_dev: str = "/dev/media0",
                 media_fmt: str = "", codec: str = "h264",
                 mjpeg_helper: str = "", rtp_direct: bool = False,
                 hwenc_bin: str = "", hwenc_dir: str = ""):
        self.source = source
        self.live_bitrate = live_bitrate
        self.cfg_denoise = denoise
        self.quality = quality if quality in SIZES else "720p"
        self.fps = fps
        self.bps = bps or DEFAULT_BPS[self.quality]
        self.input_format = input_format or "mjpeg"
        self.media_dev = media_dev
        self.media_fmt = media_fmt
        self.mjpeg_helper = mjpeg_helper
        self.rtp_direct = rtp_direct
        self.hwenc_bin = hwenc_bin or PROFILE.get("hwenc_bin", "")
        self.hwenc_dir = hwenc_dir or PROFILE.get("hwenc_dir", "")
        if codec not in ("h264", "jpeg", "hw"):
            codec = "h264"
        # 硬件编码器缺失时自动回落，避免整条流起不来
        if codec == "hw" and not (self.hwenc_bin and os.path.exists(self.hwenc_bin)):
            LOG.warning("hw encoder missing (%s), fallback to libx264", self.hwenc_bin)
            codec = "h264"
        self.codec = codec
        self.host = None
        self.port = 5000
        self.tcp = False

        self._lock = threading.Lock()
        self._stop = threading.Event()
        self._wake = threading.Event()
        self._thread = threading.Thread(target=self._run, name="streamer", daemon=True)

        self.streaming = False
        self.frames = 0
        self.bytes = 0
        self.last_frame_at = 0.0
        self.sw_uvc = False
        self._last_emit_at = 0.0
        self._bps_at = 0.0
        self._ignored_bps = 0
        self._proc = None
        self._raw = None
        self._starting = False
        self._sock_tcp = None

    # -- 外部接口 ---------------------------------------------------------- #

    def start(self):
        if not self._thread.is_alive():
            self._thread.start()

    def begin(self, host: str, port: int, quality: str, tcp: bool, bps: int = 0,
              codec: str = ""):
        port = int(port or 5000)
        with self._lock:
            # 控制端在等首帧时会连续重发 start；参数没变就别重启编码器，
            # 否则每次重启都会推迟首帧，反过来触发更多 start。
            if ((self.streaming or self._starting)
                    and host == self.host and port == self.port
                    and bool(tcp) == self.tcp and quality == self.quality
                    and (not codec or codec == self.codec)):
                LOG.debug("start ignored: already streaming/starting %s -> %s:%s",
                          quality, host, port)
                return
            self._starting = True
            self.host, self.port, self.tcp = host, port, bool(tcp)
            if quality in SIZES:
                self.quality = quality
            if codec in ("h264", "jpeg"):
                self.codec = codec
            elif codec == "hw" and os.path.exists(self.hwenc_bin):
                self.codec = "hw"
            # 每次「重新连上」都回到该档位默认码率：
            # ABR 降下去之后不会再升（升码率要重启编码器），重连是唯一的恢复点。
            self.bps = DEFAULT_BPS[self.quality]
            if bps > 0:
                self.bps = max(BPS_MIN, min(BPS_MAX, int(bps)))
        LOG.info("start streaming to %s:%s quality=%s codec=%s bps=%s",
                 host, port, self.quality, self.codec, self.bps)
        self._wake.set()
        self._interrupt()

    def end(self):
        with self._lock:
            self.host = None
        self.streaming = False
        self._wake.set()
        self._interrupt()

    def set_quality(self, quality: str):
        if quality not in SIZES:
            return
        with self._lock:
            self.quality = quality
            self.bps = DEFAULT_BPS[quality]
        self._wake.set()
        self._interrupt()

    def set_bitrate(self, bps: int, force: bool = False):
        """
        ABR 的码率指令。注意：树莓派改码率只能重启 rpicam-vid，
        而相机重新初始化要 ~2.5 秒，用户看到的就是「卡一下」。
        所以默认（down）只接受大幅降码率，且 20 秒内最多一次；
        升码率只在下次自然重启（换画质/重连）时生效。
        控制端手动选码率时带 force=true，立即生效。
        """
        if self.codec == "jpeg":
            LOG.debug("bitrate %d ignored (jpeg direct has no encoder)", bps)
            return
        if self.codec == "hw":
            LOG.debug("bitrate %d ignored (hw encoder has fixed bitrate)", bps)
            return
        bps = max(BPS_MIN, min(BPS_MAX, int(bps)))
        with self._lock:
            cur = self.bps
            if abs(bps - cur) <= max(60_000, int(cur * 0.08)):
                return
            if self.streaming and not force:
                if self.live_bitrate == "off":
                    LOG.info("bitrate %d ignored (live-bitrate=off)", bps)
                    return
                if self.live_bitrate == "down" and bps > cur:
                    lvl = LOG.debug if bps == self._ignored_bps else LOG.info
                    lvl("bitrate %d ignored (increase needs restart)", bps)
                    self._ignored_bps = bps
                    return
                if time.monotonic() - self._bps_at < 20.0:
                    LOG.info("bitrate %d ignored (rate limit)", bps)
                    return
            self.bps = bps
            self._bps_at = time.monotonic()
        LOG.info("bitrate -> %d (restart encoder)", bps)
        self._wake.set()
        self._interrupt()

    def _interrupt(self):
        """让阻塞在 read_exact() 的编码器退出。begin/end/换画质/停流都要用：
        只 set _wake 不够——读不到下一帧时线程会一直卡在管道上，旧进程
        还会占着 CMA/V4L2，下一次 start 就分配不到内存。"""
        proc = self._proc
        if proc is not None:
            try:
                proc.kill()
            except Exception:
                pass

    def close(self):
        self._stop.set()
        self._wake.set()
        # read_exact() 可能正阻塞在编码器 stdout 上；先杀掉编码器让它返回 EOF，
        # 否则 systemd stop 会一直等到 join 超时。raw(ffmpeg) 由 _pump 的
        # finally 正常 terminate，避免把 sun6i_csi 留在半开状态。
        self._interrupt()

    def join(self, timeout: float = 6.0):
        if self._thread.is_alive():
            self._thread.join(timeout)

    # -- 工作线程 ---------------------------------------------------------- #

    def _run(self):
        while not self._stop.is_set():
            with self._lock:
                host, port, tcp = self.host, self.port, self.tcp
                quality, bps = self.quality, self.bps
                source, codec = self.source, self.codec
            if not host:
                self._wake.wait(0.25)
                self._wake.clear()
                continue
            self._wake.clear()
            try:
                self._pump(host, port, tcp, quality, bps, source, codec)
            except Exception as exc:                      # 不要让线程死掉
                LOG.exception("pipeline error: %s", exc)
                self._wake.wait(1.0)
            finally:
                self.streaming = False
                self._starting = False
                self._kill_proc()
                self._close_tcp()

    def _pump(self, host, port, tcp, quality, bps, source, codec):
        if source.startswith("v4l2:") and self.media_fmt:
            cap_w, cap_h = capture_size(quality)
            fmt = "JPEG_1X8" if codec == "jpeg" else self.media_fmt
            set_sensor_format(self.media_dev, fmt, cap_w, cap_h)
        if codec == "jpeg":
            self._pump_jpeg(host, port, quality, source)
            return
        if codec == "hw":
            self._pump_hw(host, port, quality, source)
            return
        x264p = X264_LOW_LATENCY
        if self.rtp_direct and not tcp:
            x264p += ":slice-max-size=1000"
        cmd = build_command(source, quality, bps, self.fps, self.sw_uvc,
                            self.cfg_denoise, self.input_format, x264p)
        direct = False
        if (self.rtp_direct and not tcp
                and (source.startswith("v4l2:") or source == "test")
                and cmd[-3:] == ["-f", "h264", "pipe:1"]):
            # 让 ffmpeg 直接打包 RTP：编码完一帧就发，不再等下一帧的第一个
            # slice 来收尾（我们自己的打包器会多压一帧，30fps 下约 33ms）。
            # h264_mode0 关掉 STAP-A（控制端不认），配合 slice-max-size=1000
            # 保证每个 NAL 都能单独放进一个包，不做 FU-A、不触发 IP 分片。
            cmd = cmd[:-3] + [
                "-vsync", "0",
                "-f", "rtp", "-payload_type", "96", "-rtpflags", "h264_mode0",
                "-ssrc", str(random.getrandbits(31)),
                f"rtp://{host}:{port}?pkt_size=1200",
                "-progress", "pipe:1", "-nostats",
            ]
            direct = True
        LOG.info("encoder: %s", " ".join(cmd))
        try:
            proc = subprocess.Popen(cmd, stdout=subprocess.PIPE, stderr=subprocess.PIPE)
        except FileNotFoundError as exc:
            LOG.error("encoder missing: %s", exc)
            self._wake.wait(3.0)
            return

        self._proc = proc
        if direct:
            self._pump_direct(proc, host, port, quality)
            return
        sender = None if tcp else RtpSender(host, port, self.fps or SIZES[quality][2])
        if tcp:
            try:
                self._sock_tcp = socket.create_connection((host, port), timeout=3)
                self._sock_tcp.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
            except OSError as exc:
                LOG.warning("tcp connect failed: %s", exc)
                return

        parser, aub = AnnexBParser(), AuBuilder()
        started = time.monotonic()
        last_data = started
        self.streaming = True
        self.last_frame_at = time.time()
        LOG.info("streaming %s -> %s:%s (%s)", quality, host, port, "tcp" if tcp else "udp")

        try:
            fd = proc.stdout.fileno()
            while not self._stop.is_set() and not self._wake.is_set():
                # 一帧可能由多个 slice 组成（x264 sliced-threads）。
                # 正常情况由「下一帧的第一片」收尾；只有流真的停了才靠超时兜底，
                # 所以超时给大一点（200ms），避免编码慢时把一帧拆成两帧。
                timeout = 0.2
                ready, _, _ = select.select([fd], [], [], timeout)
                if not ready:
                    if aub.has_vcl:
                        self._emit(aub.take(), sender)
                    if proc.poll() is not None:
                        LOG.warning("encoder exited (%s)", proc.returncode)
                        break
                    if time.monotonic() - last_data > 5.0:
                        LOG.warning("no encoded data for 5s, restarting encoder")
                        break
                    continue

                data = os.read(fd, 1 << 16)
                if not data:
                    break
                last_data = time.monotonic()

                for nal in parser.feed(data):
                    done = aub.push(nal)
                    if done:
                        self._emit(done, sender)

            # 参数变更/退出前把最后一帧吐出去
            tail = aub.take()
            if tail:
                self._emit(tail, sender)

            # 编码器启动 3 秒内就挂掉，多半是硬件编码不支持，换成软件编码重试一次
            if (proc.poll() not in (None, 0) and not self.sw_uvc
                    and source.startswith("uvc:") and time.monotonic() - started < 3.0):
                err = proc.stderr.read(2000).decode("utf-8", "replace").strip()
                LOG.warning("h264_v4l2m2m failed (%s), fallback to libx264", err[-300:])
                self.sw_uvc = True
                self._wake.set()
        finally:
            if sender:
                sender.close()

    def _pump_hw(self, host, port, quality, source):
        """H5 VE 硬编：ffmpeg 只做采集 + YUYV->YUV420，videolink_hwenc 出帧。

        videolink_hwenc 输出的是 [u32 长度][Annex-B] 记录流：第一条是 SPS/PPS，
        之后每帧一条。打包器拿到完整帧立刻发，不用等下一帧起始码（省 33ms）。
        AVC 编码器整帧一个 slice，所以每帧恰好一个 VCL NAL，标记位直接打上。
        """
        w, h, fps = SIZES[quality]
        fps = fps or self.fps or 30
        cap_w, cap_h = capture_size(quality)
        dev = source.split(":", 1)[1] if source.startswith("v4l2:") else "/dev/video0"
        raw_cmd = [
            "ffmpeg", "-hide_banner", "-loglevel", "error",
            "-f", "v4l2", "-input_format", self.input_format or "uyvy422",
            "-video_size", "%dx%d" % (cap_w, cap_h), "-framerate", str(fps),
            "-i", dev,
            "-vf", "copy,format=yuv420p",
            "-f", "rawvideo", "-pix_fmt", "yuv420p", "-",
        ]
        enc_cmd = [self.hwenc_bin, "-f", "0", "-s", str(h), "-d", str(h),
                   "-n", "100000000"]
        env = dict(os.environ)
        libdir = os.path.join(self.hwenc_dir, "lib")
        if os.path.isdir(libdir):
            env["LD_LIBRARY_PATH"] = libdir + (":" + env["LD_LIBRARY_PATH"]
                                               if env.get("LD_LIBRARY_PATH") else "")
        LOG.info("hw encoder: %s | %s", " ".join(raw_cmd), " ".join(enc_cmd))
        rawlog = open("/tmp/videolink_raw.log", "ab", buffering=0)
        raw = subprocess.Popen(raw_cmd, stdout=subprocess.PIPE,
                               stderr=rawlog)
        # 编码器的 debug 日志走 stderr。必须持续消费/重定向，否则 64KB
        # 管道写满后编码器会卡死，表现为 bad record(0) 和反复重连。
        hwlog = open("/tmp/videolink_hwenc.log", "ab", buffering=0)
        try:
            enc = subprocess.Popen(enc_cmd, stdin=raw.stdout,
                                   stdout=subprocess.PIPE, stderr=hwlog,
                                   cwd=self.hwenc_dir, env=env)
        except OSError as exc:
            LOG.error("hw encoder spawn failed: %s", exc)
            raw.kill()
            rawlog.close()
            hwlog.close()
            self._wake.wait(3.0)
            return
        raw.stdout.close()
        self._proc = enc
        self._raw = raw
        sender = RtpSender(host, port, fps)
        sps = pps = None
        self.streaming = True
        self.last_frame_at = time.time()
        LOG.info("streaming %s -> %s:%s (hw)", quality, host, port)
        fd = enc.stdout.fileno()
        last_data = time.monotonic()
        try:
            while not self._stop.is_set() and not self._wake.is_set():
                # 编码器偶尔会卡在 VE 等中断里（进程 D 状态，SIGKILL 也没用）。
                # 用 select 做 4 秒无数据看门狗：切回 libx264，至少画面还在。
                try:
                    ready, _, _ = select.select([fd], [], [], 1.0)
                except (OSError, ValueError):
                    break
                if not ready:
                    if time.monotonic() - last_data > 4.0:
                        LOG.warning("hw encoder stalled 4s, fallback to libx264")
                        self.codec = "h264"
                        break
                    continue
                hdr = read_exact(fd, 4)
                if hdr is None:
                    LOG.warning("hw encoder eof")
                    break
                size = struct.unpack("<I", hdr)[0]
                if size <= 0 or size > (8 << 20):
                    LOG.warning("hw encoder bad record (%d)", size)
                    break
                data = read_exact(fd, size)
                if data is None:
                    LOG.warning("hw encoder truncated record")
                    break
                last_data = time.monotonic()
                nals = split_annexb(data)
                vcl = [n for n in nals if (n[0] & 0x1F) in (1, 5)]
                if not vcl:
                    for nal in nals:
                        if (nal[0] & 0x1F) == 7:
                            sps = nal
                        elif (nal[0] & 0x1F) == 8:
                            pps = nal
                    continue
                au = list(nals)
                has_ps = any((n[0] & 0x1F) in (7, 8) for n in au)
                if (vcl[0][0] & 0x1F) == 5 and not has_ps and sps and pps:
                    au = [sps, pps] + au   # IDR 前补 SPS/PPS，方便中途加入
                self._emit(au, sender)
        finally:
            sender.close()
            try:
                enc.kill()
            except OSError:
                pass
            raw.kill()
            for proc in (enc, raw):
                try:
                    proc.wait(timeout=1)
                except Exception:
                    pass
            self._proc = None
            self._raw = None
            for fh in (hwlog, rawlog):
                try:
                    fh.close()
                except OSError:
                    pass

    def _pump_direct(self, proc, host, port, quality):
        """ffmpeg 直接发 RTP：只读 -progress 的 frame/total_size 做遥测。"""
        base_frames, base_bytes = self.frames, self.bytes

        def read_progress():
            try:
                for raw in proc.stdout:
                    line = raw.decode("utf-8", "replace").strip()
                    if line.startswith("frame="):
                        try:
                            self.frames = base_frames + int(line[6:])
                        except ValueError:
                            pass
                    elif line.startswith("total_size="):
                        try:
                            self.bytes = base_bytes + int(line[11:])
                        except ValueError:
                            pass
                    elif line.startswith("progress=end"):
                        break
            except Exception:
                pass

        threading.Thread(target=read_progress, name="progress", daemon=True).start()
        self.streaming = True
        self.last_frame_at = time.time()
        LOG.info("streaming %s -> %s:%s (rtp direct)", quality, host, port)
        while not self._stop.is_set() and not self._wake.is_set():
            if proc.poll() is not None:
                LOG.warning("ffmpeg rtp exited (%s)", proc.returncode)
                break
            time.sleep(0.2)
        if proc.poll() not in (None, 0):
            try:
                err = proc.stderr.read(2000).decode("utf-8", "replace").strip()
            except Exception:
                err = ""
            if err:
                LOG.warning("ffmpeg rtp error: %s", err[-300:])

    def _pump_jpeg(self, host, port, quality, source):
        w, h, default_fps = SIZES[quality]
        fps = self.fps or default_fps
        if (self.mjpeg_helper and source.startswith("v4l2:")
                and os.path.exists(self.mjpeg_helper)):
            cmd = [self.mjpeg_helper, str(w), str(h), str(fps)]
            reader = JpegReader()
        else:
            cmd = build_jpeg_command(source, quality, fps)
            reader = JpegSplitter()
        LOG.info("jpeg source: %s", " ".join(cmd))
        try:
            proc = subprocess.Popen(cmd, stdout=subprocess.PIPE, stderr=subprocess.PIPE)
        except FileNotFoundError as exc:
            LOG.error("jpeg capture missing: %s", exc)
            self._wake.wait(3.0)
            return

        self._proc = proc
        sender = JpegSender(host, port)
        last_data = time.monotonic()
        self.streaming = True
        self.last_frame_at = time.time()
        LOG.info("streaming %s jpeg -> %s:%s", quality, host, port)

        try:
            fd = proc.stdout.fileno()
            while not self._stop.is_set() and not self._wake.is_set():
                ready, _, _ = select.select([fd], [], [], 0.2)
                if not ready:
                    if proc.poll() is not None:
                        LOG.warning("jpeg capture exited (%s)", proc.returncode)
                        break
                    if time.monotonic() - last_data > 5.0:
                        LOG.warning("no jpeg data for 5s, restarting capture")
                        break
                    continue

                data = os.read(fd, 1 << 16)
                if not data:
                    break
                last_data = time.monotonic()
                for jpeg in reader.feed(data):
                    sender.send_frame(jpeg)
                    self.frames += 1
                    self.last_frame_at = time.time()
                if sender.bytes:
                    self.bytes += sender.bytes
                    sender.bytes = 0

            if proc.poll() not in (None, 0):
                err = proc.stderr.read(2000).decode("utf-8", "replace").strip()
                if err:
                    LOG.warning("jpeg capture error: %s", err[-300:])
        finally:
            sender.close()

    def _emit(self, nals, sender):
        now = time.time()
        gap = now - (self._last_emit_at or now)
        if gap > 0.4:
            LOG.warning("frame gap %.0f ms", gap * 1000)
        self._last_emit_at = now
        self.frames += 1
        self.last_frame_at = now
        if sender is not None:
            sender.send_au(nals)
            self.bytes += sender.bytes
            sender.bytes = 0
            return
        sock = self._sock_tcp
        if sock is None:
            return
        try:
            for nal in nals:
                sock.sendall(b"\x00\x00\x00\x01" + nal)
                self.bytes += len(nal) + 4
        except OSError as exc:
            LOG.warning("tcp send failed: %s", exc)
            self._wake.set()

    def _kill_proc(self):
        proc, self._proc = self._proc, None
        raw, self._raw = self._raw, None
        if raw is not None and raw is not proc:
            # ffmpeg 采集进程优先 SIGTERM，避免 CSI 半开
            try:
                if raw.poll() is None:
                    raw.terminate()
                    try:
                        raw.wait(timeout=2)
                    except subprocess.TimeoutExpired:
                        raw.kill()
            except Exception:
                pass
        if proc is None:
            return
        # 先 SIGTERM 让 ffmpeg / videolink_mjpeg 正常关闭 V4L2。
        # 直接 SIGKILL 会把 sun6i_csi 留在半开状态，严重时触发看门狗重启。
        try:
            if proc.poll() is None:
                proc.terminate()
                try:
                    proc.wait(timeout=3)
                except subprocess.TimeoutExpired:
                    LOG.warning("encoder did not exit on SIGTERM, killing")
                    proc.kill()
                    proc.wait(timeout=2)
        except Exception:
            pass
        try:
            proc.stdout.close()
            proc.stderr.close()
        except Exception:
            pass

    def _close_tcp(self):
        sock, self._sock_tcp = self._sock_tcp, None
        if sock is not None:
            try:
                sock.close()
            except OSError:
                pass


# --------------------------------------------------------------------------- #
# 遥测
# --------------------------------------------------------------------------- #

def read_temp() -> float:
    try:
        return int(Path("/sys/class/thermal/thermal_zone0/temp").read_text()) / 1000.0
    except (OSError, ValueError):
        return 0.0


def read_link():
    """返回 (rssi_dbm, link_mbps)。有 WiFi 用 /proc/net/wireless，否则用有线速率。"""
    try:
        for line in Path("/proc/net/wireless").read_text().splitlines():
            m = re.match(r"\s*(\w+):\s+[0-9a-f:]+\s+(\S+)\s+(\S+)", line)
            if not m:
                continue
            sig = int(float(m.group(3).rstrip(".")))
            if sig < 0:
                link = 0
                try:
                    link = int(Path(f"/sys/class/net/{m.group(1)}/speed").read_text())
                except (OSError, ValueError):
                    pass
                return sig, link
    except OSError:
        pass
    for name in ("eth0", "end0"):
        try:
            return -40, int(Path(f"/sys/class/net/{name}/speed").read_text())
        except (OSError, ValueError):
            continue
    return -40, 0


class Telemetry(threading.Thread):
    def __init__(self, streamer: Streamer, mode: str = "car"):
        super().__init__(name="telemetry", daemon=True)
        self.streamer = streamer
        self.mode = mode
        self.sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        self.port = 5002
        self._stop = threading.Event()
        self.prev_frames = 0
        self.prev_bytes = 0
        self.prev_at = time.monotonic()
        self.arm_state = False

    def run(self):
        while not self._stop.is_set():
            try:
                self._tick()
            except Exception as exc:
                LOG.debug("telemetry: %s", exc)
            self._stop.wait(1.0)

    def _tick(self):
        host = self.streamer.host
        if not host:
            return
        now = time.monotonic()
        dt = max(1e-3, now - self.prev_at)
        fps = int((self.streamer.frames - self.prev_frames) / dt)
        kbps = int((self.streamer.bytes - self.prev_bytes) * 8 / dt / 1000)
        self.prev_frames, self.prev_bytes, self.prev_at = self.streamer.frames, self.streamer.bytes, now

        w, h, _ = SIZES[self.streamer.quality]
        rssi, link = read_link()
        msg = {
            "type": "tele", "mode": self.mode,
            "w": w, "h": h, "fps": fps, "kbps": kbps,
            "camEnc": 0,                       # 树莓派侧不好量 cam→enc，置 0
            "bat": -1, "chg": True,            # 无电池：控制端显示 "--"
            "temp": round(read_temp(), 1),
            "rssi": rssi, "link": link,
            "fc": {"connected": False, "armed": self.arm_state},
            "ai": {"enabled": False, "autonomy": False, "state": "",
                   "emotion": "", "user": "", "reply": "", "ptt": False},
        }
        try:
            self.sock.sendto(json.dumps(msg, separators=(",", ":")).encode(), (host, self.port))
        except OSError:
            pass

    def close(self):
        self._stop.set()
        self.sock.close()


# --------------------------------------------------------------------------- #
# 控制服务
# --------------------------------------------------------------------------- #

class ControlServer:
    """UDP 5001：配对签名、seq 去重、失败封禁，命令集与 App 的 ControlServer.kt 对齐。"""

    def __init__(self, app: "App", port: int = 5001):
        self.app = app
        self.port = port
        self.sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        self.sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        self.sock.bind(("0.0.0.0", port))
        self._stop = threading.Event()
        self._thread = threading.Thread(target=self._loop, name="control", daemon=True)

        self._fail = {}       # ip -> [failures, ban_until]
        self._seq = {}        # ip -> [last_seq, last_seq_at]

    def start(self):
        self._thread.start()

    def close(self):
        self._stop.set()
        try:
            self.sock.close()
        except OSError:
            pass

    # -- 主循环 ------------------------------------------------------------ #

    def _loop(self):
        while not self._stop.is_set():
            try:
                data, addr = self.sock.recvfrom(4096)
            except OSError:
                break
            ip = addr[0]
            try:
                envelope = json.loads(data.decode("utf-8", "replace"))
            except ValueError:
                continue                      # 局域网里的其它广播包
            if not isinstance(envelope, dict):
                continue
            try:
                self._handle(envelope, addr, ip)
            except Exception as exc:
                LOG.debug("control error from %s: %s", ip, exc)

    def _handle(self, envelope, addr, ip):
        token = self.app.pairing.token

        if "p" in envelope:
            body = envelope.get("p") or ""
            if not self.app.pairing.verify(body, str(envelope.get("sig") or "")):
                self._reject(addr, ip)
                return
            try:
                payload = json.loads(body)
            except ValueError:
                return
        else:
            # 未配对时只允许 discover / pair，且不泄露状态（与 App 行为一致）
            cmd0 = envelope.get("cmd")
            if cmd0 == "discover":
                # 未配对时只给身份/能力，不给运行状态；配对窗口内或已配对
                # 的控制端可以拿到完整 status（含 qualities/bitrates）。
                reply = {"ok": True, "pairing": bool(token),
                         "auto_pair": self.app.pair_open(ip),
                         "name": socket.gethostname(),
                         "mode": self.app.mode}
                if not token or self.app.qr_allow(ip):
                    st = self.app.status_obj()
                    st["paired"] = bool(token)
                    st.update(reply)
                    reply = st
                self._reply(addr, reply)
            elif cmd0 == "pair":
                self.app.handle_pair(addr, ip)
            else:
                self._reject(addr, ip)
            return

        self._fail.pop(ip, None)

        seq = int(payload.get("seq") or 0)
        if seq > 0:
            now = time.time()
            old, old_at = self._seq.get(ip, (0, 0.0))
            if old and seq <= old and now - old_at < 600:
                self._reply(addr, {"ok": False, "error": "replay"})
                return
            self._seq[ip] = (seq, now)

        cmd = payload.get("cmd") or ""
        if cmd in ("car", "ctrl"):          # 30Hz 摇杆包，别刷日志
            LOG.debug("control: %s from %s", cmd, ip)
        else:
            LOG.info("control: %s from %s", cmd, ip)
        self.app.dispatch(cmd, payload, addr)

    def _reject(self, addr, ip):
        now = time.time()
        fails, ban = self._fail.get(ip, (0, 0.0))
        if now < ban:
            return
        fails += 1
        if fails >= 5:
            self._fail[ip] = (0, now + 60)
            LOG.warning("control auth banned 60s: %s", ip)
            return
        self._fail[ip] = (fails, ban)
        LOG.warning("control auth failed: %s", ip)
        self._reply(addr, {"ok": False, "error": "auth"})

    def _reply(self, addr, obj):
        try:
            self.sock.sendto(json.dumps(obj, separators=(",", ":")).encode(), addr)
        except OSError:
            pass


# --------------------------------------------------------------------------- #
# 应用主体
# --------------------------------------------------------------------------- #

class App:
    def __init__(self, cfg):
        self.cfg = cfg
        self.mode = cfg.mode
        self.pairing = PairingStore(Path(cfg.state_dir) / "pairing")
        self.source = cfg.source if cfg.source != "auto" else detect_source()
        self.streamer = Streamer(self.source, cfg.quality, cfg.fps, cfg.bitrate,
                                 cfg.live_bitrate, cfg.denoise,
                                 cfg.input_format or PROFILE.get("input_format", "mjpeg"),
                                 cfg.media_dev,
                                 cfg.media_fmt or PROFILE.get("media_fmt", ""),
                                 cfg.codec,
                                 cfg.mjpeg_helper or PROFILE.get("mjpeg_helper", ""),
                                 cfg.rtp_direct,
                                 cfg.hwenc_bin or PROFILE.get("hwenc_bin", ""),
                                 cfg.hwenc_dir or PROFILE.get("hwenc_dir", ""))
        self.telemetry = Telemetry(self.streamer, self.mode)
        self.control = ControlServer(self, cfg.ctrl_port)
        self._cmd_sock = None
        self.started_at = time.time()
        self.paired_file = Path(cfg.state_dir) / "paired"
        self.pair_deadline = self.started_at + max(0, cfg.pair_window)
        self.direct_ap = None
        self.qr = None

    def qr_host(self) -> str:
        if self.direct_ap is not None and self.direct_ap.started:
            return "10.42.0.1"
        return local_ip()

    def qr_allow(self, ip: str) -> bool:
        if ip.startswith("127.") or ip.startswith("10.42.0."):
            return True
        try:
            recorded = self.paired_file.read_text().split()[0]
        except (OSError, IndexError):
            recorded = ""
        if recorded and recorded == ip:
            return True
        return self.pair_open(ip)

    def run(self):
        LOG.info("pairing code: %s", self.pairing.display)
        LOG.info("source: %s codec: %s", self.source, self.streamer.codec)
        self.streamer.start()
        self.telemetry.start()
        self.control.start()

        if getattr(self.cfg, "direct", False) and DirectAp is not None:
            self.direct_ap = DirectAp(self.cfg.direct_ssid, self.cfg.direct_pass)
            if not self.direct_ap.start():
                LOG.warning("direct AP unavailable; staying on station WiFi")
                self.direct_ap = None

        if getattr(self.cfg, "qr_http", True) and QrServer is not None:
            direct = self.direct_ap is not None and self.direct_ap.started
            self.qr = QrServer(
                token=self.pairing.token,
                name=socket.gethostname(),
                mode=self.mode,
                port=self.cfg.ctrl_port,
                http_port=self.cfg.qr_port,
                bind=self.cfg.qr_bind,
                host_provider=self.qr_host,
                allow_provider=self.qr_allow,
                direct_ssid=self.cfg.direct_ssid if direct else "",
                direct_pass=self.cfg.direct_pass if direct else "",
                direct=direct,
            )
            self.qr.start()
            LOG.info("connect page: http://%s:%d/  pairing=%s",
                     self.qr_host(), self.cfg.qr_port, self.pairing.display)

        if self.cfg.autostart and self.cfg.host:
            self.streamer.begin(self.cfg.host, self.cfg.stream_port,
                                self.cfg.quality, False)

        # systemd stop 默认直接 SIGTERM。这里自己收尾，先让编码器/采集进程
        # 正常关闭 V4L2，否则 sun6i_csi 可能挂住并触发看门狗重启。
        stop = threading.Event()

        def on_signal(signum, _frame):
            LOG.info("signal %s, shutting down", signum)
            stop.set()

        for sig in (signal.SIGTERM, signal.SIGINT):
            try:
                signal.signal(sig, on_signal)
            except (ValueError, OSError):
                pass

        try:
            while not stop.wait(1.0):
                pass
        finally:
            LOG.info("bye")
            if self.qr is not None:
                self.qr.stop()
            self.control.close()
            self.telemetry.close()
            self.streamer.close()
            self.streamer.join(6.0)
            if self.direct_ap is not None:
                self.direct_ap.stop()

    # -- 控制端引导配网 ---------------------------------------------------- #

    def enter_setup_mode(self):
        """停流并启动强制配网热点（videolink-pi-setup-force.service）。"""
        LOG.info("controller requested WiFi setup")
        try:
            self.streamer.end()
            self.streamer.join(3.0)
        except Exception as exc:
            LOG.warning("stop streamer before setup failed: %s", exc)
        time.sleep(0.3)
        try:
            subprocess.run(["systemctl", "start", "--no-block",
                            "videolink-pi-setup-force.service"], timeout=10)
        except Exception as exc:
            LOG.warning("setup service start failed: %s", exc)

    # -- 自动配对 ---------------------------------------------------------- #

    def pair_open(self, ip: str) -> bool:
        """是否允许这个来源免配对码取令牌：
        配网热点里的客户端（人在设备旁边），或者开机后的配对窗口内且还没人配对过。"""
        if ip.startswith("10.42.0."):
            return True
        if not self.paired_file.exists():
            return True                    # 还没被认领：无头设备常规做法，谁先来谁配对
        try:
            recorded = self.paired_file.read_text().split()[0]
        except (OSError, IndexError):
            recorded = ""
        if recorded == ip:
            return True                    # 同一台控制端重装 App 也能再配对
        return time.time() < self.pair_deadline   # 开机窗口内允许换一台控制端

    def handle_pair(self, addr, ip: str):
        if not self.pair_open(ip):
            LOG.warning("pair refused from %s (window closed)", ip)
            self.control._reply(addr, {"ok": False, "error": "pair closed"})
            return
        self.paired_file.parent.mkdir(parents=True, exist_ok=True)
        self.paired_file.write_text(f"{ip} {time.strftime('%Y-%m-%d %H:%M:%S')}\n")
        LOG.info("paired with %s (auto)", ip)
        self.control._reply(addr, {
            "ok": True,
            "token": self.pairing.token,
            "pairing": self.pairing.display,
            "name": socket.gethostname(),
            "ip": ip,
            "mode": self.mode,
            "qualities": [
                {"id": q, "w": wh[0], "h": wh[1], "fps": wh[2],
                 "bps": DEFAULT_BPS[q]} for q, wh in SIZES.items()
            ],
            "bitrates": BITRATE_CHOICES,
            "codecs": ["h264", "jpeg"],
            "status": self.status_text(),
        })

    # -- 状态 / 命令分发 ---------------------------------------------------- #

    def status_obj(self):
        return {
            "ok": True,
            "paired": True,
            "state": "streaming" if self.streamer.streaming else "idle",
            "status": self.status_text(),
            "mode": self.mode,
            "src": self.source,
            "quality": self.streamer.quality,
            "bitrate": self.streamer.bps,
            "qualities": [
                {"id": q, "w": wh[0], "h": wh[1], "fps": wh[2],
                 "bps": DEFAULT_BPS[q]} for q, wh in SIZES.items()
            ],
            "bitrates": BITRATE_CHOICES,
            "codecs": ["h264", "jpeg"],
            "codec": self.streamer.codec,
            # 方便外部算真实帧率/码率：隔几秒取两次做差
            "frames": self.streamer.frames,
            "bytes": self.streamer.bytes,
            "t": round(time.time(), 3),
        }

    def status_text(self):
        w, h, _ = SIZES[self.streamer.quality]
        return f"{w}x{h} · {self.streamer.bps // 1000}kbps · {self.source}"

    def dispatch(self, cmd, payload, addr):
        if cmd in ("discover", "status"):
            if not payload.get("seq") and cmd == "discover":
                self.control._reply(addr, {"ok": True, "pairing": True})
                return
            st = self.status_obj()
            st["name"] = socket.gethostname()
            st["pairing"] = bool(self.pairing.token)
            st["auto_pair"] = self.pair_open(addr[0])
            self.control._reply(addr, st)

        elif cmd == "start":
            host = payload.get("host") or addr[0]
            # Waydroid / 模拟器给的是容器内网地址（192.168.240.x、10.0.2.x），
            # 外面根本路由不到，这时改用控制包的真实来源地址。
            if host.startswith("192.168.240.") or host.startswith("10.0.2."):
                LOG.info("target %s is container NAT, using source %s", host, addr[0])
                host = addr[0]
            port = int(payload.get("port") or self.cfg.stream_port)
            quality = payload.get("quality") or self.streamer.quality
            codec = str(payload.get("codec") or "")
            self.streamer.begin(host, port, quality, bool(payload.get("tcp")),
                                int(payload.get("bps") or 0), codec)
            self.control._reply(addr, self.status_obj())

        elif cmd == "stop":
            self.streamer.end()
            self.control._reply(addr, self.status_obj())

        elif cmd == "wifi":
            # 控制端 App 引导配网：先回包，再停流、起强制配网热点。
            # 只能由已配对控制端（带 HMAC）触发。
            self.control._reply(addr, {"ok": True, "setup": True,
                                       "ssid": "VideoLink-Pi",
                                       "addr": "10.42.0.1"})
            threading.Thread(target=self.enter_setup_mode, daemon=True).start()

        elif cmd == "quality":
            self.streamer.set_quality(payload.get("quality") or "720p")
            self.control._reply(addr, self.status_obj())

        elif cmd == "bitrate":
            self.streamer.set_bitrate(int(payload.get("bps") or 0),
                                      bool(payload.get("force")))
            self.control._reply(addr, self.status_obj())

        elif cmd == "pair":
            self.handle_pair(addr, addr[0])

        elif cmd == "arm":
            self.telemetry.arm_state = bool(payload.get("on"))
            self._hook(cmd, payload)
            self.control._reply(addr, self.status_obj())

        elif cmd in ("torch", "ai", "aiptt", "aistop"):
            self._hook(cmd, payload)
            self.control._reply(addr, self.status_obj())

        elif cmd == "ctrl":
            self._hook(cmd, payload)          # 摇杆，不回复以免抢带宽

        elif cmd == "car":
            self._hook(cmd, payload)

        else:
            self.control._reply(addr, {"ok": False, "error": "unknown cmd"})

    def _hook(self, cmd, payload):
        """遥控指令转给执行器：优先 Unix 数据报（PWM 守护进程），否则跑外挂脚本。"""
        data = json.dumps({"cmd": cmd, **payload}, separators=(",", ":"))
        if self.cfg.cmd_socket and cmd in ("car", "ctrl", "arm", "stop", "aistop"):
            try:
                if self._cmd_sock is None:
                    self._cmd_sock = socket.socket(socket.AF_UNIX, socket.SOCK_DGRAM)
                self._cmd_sock.sendto(data.encode(), self.cfg.cmd_socket)
            except OSError as exc:
                LOG.debug("cmd socket: %s", exc)
            return
        hook = self.cfg.cmd_hook
        if not hook:
            return

        def call():
            try:
                subprocess.run([hook], input=data.encode(), timeout=2,
                               stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
            except Exception as exc:
                LOG.debug("hook failed: %s", exc)

        threading.Thread(target=call, daemon=True).start()


# --------------------------------------------------------------------------- #
# 入口
# --------------------------------------------------------------------------- #

def main(argv=None):
    argv = list(sys.argv[1:] if argv is None else argv)
    # 先看 --profile，再把档位表定下来，后面的 --quality choices 才正确
    pre = argparse.ArgumentParser(add_help=False)
    pre.add_argument("--profile", default="default")
    known, _ = pre.parse_known_args(argv)
    apply_profile(known.profile)

    ap = argparse.ArgumentParser(
        description="VideoLink 被控端（RTP/H.264 + 配对控制 + 遥测）")
    ap.add_argument("--profile", default=known.profile, choices=list(PROFILES),
                    help="设备档位：default=树莓派, orangepi=Orange Pi Zero Plus2")
    ap.add_argument("--source", default="auto",
                    help="auto | csi | uvc:/dev/video2 | v4l2:/dev/video0 | test")
    ap.add_argument("--input-format", default="",
                    help="V4L2 输入像素格式（uyvy422 / mjpeg / nv12），默认按 profile")
    ap.add_argument("--media-dev", default="/dev/media0",
                    help="media 设备节点，用于在启动前设置 sensor 尺寸/格式")
    ap.add_argument("--media-fmt", default="",
                    help="sensor mbus 格式（如 UYVY8_2X8），默认按 profile")
    ap.add_argument("--quality", default=PROFILE.get("default_quality", "720p"),
                    choices=list(SIZES))
    ap.add_argument("--fps", type=int, default=0, help="0 = 用档位默认帧率")
    ap.add_argument("--bitrate", type=int, default=0, help="0 = 用档位默认码率")
    ap.add_argument("--ctrl-port", type=int, default=5001)
    ap.add_argument("--stream-port", type=int, default=5000)
    ap.add_argument("--state-dir", default="/var/lib/videolink-pi")
    ap.add_argument("--mode", default="car", choices=["car", "drone"],
                    help="被控端自己的模式，控制端只负责显示（默认 car）")
    ap.add_argument("--codec", default=PROFILE.get("default_codec", "h264"),
                    choices=["h264", "jpeg", "hw"],
                    help="h264=软编推流；hw=H5 VE 硬编推流（需 cedar_ve + videolink_hwenc）；jpeg=JPEG 直出")
    ap.add_argument("--hwenc-bin", default=PROFILE.get("hwenc_bin", ""),
                    help="videolink_hwenc 可执行文件（hw 编码用）")
    ap.add_argument("--hwenc-dir", default=PROFILE.get("hwenc_dir", ""),
                    help="videolink_hwenc 所在目录（lib/ 下有 Allwinner 用户态库）")
    ap.add_argument("--mjpeg-helper", default=PROFILE.get("mjpeg_helper", ""),
                    help="videolink_mjpeg 可执行文件，JPEG 直出时用它读 V4L2")
    ap.add_argument("--rtp-direct", dest="rtp_direct", action="store_true",
                    default=PROFILE.get("rtp_direct", False),
                    help="H.264 由 ffmpeg 直接发 RTP（少一帧打包延迟，仅 UDP）")
    ap.add_argument("--no-rtp-direct", dest="rtp_direct", action="store_false",
                    help="关闭 ffmpeg 直发 RTP，回到 Python 打包")
    ap.add_argument("--pair-window", type=int, default=900,
                    help="开机后多少秒内允许免配对码自动配对（默认 900）")
    ap.add_argument("--qr-http", dest="qr_http", action="store_true", default=True,
                    help="启动连接信息页（二维码 + videolink:// 深链，默认开）")
    ap.add_argument("--no-qr-http", dest="qr_http", action="store_false",
                    help="关闭连接信息页")
    ap.add_argument("--qr-port", type=int, default=8080,
                    help="连接信息页端口（默认 8080）")
    ap.add_argument("--qr-bind", default="0.0.0.0",
                    help="连接信息页绑定地址（默认 0.0.0.0）")
    ap.add_argument("--qr-host", default="",
                    help="二维码里写的主机地址；默认自动取默认路由 IP")
    ap.add_argument("--print-qr", action="store_true",
                    help="打印配对二维码（终端 ANSI）后退出，方便从 SSH 里扫")
    ap.add_argument("--direct", action="store_true",
                    help="开直连热点（无 WiFi / 广播不通时用），默认开放网络")
    ap.add_argument("--direct-ssid", default="VideoLink-Pi",
                    help="直连热点 SSID（默认 VideoLink-Pi）")
    ap.add_argument("--direct-pass", default="",
                    help="直连热点密码；留空为开放网络")
    ap.add_argument("--live-bitrate", default="down", choices=["off", "down", "on"],
                    help="ABR 码率指令：off=不重启编码器，down=只接受降码率(默认)，on=都接受")
    ap.add_argument("--denoise", default="cdn_off",
                    choices=["off", "cdn_off", "cdn_fast", "cdn_hq", "auto"],
                    help="ISP 降噪；1080p 下 cdn_off 才能跑到 ~28fps（默认）")
    ap.add_argument("--cmd-socket", default="", help="遥控指令转发的 Unix 数据报套接字（PWM 用）")
    ap.add_argument("--cmd-hook", default="", help="遥控指令外挂脚本，JSON 从 stdin 进")
    ap.add_argument("--autostart", action="store_true", help="启动即推流到 --host")
    ap.add_argument("--host", default="")
    ap.add_argument("--print-pairing", action="store_true")
    ap.add_argument("--reset-pairing", action="store_true")
    ap.add_argument("--list-sources", action="store_true")
    ap.add_argument("-v", "--verbose", action="store_true")
    cfg = ap.parse_args(argv)

    if cfg.source == "auto" and PROFILE.get("source"):
        cfg.source = PROFILE["source"]

    logging.basicConfig(
        level=logging.DEBUG if cfg.verbose else logging.INFO,
        format="%(asctime)s %(levelname)s %(message)s",
        datefmt="%H:%M:%S",
    )

    if cfg.list_sources:
        print(detect_source())
        return 0

    if cfg.print_pairing or cfg.reset_pairing:
        store = PairingStore(Path(cfg.state_dir) / "pairing")
        if cfg.reset_pairing:
            store.reset()
        print(store.display)
        return 0

    if cfg.print_qr:
        if build_uri is None:
            print("videolink_qr.py missing (need it next to videolink_pi.py)")
            return 1
        store = PairingStore(Path(cfg.state_dir) / "pairing")
        direct = bool(cfg.direct)
        host = "10.42.0.1" if direct else (cfg.qr_host or local_ip())
        uri = build_uri(host, cfg.ctrl_port, store.token,
                        socket.gethostname(), cfg.mode,
                        cfg.direct_ssid if direct else "",
                        cfg.direct_pass if direct else "")
        print(uri)
        if qr_bytes is not None:
            data = qr_bytes(uri, "ANSIUTF8")
            if data:
                print(data.decode("utf-8", "replace"))
        return 0

    App(cfg).run()
    return 0


if __name__ == "__main__":
    sys.exit(main())
