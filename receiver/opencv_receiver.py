#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
低延迟接收端：把 VideoLink 的 RTP/H.264 流解成 OpenCV 帧。

用法:
    python opencv_receiver.py [sdp路径]

依赖（二选一）:
    pip install av opencv-python     # 推荐：PyAV，参数可控、延迟低
    pip install opencv-python        # 备用：OpenCV 内置 FFmpeg
"""
import os
import sys
import time


def run_pyav(path: str) -> None:
    import av
    import cv2

    options = {
        "fflags": "nobuffer+discardcorrupt",
        "flags": "low_delay",
        "probesize": "32",
        "analyzeduration": "0",
        "max_delay": "0",
    }
    container = av.open(path, options=options)
    stream = container.streams.video[0]
    stream.thread_type = "AUTO"

    start = time.time()
    count = 0
    for frame in container.decode(stream):
        img = frame.to_ndarray(format="bgr24")
        count += 1
        fps = count / max(time.time() - start, 1e-6)
        cv2.putText(
            img,
            f"{img.shape[1]}x{img.shape[0]}  {fps:5.1f} fps",
            (12, 32),
            cv2.FONT_HERSHEY_SIMPLEX,
            0.8,
            (0, 255, 0),
            2,
        )
        cv2.imshow("VideoLink", img)
        if cv2.waitKey(1) & 0xFF == 27:  # ESC
            break
    cv2.destroyAllWindows()


def run_cv2(path: str) -> None:
    import cv2

    os.environ.setdefault(
        "OPENCV_FFMPEG_CAPTURE_OPTIONS",
        "fflags;nobuffer|flags;low_delay|probesize;32|analyzeduration;0",
    )
    cap = cv2.VideoCapture(path, cv2.CAP_FFMPEG)
    if not cap.isOpened():
        raise SystemExit("无法打开流，检查 SDP/端口/防火墙")

    start = time.time()
    count = 0
    while True:
        ok, img = cap.read()
        if not ok:
            print("流中断")
            break
        count += 1
        fps = count / max(time.time() - start, 1e-6)
        cv2.putText(
            img,
            f"{img.shape[1]}x{img.shape[0]}  {fps:5.1f} fps",
            (12, 32),
            cv2.FONT_HERSHEY_SIMPLEX,
            0.8,
            (0, 255, 0),
            2,
        )
        cv2.imshow("VideoLink", img)
        if cv2.waitKey(1) & 0xFF == 27:
            break
    cap.release()
    cv2.destroyAllWindows()


def main() -> None:
    base = os.path.dirname(os.path.abspath(__file__))
    path = sys.argv[1] if len(sys.argv) > 1 else os.path.join(base, "videolink.sdp")
    if not os.path.exists(path):
        raise SystemExit(f"找不到 SDP 文件: {path}")
    try:
        run_pyav(path)
    except ImportError:
        run_cv2(path)


if __name__ == "__main__":
    main()
