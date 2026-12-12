#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
VideoLink 树莓派无头配网 + 配对。

树莓派没有屏幕/键盘时，用手机完成两件事：
  1. 把树莓派接上家里的 WiFi（选网络、输密码）；
  2. 看到/设置 8 位配对码，填进控制端 App。

做法是标准的「AP + captive portal」：
  * 没配好网时，树莓派用 wlan0 起一个开放热点 `VideoLink-Pi`（10.42.0.1）；
  * 手机连上热点，Android 会自动弹「登录到网络」，没有就手动开 http://10.42.0.1/；
  * 页面里选 WiFi、输密码（也可以直接选树莓派里已保存的网络）、确认配对码；
  * 树莓派切回客户端模式连上 WiFi，热点消失，手机自动回到原网络；
  * 连不上会在 60 秒后自己退回热点；15 分钟没人操作也会退回原网络。

依赖：NetworkManager（Raspberry Pi OS Bookworm 默认）+ dnsmasq（`ipv4.method shared` 用）。
"""

import argparse
import html
import json
import os
import random
import subprocess
import sys
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import parse_qs

STATE_DIR = Path("/var/lib/videolink-pi")
PAIRING_FILE = STATE_DIR / "pairing"
PROVISIONED = STATE_DIR / "provisioned"
ERROR_FILE = STATE_DIR / "setup-error"

AP_CON = "videolink-setup"
AP_SSID = "VideoLink-Pi"
AP_ADDR = "10.42.0.1"
IDLE_LIMIT = 900          # 15 分钟没提交就退回原来的连接
CONNECT_WAIT = 60         # 等新 WiFi 连上的最长时间

ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"


# --------------------------------------------------------------------------- #
# 基础工具
# --------------------------------------------------------------------------- #

def run(args, timeout=30):
    try:
        p = subprocess.run(args, capture_output=True, text=True, timeout=timeout)
        return p.returncode, (p.stdout or "") + (p.stderr or "")
    except (FileNotFoundError, subprocess.TimeoutExpired) as exc:
        return 127, str(exc)


def nm(*args, timeout=40):
    return run(["nmcli", *args], timeout=timeout)


def read_pairing() -> str:
    try:
        token = "".join(c for c in PAIRING_FILE.read_text().strip().upper() if c.isalnum())
    except OSError:
        token = ""
    if len(token) >= 8:
        return token[:8]
    token = "".join(random.SystemRandom().choice(ALPHABET) for _ in range(8))
    write_pairing(token)
    return token


def write_pairing(token: str) -> bool:
    token = "".join(c for c in token.upper() if c.isalnum())[:8]
    if len(token) < 8:
        return False
    STATE_DIR.mkdir(parents=True, exist_ok=True)
    PAIRING_FILE.write_text(token + "\n")
    os.chmod(PAIRING_FILE, 0o600)
    return True


def display(token: str) -> str:
    return "-".join(token[i:i + 4] for i in range(0, len(token), 4))


def active_wifi_connection() -> str:
    _, out = nm("-t", "-f", "NAME,TYPE", "con", "show", "--active")
    for line in out.splitlines():
        name, _, typ = line.rpartition(":")
        if typ == "802-11-wireless":
            return name
    return ""


def wlan_state() -> str:
    _, out = nm("-t", "-f", "DEVICE,STATE", "dev", "status")
    for line in out.splitlines():
        dev, _, state = line.partition(":")
        if dev == "wlan0":
            return state
    return ""


def scan_wifi():
    """[(ssid, signal, security)]，按信号从强到弱。"""
    nm("dev", "wifi", "rescan", timeout=15)
    time.sleep(2)
    _, out = nm("-t", "-f", "SSID,SIGNAL,SECURITY", "dev", "wifi", "list")
    seen = {}
    for line in out.splitlines():
        try:
            left, security = line.rsplit(":", 1)
            ssid, signal = left.rsplit(":", 1)
            signal = int(signal)
        except ValueError:
            continue
        ssid = ssid.replace("\\:", ":")
        if not ssid or ssid == "--":
            continue
        if ssid not in seen or signal > seen[ssid][0]:
            seen[ssid] = (signal, security)
    return sorted(((s, v[0], v[1]) for s, v in seen.items()), key=lambda x: -x[1])


def saved_wifi_names():
    _, out = nm("-t", "-f", "NAME,TYPE", "con", "show")
    names = []
    for line in out.splitlines():
        name, _, typ = line.rpartition(":")
        if typ == "802-11-wireless" and name not in names and not name.startswith("videolink-"):
            names.append(name)
    return names


# --------------------------------------------------------------------------- #
# 热点 / 切换
# --------------------------------------------------------------------------- #

def start_ap() -> bool:
    nm("con", "delete", AP_CON)
    rc, out = nm("con", "add", "type", "wifi", "ifname", "wlan0", "con-name", AP_CON,
                 "autoconnect", "no", "ssid", AP_SSID)
    if rc != 0:
        print(f"[ap] add failed: {out.strip()}", flush=True)
        return False
    nm("con", "modify", AP_CON,
       "802-11-wireless.mode", "ap",
       "802-11-wireless.band", "bg",
       "ipv4.method", "shared",
       "ipv4.addresses", f"{AP_ADDR}/24",
       "ipv6.method", "disabled")
    rc, out = nm("con", "up", AP_CON, timeout=60)
    if rc != 0:
        print(f"[ap] up failed: {out.strip()}", flush=True)
        return False
    print(f"[ap] {AP_SSID} up at {AP_ADDR}", flush=True)
    return True


def stop_ap():
    nm("con", "down", AP_CON, timeout=30)
    nm("con", "delete", AP_CON)


def our_con_name(ssid: str) -> str:
    return "videolink-" + ssid


def try_connect(ssid: str, psk: str, con_name: str):
    """返回 (是否成功, 我们新建的连接名)。

    新网络一律建成 `videolink-<ssid>`，**不动**用户已有的同名连接；
    失败时由调用方删掉这个临时连接并恢复原网络。
    """
    created = ""
    if con_name:
        target = con_name
        rc, out = nm("con", "up", "id", con_name, timeout=90)
    else:
        target = our_con_name(ssid)
        created = target
        nm("con", "delete", target)          # 只清理我们自己上次建的
        args = ["con", "add", "type", "wifi", "ifname", "wlan0", "con-name", target,
                "autoconnect", "yes", "ssid", ssid]
        args += (["wifi-sec.key-mgmt", "wpa-psk", "wifi-sec.psk", psk] if psk
                 else ["wifi-sec.key-mgmt", "none"])
        rc, out = nm(*args)
        if rc == 0:
            rc, out = nm("con", "up", "id", target, timeout=90)
    if rc != 0:
        print(f"[connect] {target} failed: {out.strip()}", flush=True)
        return False, created

    deadline = time.time() + CONNECT_WAIT
    while time.time() < deadline:
        if wlan_state() == "connected":
            # 注意：不能要求默认路由在 wlan0 上——插着网线时默认路由走 eth0，
            # 只要 wlan0 拿到地址、并且激活的正是我们指定的连接，就算成功。
            _, cur = nm("-t", "-f", "GENERAL.CONNECTION", "dev", "show", "wlan0")
            current = cur.strip().split(":", 1)[1] if ":" in cur else ""
            _, addr = run(["ip", "-4", "addr", "show", "wlan0"])   # 不能用 -br，简略格式里没有 "inet"
            if "inet " in addr and (con_name or current == target):
                print(f"[connect] {target} ok ({current})", flush=True)
                return True, created
        time.sleep(2)
    print(f"[connect] {target} timeout", flush=True)
    return False, created


# --------------------------------------------------------------------------- #
# 页面
# --------------------------------------------------------------------------- #

PAGE_HEAD = """<!DOCTYPE html>
<html lang="zh-CN"><head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1,viewport-fit=cover">
<title>VideoLink 配网</title>
<style>
 :root{color-scheme:dark}
 body{margin:0;padding:18px;background:#0f1115;color:#e8eaed;
      font:15px/1.55 -apple-system,BlinkMacSystemFont,"Segoe UI",Roboto,"Noto Sans SC",sans-serif}
 h1{font-size:19px;margin:0 0 4px}
 .sub{color:#9aa0a6;font-size:13px;margin-bottom:18px}
 .card{background:#171a21;border:1px solid #232833;border-radius:14px;padding:14px 16px;margin-bottom:14px}
 .code{font:600 30px/1.2 ui-monospace,Menlo,monospace;letter-spacing:4px;color:#7ee787;margin:6px 0}
 .hint{color:#9aa0a6;font-size:12.5px}
 label.net{display:flex;align-items:center;gap:10px;padding:11px 2px;border-bottom:1px solid #212631}
 label.net:last-child{border-bottom:0}
 label.net input{accent-color:#4f9cf9;width:18px;height:18px;flex:none}
 .ssid{flex:1;word-break:break-all}
 .sig{color:#9aa0a6;font-size:12px;white-space:nowrap}
 input[type=password],input[type=text]{width:100%;box-sizing:border-box;padding:11px 12px;border-radius:10px;
      border:1px solid #2b3140;background:#0f1218;color:#e8eaed;font-size:16px}
 button{width:100%;box-sizing:border-box;padding:13px;border-radius:11px;border:0;font-size:16px;font-weight:600;
      background:#4f9cf9;color:#07101f;margin-top:10px}
 .saved button{width:auto;padding:8px 14px;font-size:14px;margin:6px 6px 0 0;background:#242a36;color:#cfd6e2}
 .err{background:#3a1518;border-color:#6b2226;color:#ffb4ab;font-size:13.5px}
 .ok{background:#0f2a1c;border-color:#1f5b3a;color:#9be3b4;font-size:13.5px}
</style></head><body>
"""

PAGE_TAIL = """
<div class="card hint" style="border-style:dashed">
 连接成功后手机会自动回到原来的 WiFi（如果没回，手动切回去即可）。
 然后在控制端 App 的「设置 → 连接」里点「发现」（会自动填上树莓派 IP），再填配对码。
</div>
</body></html>
"""


def build_page(error: str = "", notice: str = "") -> str:
    token = read_pairing()
    rows = []
    for ssid, signal, security in scan_wifi()[:26]:
        lock = "🔒" if security and security != "--" else ""
        rows.append(
            '<label class="net">'
            f'<input type="radio" name="ssid" value="{html.escape(ssid)}">'
            f'<span class="ssid">{html.escape(ssid)} {lock}</span>'
            f'<span class="sig">{signal}</span></label>'
        )
    if not rows:
        rows.append('<div class="hint">没扫到网络，把手机拿近一点再刷新。</div>')

    saved = saved_wifi_names()
    saved_block = ""
    if saved:
        btns = "".join(
            f'<button form="saved" name="con" value="{html.escape(n)}">{html.escape(n)}</button>'
            for n in saved
        )
        saved_block = (
            '<div class="card"><div style="margin-bottom:2px">用树莓派里已保存的网络</div>'
            '<div class="hint">点一下直接连，不用再输密码</div>'
            f'<div class="saved">{btns}</div></div>'
        )

    err = f'<div class="card err">{html.escape(error)}</div>' if error else ""
    ok = f'<div class="card ok">{html.escape(notice)}</div>' if notice else ""

    return (
        PAGE_HEAD
        + '<h1>VideoLink 树莓派配网</h1><div class="sub">连上树莓派热点后，在这里选 WiFi</div>'
        + err + ok
        + '<div class="card"><div>配对码（填到控制端 App）</div>'
        + f'<div class="code">{display(token)}</div>'
        + '<div class="hint">下面可以改成你喜欢的 8 位字母数字</div></div>'
        + '<form method="post" action="/connect">'
        + '<div class="card"><div style="margin-bottom:4px">选择 WiFi</div>'
        + "".join(rows) + '</div>'
        + '<div class="card"><div style="margin-bottom:8px">WiFi 密码</div>'
        + '<input type="password" name="psk" autocomplete="current-password" placeholder="开放网络留空">'
        + '<div style="margin:12px 0 6px">配对码（可选，8 位）</div>'
        + f'<input type="text" name="code" value="{html.escape(token)}" maxlength="8" autocapitalize="characters">'
        + '<button type="submit">连接并保存</button></div></form>'
        + saved_block
        + '<form id="saved" method="post" action="/connect"></form>'
        + PAGE_TAIL
    )


class Handler(BaseHTTPRequestHandler):
    server_version = "VideoLinkSetup/1.0"

    def log_message(self, fmt, *args):
        print("[http] " + fmt % args, flush=True)

    def _send(self, code, body: bytes, ctype="text/html; charset=utf-8", extra=None):
        self.send_response(code)
        self.send_header("Content-Type", ctype)
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Cache-Control", "no-store")
        for k, v in (extra or {}).items():
            self.send_header(k, v)
        self.end_headers()
        self.wfile.write(body)

    def do_GET(self):
        path = self.path.split("?")[0]
        if path in ("/generate_204", "/gen_204", "/hotspot-detect.html",
                    "/ncsi.txt", "/connecttest.txt", "/library/test/success.html"):
            # 让 Android / iOS 认为「需要登录」，从而自动弹出配网页
            self._send(302, b"", extra={"Location": f"http://{AP_ADDR}/"})
            return
        if path in ("/status.json", "/status"):
            self._send(200, json.dumps({
                "pairing": display(read_pairing()),
                "provisioned": PROVISIONED.exists(),
                "wlan": wlan_state(),
                "error": ERROR_FILE.read_text().strip() if ERROR_FILE.exists() else "",
            }).encode(), "application/json")
            return
        if path in ("/networks.json", "/networks"):
            nets = [{"ssid": s, "signal": sig, "security": sec}
                    for s, sig, sec in scan_wifi()]
            self._send(200, json.dumps({"networks": nets}).encode(), "application/json")
            return
        if path in ("/saved.json", "/saved"):
            saved = []
            _, out = nm("-t", "-f", "NAME,TYPE", "con", "show")
            for line in out.splitlines():
                name, _, typ = line.rpartition(":")
                if typ == "802-11-wireless" and name and name != AP_CON:
                    ssid = ""
                    _, ssid_out = nm("-t", "-f", "802-11-wireless.ssid",
                                     "con", "show", name)
                    for sl in ssid_out.splitlines():
                        if ":" in sl:
                            ssid = sl.split(":", 1)[1].strip()
                            break
                    saved.append({"name": name, "ssid": ssid or name})
            self._send(200, json.dumps({"saved": saved}).encode(), "application/json")
            return
        if path != "/":
            self._send(302, b"", extra={"Location": f"http://{AP_ADDR}/"})
            return
        err = ERROR_FILE.read_text().strip() if ERROR_FILE.exists() else ""
        self._send(200, build_page(error=err).encode())

    def do_POST(self):
        length = int(self.headers.get("Content-Length") or 0)
        form = parse_qs(self.rfile.read(length).decode("utf-8", "replace"))

        if self.path.startswith("/revert"):
            threading.Thread(target=self.server.revert, daemon=True).start()
            self._send(200, build_page(notice="正在退回原来的网络…").encode())
            return

        ssid = (form.get("ssid") or [""])[0].strip()
        psk = (form.get("psk") or [""])[0]
        con_name = (form.get("con") or [""])[0].strip()
        code = (form.get("code") or [""])[0]

        if code:
            write_pairing(code)

        if not ssid and not con_name:
            self._send(200, build_page(error="先选一个 WiFi").encode())
            return
        if psk and not (8 <= len(psk) <= 63):
            self._send(200, build_page(error="WiFi 密码长度应为 8–63 位").encode())
            return

        name = con_name or ssid
        self._send(200, build_page(notice=f"正在连接「{name}」，最多 60 秒；成功后手机会自动跳回原网络。").encode())
        threading.Thread(target=self.server.provision, args=(ssid, psk, con_name),
                         daemon=True).start()


# --------------------------------------------------------------------------- #
# 主流程
# --------------------------------------------------------------------------- #

class Setup:
    def __init__(self, no_ap: bool):
        self.no_ap = no_ap
        self.previous = active_wifi_connection()
        self.done = threading.Event()
        self.lock = threading.Lock()

    def provision(self, ssid, psk, con_name):
        with self.lock:
            ok, created = try_connect(ssid, psk, con_name)
            if ok:
                STATE_DIR.mkdir(parents=True, exist_ok=True)
                PROVISIONED.write_text(time.strftime("%Y-%m-%d %H:%M:%S\n"))
                if ERROR_FILE.exists():
                    ERROR_FILE.unlink()
                # 配对码可能改过，让主服务重读
                run(["systemctl", "restart", "videolink-pi.service"], timeout=30)
                print("[setup] provisioned", flush=True)
                self.done.set()
                return
            # 回滚：删掉临时连接，把原来的网络恢复回来
            if created:
                nm("con", "delete", created)
            if self.previous:
                nm("con", "up", "id", self.previous, timeout=90)
            ERROR_FILE.write_text(f"连不上「{con_name or ssid}」：检查密码和信号后重试。")
            if not self.no_ap:
                start_ap()          # 退回热点，让手机能回来重试
                print("[setup] back to AP", flush=True)

    def revert(self):
        with self.lock:
            if self.previous:
                print(f"[setup] revert to {self.previous}", flush=True)
                nm("con", "up", "id", self.previous, timeout=90)
            self.done.set()

    def serve(self, port: int):
        srv = ThreadingHTTPServer(("0.0.0.0", port), Handler)
        srv.provision = self.provision
        srv.revert = self.revert
        threading.Thread(target=srv.serve_forever, daemon=True).start()

        if not self.no_ap:
            if not start_ap():
                print("[setup] AP failed, keep current network", flush=True)
                return 1
        print(f"[setup] portal on http://{AP_ADDR}/ (port {port})", flush=True)

        started = time.time()
        while not self.done.wait(1.0):
            if not self.no_ap and time.time() - started > IDLE_LIMIT:
                print("[setup] idle timeout, reverting", flush=True)
                self.revert()
                break

        srv.shutdown()
        if not self.no_ap:
            stop_ap()
        return 0


def main(argv=None):
    ap = argparse.ArgumentParser(description="VideoLink 树莓派无头配网")
    ap.add_argument("--force", action="store_true", help="已有配置也强制进配网模式")
    ap.add_argument("--no-ap", action="store_true", help="只起网页，不动无线网卡（调试用）")
    ap.add_argument("--port", type=int, default=80)
    args = ap.parse_args(argv)

    if PROVISIONED.exists() and not args.force and not args.no_ap:
        # 已配过网：先给它 45 秒自动连上；连不上就进配网模式，避免换环境后失联变砖
        for _ in range(45):
            if wlan_state() == "connected":
                print("[setup] already provisioned and connected", flush=True)
                return 0
            time.sleep(1)
        print("[setup] provisioned but offline, entering setup mode", flush=True)

    print(f"[setup] previous connection: {active_wifi_connection() or '-'}", flush=True)
    return Setup(args.no_ap).serve(args.port)


if __name__ == "__main__":
    sys.exit(main())
