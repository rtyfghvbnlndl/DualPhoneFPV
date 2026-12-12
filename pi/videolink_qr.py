"""无屏幕设备的连接信息页：二维码 + videolink:// 深链 + 直连热点。

开发板没有屏幕，配对码/二维码没法直接显示。这里用三种方式补上：

1. 同 WiFi：控制端自动广播发现，首次连接自动 pair，不需要看配对码；
2. 板子上的 HTTP 页：浏览器打开 http://<板子IP>:8080/ 就能看到二维码，
   也可以直接点页面上的「连接」深链（控制端 App 注册了 videolink://）；
3. 没有 WiFi：板子开一个直连热点（默认开放网络 VideoLink-Pi），
   二维码里带 ssid/host/token，控制端加入热点后即可连接。

二维码内容格式与 QrPayload.java 一致：
  videolink://connect?host=...&port=5001&token=...&name=...&mode=...
直连时额外带 ssid/pass。
"""
from __future__ import annotations

import html
import json
import logging
import os
import shutil
import socket
import subprocess
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import parse_qs, quote, urlparse

LOG = logging.getLogger("videolink.qr")


def local_ip() -> str:
    """默认路由的源地址；没有默认路由时退回主机名解析。"""
    try:
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        try:
            s.connect(("8.8.8.8", 80))
            return s.getsockname()[0]
        finally:
            s.close()
    except OSError:
        pass
    try:
        return socket.gethostbyname(socket.gethostname())
    except OSError:
        return "127.0.0.1"


def build_uri(host: str, port: int, token: str, name: str, mode: str,
              ssid: str = "", password: str = "") -> str:
    parts = [
        "videolink://connect?",
        "host=" + quote(host or ""),
        "&port=" + str(port),
        "&token=" + quote(token or ""),
        "&name=" + quote(name or ""),
        "&mode=" + quote(mode or ""),
    ]
    if ssid:
        parts.append("&ssid=" + quote(ssid))
        parts.append("&pass=" + quote(password or ""))
    return "".join(parts)


def qr_bytes(uri: str, fmt: str = "PNG") -> bytes | None:
    """调用 qrencode 生成二维码；没装 qrencode 时返回 None。"""
    exe = shutil.which("qrencode")
    if not exe:
        return None
    try:
        out = subprocess.run(
            [exe, "-t", fmt, "-o", "-", "-s", "8", "-m", "2", uri],
            stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, timeout=10,
        )
        if out.returncode == 0 and out.stdout:
            return out.stdout
    except (OSError, subprocess.TimeoutExpired) as exc:
        LOG.warning("qrencode failed: %s", exc)
    return None


class QrServer(threading.Thread):
    """HTTP 连接信息页。daemon 线程，随主进程退出。"""

    def __init__(self, token: str, name: str, mode: str, port: int = 5001,
                 http_port: int = 8080, bind: str = "0.0.0.0",
                 host_provider=local_ip, allow_provider=None,
                 direct_ssid: str = "", direct_pass: str = "",
                 direct: bool = False):
        super().__init__(name="videolink-qr", daemon=True)
        self.token = token
        self.name = name
        self.mode = mode
        self.port = port
        self.http_port = http_port
        self.bind = bind
        self.host_provider = host_provider
        self.allow_provider = allow_provider
        self.direct_ssid = direct_ssid
        self.direct_pass = direct_pass
        self.direct = direct
        self.httpd = None
        self._stop = threading.Event()

    def uri(self, direct: bool | None = None) -> str:
        if direct is None:
            direct = self.direct
        host = "10.42.0.1" if direct else self.host_provider()
        return build_uri(host, self.port, self.token, self.name, self.mode,
                         self.direct_ssid if direct else "",
                         self.direct_pass if direct else "")

    def allowed(self, ip: str) -> bool:
        if ip.startswith("127.") or ip.startswith("10.42.0."):
            return True
        if self.allow_provider is None:
            return True
        try:
            return bool(self.allow_provider(ip))
        except Exception:
            return False

    def run(self):
        server = self

        class Handler(BaseHTTPRequestHandler):
            protocol_version = "HTTP/1.0"

            def log_message(self, fmt, *args):
                LOG.debug("qr http: " + fmt, *args)

            def _send(self, code: int, body: bytes, ctype: str):
                self.send_response(code)
                self.send_header("Content-Type", ctype)
                self.send_header("Content-Length", str(len(body)))
                self.send_header("Cache-Control", "no-store")
                self.end_headers()
                try:
                    self.wfile.write(body)
                except OSError:
                    pass

            def _text(self, code: int, text: str):
                self._send(code, text.encode("utf-8"), "text/plain; charset=utf-8")

            def do_GET(self):
                ip = self.client_address[0]
                parsed = urlparse(self.path)
                path = parsed.path
                query = parse_qs(parsed.query)
                direct = query.get("direct", ["0"])[0] in ("1", "true", "yes")

                if path == "/health":
                    self._text(200, "ok")
                    return
                if not server.allowed(ip):
                    if path in ("/qr.png", "/qr.svg", "/info.json"):
                        self._text(403, "forbidden")
                    else:
                        self._send(403, server.page_locked().encode("utf-8"),
                                   "text/html; charset=utf-8")
                    return
                if path == "/qr.png":
                    data = qr_bytes(server.uri(direct), "PNG")
                    if data is None:
                        self._text(503, "qrencode not installed")
                    else:
                        self._send(200, data, "image/png")
                    return
                if path == "/qr.svg":
                    data = qr_bytes(server.uri(direct), "SVG")
                    if data is None:
                        self._text(503, "qrencode not installed")
                    else:
                        self._send(200, data, "image/svg+xml")
                    return
                if path == "/info.json":
                    body = {
                        "name": server.name,
                        "mode": server.mode,
                        "host": "10.42.0.1" if direct else server.host_provider(),
                        "port": server.port,
                        "uri": server.uri(direct),
                        "direct": direct,
                        "ssid": server.direct_ssid if direct else "",
                    }
                    self._send(200, json.dumps(body, ensure_ascii=False).encode(),
                               "application/json; charset=utf-8")
                    return
                if path in ("/", "/index.html"):
                    self._send(200, server.page(ip).encode("utf-8"),
                               "text/html; charset=utf-8")
                    return
                self._text(404, "not found")

        try:
            self.httpd = ThreadingHTTPServer((self.bind, self.http_port), Handler)
            self.httpd.daemon_threads = True
            LOG.info("QR page: http://%s:%d/  (uri=%s)",
                     self.host_provider(), self.http_port, self.uri())
            self.httpd.serve_forever(poll_interval=0.5)
        except OSError as exc:
            LOG.warning("QR page disabled: %s", exc)
        finally:
            if self.httpd:
                try:
                    self.httpd.server_close()
                except OSError:
                    pass

    def stop(self):
        self._stop.set()
        if self.httpd:
            try:
                self.httpd.shutdown()
            except Exception:
                pass

    # -- 页面 -------------------------------------------------------------- #

    def page_locked(self) -> str:
        return _HTML_LOCKED.format(name=html.escape(self.name))

    def page(self, ip: str) -> str:
        uri = self.uri(False)
        direct_uri = self.uri(True)
        qr = '<img class="qr" src="/qr.png" alt="QR">'
        direct_block = ""
        if self.direct_ssid:
            direct_block = f"""
      <div class="card">
        <div class="h2">没有 WiFi / 广播不通？</div>
        <p>板子会开一个直连热点。控制端扫描下面的二维码，按提示加入热点即可。</p>
        <div class="row">
          <div>{qr.replace('/qr.png', '/qr.png?direct=1')}</div>
          <div class="meta">
            <div><b>热点</b> {html.escape(self.direct_ssid)}</div>
            <div><b>密码</b> {html.escape(self.direct_pass) if self.direct_pass else '（开放网络）'}</div>
            <div><b>地址</b> 10.42.0.1:{self.port}</div>
            <div class="uri">{html.escape(direct_uri)}</div>
            <a class="btn" href="{html.escape(direct_uri)}">直接连接</a>
          </div>
        </div>
      </div>"""
        return _HTML_PAGE.format(
            name=html.escape(self.name),
            mode=html.escape(self.mode),
            ip=html.escape(ip),
            host=html.escape(self.host_provider()),
            port=self.port,
            token=html.escape(self.token),
            pretty_token=html.escape("-".join(
                [self.token[i:i + 4] for i in range(0, len(self.token), 4)])),
            uri=html.escape(uri),
            qr=qr,
            direct_block=direct_block,
        )


_HTML_PAGE = """<!doctype html>
<html lang="zh-CN"><head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<title>VideoLink · {name}</title>
<style>
:root{{color-scheme:dark}}
*{{box-sizing:border-box}}
body{{margin:0;background:#0b0d12;color:#e8eaed;font:15px/1.5 -apple-system,BlinkMacSystemFont,"Segoe UI",Roboto,sans-serif}}
.wrap{{max-width:760px;margin:0 auto;padding:22px 16px 48px}}
h1{{font-size:22px;margin:0 0 4px}}
.sub{{color:#9aa0a6;font-size:13px;margin-bottom:18px}}
.card{{background:#141821;border:1px solid #232a36;border-radius:16px;padding:16px;margin:12px 0}}
.h2{{font-size:15px;font-weight:600;color:#8ab4f8;margin-bottom:8px}}
.row{{display:flex;gap:16px;align-items:flex-start;flex-wrap:wrap}}
.qr{{width:220px;height:220px;background:#fff;border-radius:12px;padding:8px;image-rendering:pixelated}}
.meta{{flex:1;min-width:220px}}
.meta div{{margin:3px 0}}
.uri{{font:12px/1.4 ui-monospace,Menlo,Consolas,monospace;color:#9aa0a6;word-break:break-all;margin:8px 0}}
.btn{{display:inline-block;background:#2f6fed;color:#fff;text-decoration:none;padding:10px 16px;border-radius:10px;font-weight:600;margin-top:6px}}
.btn.sec{{background:#232a36}}
.code{{font:600 26px/1.2 ui-monospace,Menlo,Consolas,monospace;letter-spacing:3px;color:#30d158;margin:6px 0 2px}}
.note{{color:#9aa0a6;font-size:12px}}
a{{color:#8ab4f8}}
</style></head><body><div class="wrap">
<h1>VideoLink · {name}</h1>
<div class="sub">模式 {mode} · 控制端口 {port}</div>

<div class="card">
  <div class="h2">同 WiFi 连接</div>
  <div class="row">
    <div>{qr}</div>
    <div class="meta">
      <div><b>地址</b> {host}:{port}</div>
      <div><b>配对码</b></div>
      <div class="code">{pretty_token}</div>
      <div class="uri">{uri}</div>
      <a class="btn" href="{uri}">直接连接</a>
      <div class="note">控制端也可以点「发现」自动找到本机；首次连接会自动配对，不需要输入配对码。</div>
    </div>
  </div>
</div>

{direct_block}

<div class="card">
  <div class="h2">说明</div>
  <div class="note">
    此页面包含配对码，仅在设备附近使用。已配对后，只有已配对的控制端 IP 能打开二维码。
    如果路由器开启了 AP 隔离，同 WiFi 的广播和单播都可能不通，请使用上面的直连热点。
  </div>
</div>
</div></body></html>"""

_HTML_LOCKED = """<!doctype html><html lang="zh-CN"><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<title>VideoLink</title><style>
body{{margin:0;background:#0b0d12;color:#e8eaed;font:15px/1.6 -apple-system,BlinkMacSystemFont,"Segoe UI",Roboto,sans-serif}}
.wrap{{max-width:560px;margin:0 auto;padding:40px 20px}}
.card{{background:#141821;border:1px solid #232a36;border-radius:16px;padding:20px}}
h1{{font-size:20px;margin:0 0 8px}}p{{color:#9aa0a6}}
</style></head><body><div class="wrap"><div class="card">
<h1>VideoLink · {name}</h1>
<p>这台设备已经配对。为保护配对码，只有已配对的控制端才能查看二维码。</p>
<p>首次配对：重启板子后在 15 分钟窗口内用控制端自动发现；或在板子旁边连接直连热点。</p>
</div></div></body></html>"""


class DirectAp:
    """用 NetworkManager 开一个直连热点（默认开放网络）。"""

    CON_NAME = "videolink-direct"

    def __init__(self, ssid: str = "VideoLink-Pi", password: str = "",
                 ifname: str = "wlan0", timeout: int = 20):
        self.ssid = ssid
        self.password = password
        self.ifname = ifname
        self.timeout = timeout
        self.previous = ""
        self.started = False

    def _nmcli(self, *args: str) -> subprocess.CompletedProcess:
        return subprocess.run(["nmcli", *args], stdout=subprocess.PIPE,
                              stderr=subprocess.PIPE, text=True, timeout=30)

    def _active(self) -> str:
        try:
            out = self._nmcli("-t", "-f", "NAME,DEVICE", "connection", "show", "--active")
            for line in out.stdout.splitlines():
                name, _, dev = line.partition(":")
                if dev == self.ifname and name != self.CON_NAME:
                    return name
        except (OSError, subprocess.TimeoutExpired):
            pass
        return ""

    def start(self) -> bool:
        if not shutil.which("nmcli"):
            LOG.warning("direct AP: nmcli not found")
            return False
        self.previous = self._active()
        try:
            self._nmcli("connection", "delete", self.CON_NAME)
        except (OSError, subprocess.TimeoutExpired):
            pass
        try:
            r = self._nmcli("connection", "add", "type", "wifi",
                            "ifname", self.ifname, "con-name", self.CON_NAME,
                            "autoconnect", "no", "ssid", self.ssid)
            if r.returncode != 0:
                LOG.warning("direct AP add failed: %s", r.stderr.strip())
                return False
            self._nmcli("connection", "modify", self.CON_NAME,
                        "802-11-wireless.mode", "ap",
                        "802-11-wireless.band", "bg",
                        "ipv4.method", "shared")
            if self.password:
                self._nmcli("connection", "modify", self.CON_NAME,
                            "wifi-sec.key-mgmt", "wpa-psk",
                            "wifi-sec.psk", self.password)
            r = self._nmcli("connection", "up", self.CON_NAME)
            if r.returncode != 0:
                LOG.warning("direct AP up failed: %s", r.stderr.strip())
                return False
            deadline = time.time() + self.timeout
            while time.time() < deadline:
                if self._has_ip():
                    self.started = True
                    LOG.info("direct AP up: ssid=%s ip=10.42.0.1", self.ssid)
                    return True
                time.sleep(0.5)
            LOG.warning("direct AP started but 10.42.0.1 not ready")
        except (OSError, subprocess.TimeoutExpired) as exc:
            LOG.warning("direct AP failed: %s", exc)
        return False

    def _has_ip(self) -> bool:
        try:
            out = subprocess.run(["ip", "-4", "addr", "show", self.ifname],
                                 stdout=subprocess.PIPE, text=True, timeout=5)
            return "10.42.0.1" in out.stdout
        except (OSError, subprocess.TimeoutExpired):
            return False

    def stop(self):
        if not self.started:
            return
        try:
            self._nmcli("connection", "down", self.CON_NAME)
        except (OSError, subprocess.TimeoutExpired):
            pass
        if self.previous:
            try:
                self._nmcli("connection", "up", self.previous)
                LOG.info("direct AP stopped, restored %s", self.previous)
            except (OSError, subprocess.TimeoutExpired) as exc:
                LOG.warning("restore %s failed: %s", self.previous, exc)
        self.started = False
