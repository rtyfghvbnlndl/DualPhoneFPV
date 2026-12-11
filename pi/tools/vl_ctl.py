#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
VideoLink 被控端调试客户端：带 HMAC 签名地发控制命令。

  python3 vl_ctl.py discover                      # 广播发现
  python3 vl_ctl.py -H 192.168.1.50 status
  python3 vl_ctl.py -H 192.168.1.50 -t ABCD-EFGH start --quality 720p
  python3 vl_ctl.py -H 192.168.1.50 -t ABCD-EFGH car 0.3 -0.2
  python3 vl_ctl.py -H 192.168.1.50 -t ABCD-EFGH stop
"""
import argparse
import hashlib
import hmac
import json
import socket
import sys
import time


def envelope(payload: dict, token: str) -> bytes:
    payload.setdefault("seq", int(time.time() * 1000))
    payload.setdefault("ts", int(time.time() * 1000))
    body = json.dumps(payload, separators=(",", ":"))
    if not token:
        return body.encode()
    sig = hmac.new(token.encode(), body.encode(), hashlib.sha256).hexdigest()
    return json.dumps({"p": body, "sig": sig}, separators=(",", ":")).encode()


def send(host: str, port: int, packet: bytes, wait: bool = True):
    s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    s.setsockopt(socket.SOL_SOCKET, socket.SO_BROADCAST, 1)
    s.settimeout(2.0)
    s.sendto(packet, (host, port))
    if not wait:
        return None
    try:
        data, addr = s.recvfrom(4096)
        return addr[0], json.loads(data.decode())
    except socket.timeout:
        return None
    finally:
        s.close()


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("cmd")
    ap.add_argument("args", nargs="*")
    ap.add_argument("-H", "--host", default="255.255.255.255")
    ap.add_argument("-p", "--port", type=int, default=5001)
    ap.add_argument("-t", "--token", default="", help="8 位配对码，可带横线")
    ap.add_argument("--codec", default="", choices=["", "h264", "jpeg"],
                    help="start 时指定编码：h264 / jpeg（直出）")
    ap.add_argument("--no-wait", action="store_true")
    a = ap.parse_args()

    token = "".join(c for c in a.token.upper() if c.isalnum())
    payload = {"cmd": a.cmd}

    if a.cmd == "start":
        payload.update({"host": a.args[0] if a.args else "", "port": 5000})
        if a.codec:
            payload["codec"] = a.codec
    elif a.cmd == "quality":
        payload["quality"] = a.args[0] if a.args else "720p"
    elif a.cmd == "bitrate":
        payload.update({"bps": int(a.args[0]), "force": True})
    elif a.cmd in ("arm", "torch"):
        payload["on"] = (a.args[0].lower() in ("1", "on", "true")) if a.args else True
    elif a.cmd == "car" and len(a.args) >= 2:
        payload.update({"t": float(a.args[0]), "s": float(a.args[1])})
    elif a.cmd == "ctrl" and len(a.args) >= 4:
        payload.update({"x": float(a.args[0]), "y": float(a.args[1]),
                        "r": float(a.args[2]), "z": float(a.args[3])})

    pkt = envelope(payload, token)
    res = send(a.host, a.port, pkt, wait=not a.no_wait)
    if res is None:
        print("no reply")
        return 1
    host, obj = res
    print(f"<- {host}: {json.dumps(obj, ensure_ascii=False, indent=2)}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
