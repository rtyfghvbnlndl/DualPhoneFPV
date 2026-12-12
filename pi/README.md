# VideoLink 树莓派被控端（pi/）

把树莓派做成 [DualPhoneFPV](https://github.com/rtyfghvbnlndl/DualPhoneFPV) 里「被控端」
（手机端 App 的角色）的替代品：树莓派负责采集 + H.264 编码 + RTP 推流，Android 控制端
App 照常观看、遥控、看遥测。协议与手机端逐字节兼容，控制端**不需要改任何代码**。

```
树莓派 (CSI 摄像头 / USB HDMI 采集卡)
   ├─ UDP 5000  RTP/H.264  ───────────────▶  Android 控制端
   ├─ UDP 5001  控制命令 + HMAC 配对  ◀────
   └─ UDP 5002  遥测 1Hz            ─────▶
```

## 协议对照（与手机端源码一致）

| 项目 | 实现 |
|---|---|
| 视频 | RFC 6184 RTP，PT=96，单 NAL + FU-A，payload 1200 B，1 秒 GOP，IDR 前带 SPS/PPS |
| 控制 | `<json>` 或 `{"p":"<json>","sig":"HMAC-SHA256(配对码, p)"}`，配对码 8 位（去掉 I/O/1/0） |
| 去重 | 按来源 IP 记 `seq`，10 分钟内旧包回 `{"error":"replay"}` |
| 封禁 | 签名错误 5 次封禁该 IP 60 秒，期间不回复 |
| 未配对 | 只回 `{"ok":true,"pairing":true}`，不泄露状态 |
| 命令 | `discover / pair / status / start / stop / quality / bitrate / torch / arm / ctrl / car / ai / aiptt / aistop` |
| 遥测 | `{"type":"tele","w","h","fps","kbps","camEnc","bat","chg","temp","rssi","link","fc","ai"}`，1 Hz |

## 安装

```bash
# 树莓派上（Raspberry Pi OS Bookworm，需要 rpicam-vid 或 ffmpeg）
cd pi/
./install.sh                       # 装到 /opt/videolink-pi 并 enable systemd
# 如果之前在用 ustreamer / mjpg-streamer：
VIDELINK_STOP_USTREAMER=1 ./install.sh
```

装完会打印配对码：

```bash
sudo cat /var/lib/videolink-pi/pairing     # 例如 ABCD3EFG -> 控制端填 ABCD-3EFG
```

服务：

| 服务 | 作用 |
|---|---|
| `videolink-pi` | 主服务：RTP 推流 + 控制 + 遥测 |
| `videolink-pi-setup` | 无头配网（只在没配好网时启动） |
| `videolink-pi-pwm` | 电调/舵机 PWM 输出（需要 pigpiod） |

```bash
sudo systemctl status videolink-pi
sudo journalctl -u videolink-pi -f
```

> 摄像头同一时间只能被一个进程占用。仓库原来的 `run.service`（`~/Documents/run.sh`，
> 拉起两个 ustreamer）会和本服务抢 `/dev/video0`，安装时请一并停掉：
> `sudo systemctl disable --now run.service`

### Orange Pi Zero Plus2（H5 + OV5640，`--profile orangepi`）

```bash
cd pi/
./install-opi.sh        # 装依赖 + /opt/videolink-pi + videolink-opi.service
```

装完直接以**无人机模式**注册（`--mode drone`），服务名是 `videolink-opi`：

```bash
sudo systemctl status videolink-opi
sudo journalctl -u videolink-opi -f
```

这个板子的限制（都已在 profile 里处理）：

| 项目 | 说明 |
|---|---|
| 编码 | H5 **没有硬件 H.264 编码器**，用 libx264 ultrafast 软编（4×A53 @1GHz） |
| 480p（640x480） | 实测 30fps 采集、**约 28–30fps 编码**，1.5Mbps，CPU 约 1.3 核 |
| 传输 | 默认 `--rtp-direct`：ffmpeg 直接发 RTP，比 Python 打包少一帧缓冲（约 33ms） |
| 720p（1280x720） | 只有 **约 12fps**，所以档位帧率写 12；要清晰度不要流畅度时选它 |
| 360p/540p/1080p | sensor 没有这些模式（854x480、960x540 会 EINVAL），profile 里已去掉 |
| sensor 格式 | 启动前必须用 `media-ctl` 把 OV5640 设成 `UYVY8_2X8/WxH`，否则 STREAMON 报 Broken pipe |

> 想换回树莓派那套档位，用 `--profile default` 启动即可。


## 无头配网（树莓派没有屏幕键盘）

首次烧好系统、还没配网时，树莓派会自动开一个开放热点 `VideoLink-Pi`（10.42.0.1）：

1. 手机连上 `VideoLink-Pi`，Android 会弹「登录到网络」，没有就手动开 `http://10.42.0.1/`；
2. 页面里选 WiFi、输密码（也可以直接点树莓派里已保存的网络）；页面上有 8 位配对码，可改；
3. 点「连接并保存」，树莓派切回客户端模式连上 WiFi，热点消失，手机自动回原网络；
4. 控制端 App 里点「发现」自动填 IP，再填配对码即可。

细节：

- 提交后 60 秒连不上会自动退回热点，页面显示失败原因，可重试；
- 15 分钟没操作会退回原来的网络；
- 新网络一律建成 `videolink-<ssid>` 连接，**不会删改**你已有的同名连接；失败会删除临时连接并恢复原网络；
- 已配过网但开机 45 秒还连不上（换了环境/改了密码），会自动进配网模式，不会失联变砖；
- 配好后写 `/var/lib/videolink-pi/provisioned`，想重新配网：
  `sudo rm -f /var/lib/videolink-pi/provisioned && sudo systemctl restart videolink-pi-setup`。

## 自动配对（控制端 App 1.2+）

控制端支持「打开 App 就自动发现 + 自动配对 + 连接」，不用手输配对码：

1. App 启动时如果还没有地址，会广播 `{"cmd":"discover"}`；
2. 被控端回 `{"ok":true,"pairing":true,"auto_pair":true}`；
3. App 发 `{"cmd":"pair"}`，被控端在允许的情况下把 8 位配对码回给它；
4. App 保存配对码并直接开始推流。

被控端什么时候允许 `pair`：

| 情况 | 允许 |
|---|---|
| 还没被任何控制端配对过（没有 `/var/lib/videolink-pi/paired`） | 是 |
| 来自配网热点 `10.42.0.x`（人就在设备旁边） | 是 |
| 同一台控制端（IP 相同，重装 App 也算） | 是 |
| 已配对其他设备，且超过开机窗口 | 否，回 `pair closed` |

开机窗口用 `--pair-window` 调（默认 900 秒）。换一台新手机接管时，重启一次树莓派，在窗口内配对即可；或者删掉 `paired` 文件：

```bash
sudo rm -f /var/lib/videolink-pi/paired
```

> 安全提示：没被认领的设备对同网段是开放配对的（无头设备只能这样）；配好之后只认那台控制端。

## 无屏幕连接：自动发现 / 二维码 / 直连热点

开发板没有屏幕，配对码不能靠“看一眼设备”获得。现在的做法是三条路，按现场条件选：

### 1. 同 WiFi 自动发现（首选，不需要配对码）

控制端打开 App（或点「发现 → 同 WiFi 自动发现」）后会：

1. 向 `255.255.255.255` 和每个网卡的**定向广播地址**发 `{"cmd":"discover"}`；
2. 同时向“上次连过的地址”发一份**单播**，路由器禁广播/AP 隔离时仍有机会；
3. 1.6 秒内收集多台设备的回复；只有一台直接连，多台弹选择框；
4. 没找到就每 3 秒重试（自动 1 分钟，手动 15 秒）。

首次连接时控制端没有令牌，`connect()` 会自动发 `{"cmd":"pair"}`；被控端在
“还没被认领”或“开机窗口内”会直接回配对码，控制端保存后开始推流。
**整个过程不需要屏幕，也不需要手输配对码。**

被控端什么时候允许 `pair`：

| 情况 | 允许 |
|---|---|
| 还没被任何控制端配对过（没有 `/var/lib/videolink-pi/paired`） | 是 |
| 来自配网/直连热点 `10.42.0.x`（人就在设备旁边） | 是 |
| 同一台控制端（IP 相同，重装 App 也算） | 是 |
| 已配对其他设备，且超过开机窗口 | 否，回 `pair closed` |

开机窗口用 `--pair-window` 调（默认 900 秒）。换一台新手机接管时，重启一次板子，
在窗口内配对即可；或者删掉 `paired` 文件：

```bash
sudo rm -f /var/lib/videolink-pi/paired
```

> 安全提示：没被认领的设备对同网段是开放配对的（无头设备只能这样）；配好之后只认那台控制端。

### 2. 二维码 / 深链（广播不通、换网、手动配对）

二维码内容就是一条 URI（控制端 App 注册了 `videolink://` 深链）：

```
videolink://connect?host=192.168.10.105&port=5001&token=LPZ2CXW4&name=orangepi&mode=drone
```

`host` 可以省略：这时只保存配对码，让 App 自己广播发现主机，适合贴在板子上的
“只含配对码”贴纸。直连模式会额外带 `ssid`/`pass`。

板子上的 HTTP 页就是它的“屏幕”：

```bash
# 默认开启；浏览器打开 http://<板子IP>:8080/
# 页面里有二维码、配对码、同 WiFi 地址，以及一个「直接连接」深链
python3 videolink_pi.py --profile orangepi --mode drone
```

页面访问控制：

- `127.0.0.1`、`10.42.0.x`（热点客户端）永远可看；
- 配对窗口内（`--pair-window`）可看；
- 已配对后，只有 `paired` 文件里记录的控制器 IP 可看，其他 IP 只看到“已配对”提示。

如果不想开 HTTP，或者只想在 SSH 终端里扫，直接打印 ANSI 二维码：

```bash
sudo python3 /opt/videolink-pi/videolink_pi.py --print-qr
# 输出 URI + 终端二维码，手机对着 SSH 窗口扫即可
```

也可以把它做成贴纸（开机时生成一次）：

```bash
sudo python3 /opt/videolink-pi/videolink_pi.py --print-qr > /tmp/pairing.txt
# 或用 qrencode 生成 PNG/SVG 后打印
qrencode -t PNG -o pairing-qr.png "videolink://connect?token=LPZ2CXW4&name=orangepi&mode=drone"
```

### 3. 直连热点（没有 WiFi / AP 隔离 / 广播完全不通）

板子自己开一个热点，控制端连上后直接访问 `10.42.0.1`：

```bash
python3 videolink_pi.py --profile orangepi --mode drone --direct
# 默认 SSID=VideoLink-Pi，开放网络；需要密码用 --direct-pass
```

启动后：

- 板子用 NetworkManager 建 `videolink-direct` 连接（`802-11-wireless.mode ap` +
  `ipv4.method shared`），地址固定 `10.42.0.1`；
- 二维码/深链里带 `host=10.42.0.1&ssid=VideoLink-Pi&pass=...`；
- 控制端扫二维码后按提示加入热点，再点「已加入，连接」；
- 服务退出时会尝试恢复原来的 WiFi 连接（`nmcli connection up <原连接>`）。

没有 WiFi 时，也可以先让板子进配网热点 `VideoLink-Pi`（见上一节），
再在手机浏览器打开 `http://10.42.0.1:8080/` 点深链。

### 控制端 App 引导（推荐，MIX 2S / Android 9 实测）

控制端「发现 → 被控端换 WiFi（引导）」会：

1. 如果当前还连得到板子，发 `{"cmd":"wifi"}`；板子停流并启动
   `videolink-pi-setup-force.service`（强制配网热点 `VideoLink-Pi`）；
2. App 自动加入开放热点 `VideoLink-Pi`（Android 9 用 `WifiManager`，
   系统弹窗点允许即可）；
3. 读取板子已保存的 WiFi（`/saved.json`）；选已保存的直接连，或
   「手动输入 SSID」输入新网络和密码；
4. POST `/connect` 让板子连接，轮询 `/status.json` 最多 90 秒；
5. 板子切到新网络、热点消失后，App 自动加入同一个 WiFi，启动控制端，
   自动发现板子的新 IP。

注意：

- AP 模式下单射频网卡通常扫不了附近 WiFi，所以列表以板子**已保存的网络**
  为主；新网络用「手动输入 SSID」。`/networks.json` 仍保留，但不阻塞引导。
- 系统 WiFi 权限/连接弹窗需要人工点一次，这是 Android 的限制。
- 配网热点依赖 `dnsmasq`；没装的话 AP 会起不来：
  ```bash
  sudo apt-get install -y dnsmasq
  sudo systemctl disable --now dnsmasq   # 用 NetworkManager 自带的实例
  ```
- 控制端 manifest 开了 `usesCleartextTraffic`，否则 Android 9 会拒绝访问
  `http://10.42.0.1`。

### 参考的现有项目

- **KDE Connect / LocalSend / Sunshine**：同 LAN 的 mDNS/NSD 发现 + PIN/配对；
  本实现先用 UDP 广播（协议已存在），mDNS 可作为下一步增强。
- **GoPro / DJI / IP Webcam**：设备自开热点，屏幕/贴纸上的二维码带 SSID、
  密码和地址；控制端扫码入网。本实现的 `--direct` 就是这条路。
- **ZXing**：控制端的二维码解码（`com.google.zxing:core`，Apache-2.0）；
  没有引入 ZXing Android Embedded，避免给 APK 增加一套相机/资源。
- **Android NSD / `WifiNetworkSpecifier` / `WifiNetworkSuggestion`**：
  后续可把“手动加入热点”升级为 App 内自动入网；目前先用系统 WiFi 设置，
  兼容 Android 5–14，避免 `bindProcessToNetwork` 影响视频 socket 的路由。

## 设备注册的模式与画质档位

- `--mode car|drone`：**模式由被控端注册**，控制端只负责显示（不再让用户手选）。
  默认 `car`，会带在 `status` / `pair` 回包和每秒遥测的 `"mode"` 字段里。
- 分辨率档位（回包里的 `qualities`）：`1080p / 720p / 540p / 480p / 360p`（+ 旧 id `ultra`）；
- 码率档位（`bitrates`）：1.2 / 1.5 / 2 / 2.5 / 3 / 4 / 6 / 8 / 10 Mbps；
- 控制端手动选码率时发 `{"cmd":"bitrate","bps":N,"force":true}`，被控端**立刻重启编码器**生效
  （不受 `--live-bitrate down` 限制），控制端同时关掉 ABR 避免打架。
- 1080p 需要 `--denoise cdn_off` 才能跑满 30fps（默认已开）。

## 摄像头来源

`--source` 支持：

| 值 | 说明 |
|---|---|
| `auto`（默认） | 有 CSI 摄像头用 CSI；否则找 UVC 采集卡（`/dev/videoN`）；再否则找 sun6i/rockchip CSI；都没有用测试图 |
| `csi` | `rpicam-vid --codec h264`，V4L2 硬件编码，CPU 占用最低 |
| `uvc:/dev/video2` | HDMI 采集卡走 ffmpeg，先 `h264_v4l2m2m` 硬编，失败自动回退 libx264 |
| `v4l2:/dev/video0` | 通用 V4L2/CSI（Orange Pi、Rockchip 等），ffmpeg + libx264 软编 |
| `test` | `testsrc2` 测试图，无摄像头也能联调协议 |

`v4l2:` 的输入格式用 `--input-format` 指定（`uyvy422` / `mjpeg` / `nv12`），
sensor 的尺寸/格式用 `--media-fmt UYVY8_2X8` 在启动前通过 `media-ctl` 设置。

> 软编管线里有个不能省的 `copy` 滤镜：全志 `sun6i_csi` 给的 buffer 行对齐特殊，
> 直接喂 swscale 会从 30fps 掉到 8fps；`copy,format=yuv420p` 之后 480p 能跑满。

```bash
python3 videolink_pi.py --list-sources      # 打印自动探测结果
```

## 常用参数

```bash
python3 videolink_pi.py \
  --source auto --quality 720p --mode car \
  --ctrl-port 5001 --stream-port 5000 \
  --state-dir /var/lib/videolink-pi \
  --cmd-socket /run/videolink-pi/cmd.sock
```

- `--fps`、`--bitrate` 为 0 时用档位默认值（30fps；4/8/2 Mbps，与控制端 ABR 上限一致）
- `--qr-http / --no-qr-http`：是否开连接信息页（默认开，端口 8080）
- `--qr-port`、`--qr-bind`：信息页端口/绑定地址
- `--print-qr`：打印 URI + 终端 ANSI 二维码后退出（配合 `sudo` 读配对码）
- `--direct`、`--direct-ssid`、`--direct-pass`：开直连热点（默认 `VideoLink-Pi` 开放网络）
- `--live-bitrate off|down|on`：控制端 ABR 下发 `{"cmd":"bitrate","bps":...}` 时怎么办。
  树莓派改码率必须重启 `rpicam-vid`，而相机重新初始化要 **~2.5 秒**（画面会卡一下），
  所以默认 `down`：只接受**大幅降码率**（≥8% 且 20 秒内最多一次），升码率留到下次换画质/重连时生效。
  `off` 完全不因码率重启，`on` 恢复成「每次变化都重启」。

## 低延迟：ffmpeg 直发 RTP（`--rtp-direct`）

默认的 Python 打包器要等「下一帧的第一个 slice」才知道上一帧结束，30fps 下会多压一帧
（约 33ms）。`--rtp-direct` 让 ffmpeg 自己打包 RTP，编码完一帧立刻发：

```bash
--rtp-direct        # Orange Pi profile 默认打开
--no-rtp-direct     # 回到 Python 打包（需要 TCP 时自动回退）
```

为了兼容现有控制端（它的 `RtpViewer` 只认单 NAL 和 FU-A，不认 STAP-A），直发模式加了：

- `-rtpflags h264_mode0`：SPS/PPS 单独成包，不用 STAP-A；
- `-x264-params ...:slice-max-size=1000`：每个 NAL ≤1KB，不需要 FU-A、也不会触发 IP 分片；
- `-vsync 0`：不补帧，RTP 时间戳按采集 PTS 走；
- `-progress pipe:1`：遥测的 `frames`/`bytes` 从 ffmpeg 进度里读。

实测 480p 从 27fps 提到 **28–30fps**（切更多 slice 也更好利用 4 个核），控制端 LOST 0.0%。

> 只在 `v4l2:` / `test` 源上启用；树莓派的 `csi`（rpicam-vid）和 TCP 模式仍走 Python 打包。

### JPEG 直出（实验性，`--codec jpeg`）

OV5640 自带 JPEG 编码，理论上可以跳过 H.264 软编。设备端已经实现（`videolink_mjpeg.c`
直读 V4L2、去掉驱动 padding，RTP PT=26），但实测 **sensor 的 JPEG 编码器只有约 6Mpx/s**：

| 分辨率 | JPEG 直出 | H.264 软编 |
|---|---|---|
| 640x480 | 19.5 fps | 28–30 fps |
| 1280x720 | 6.8 fps | 11–12 fps |
| 1920x1080 | 3.3 fps | — |

所以 **JPEG 直出比 H.264 慢**，只在需要极低延迟、能接受低帧率时用；控制端要支持 PT=26
才能看（当前 App 1.2 只解 H.264）。启动参数：`--codec jpeg`，或在 `start` 命令里带
`"codec":"jpeg"`。

## 硬件编码：Orange Pi H5 的 VE（`--codec hw`）

H5 的 Video Engine 本身带硬件 H.264 编码器，只是 Orange Pi 官方镜像没带驱动和
用户态库。补上以后既省 CPU 又降延迟：

| 档位 | 每帧编码 | 实测帧率 | 码率 |
|---|---:|---:|---:|
| 640x480 | ~2 ms | 30 fps（采集上限） | ~4.3 Mbit/s |
| 1280x720 | ~6 ms | 25–28 fps（采集上限） | ~4.5 Mbit/s |

整机 CPU（4×A53）：软编 720p 需要 300% 以上，硬编只要 ~70%（主要花在
UYVY→YUV420 转换和打包上）。

### 需要三样东西

1. **内核驱动**：`cedar_ve` + `ion_shim`（提供 `/dev/cedar_dev`、`/dev/ion`）。
   见 [cedar-ve-h5-h264-encoder-orangepi](https://github.com/rtyfghvbnlndl/cedar-ve-h5-h264-encoder-orangepi)，
   按那边的说明编译加载；本仓库不重复分发。
2. **Allwinner 用户态编码库**：`libvencoder.so` 等（专有，不随本仓库分发），
   按那个仓库 `docs/USERSPACE.md` 获取。
3. **`videolink_hwenc`**：从 Allwinner `EncoderTest.c` 改的管道过滤器，读 stdin
   的 YU12 帧，输出 `[u32 小端长度][Annex-B]` 记录流（第一条是 SPS/PPS，
   之后每帧一条）。改动只有输出分帧和 stdout 重定向，源码不随仓库分发。

### 部署

```sh
sudo mkdir -p /opt/videolink-pi/hwenc/lib
sudo cp videolink_hwenc /opt/videolink-pi/hwenc/
sudo cp libvencoder.so libVE.so libMemAdapter.so libcdc_base.so /opt/videolink-pi/hwenc/lib/
# 驱动开机自动加载（模块顺序：ion 在前）
sudo cp ion_shim.ko cedar_ve.ko /lib/modules/$(uname -r)/extra/ && sudo depmod -a
printf "ion_shim\ncedar_ve\n" | sudo tee /etc/modules-load.d/videolink-ve.conf
```

`orangepi` profile 默认 `codec=hw`；`/opt/videolink-pi/hwenc/videolink_hwenc`
不存在时自动回落到 libx264。也可显式指定：

```sh
vl_ctl.py -H <host> -t <token> start          # 默认档位
python3 videolink_pi.py --profile orangepi --codec hw   # 手动跑
python3 videolink_pi.py --profile orangepi --codec h264 # 强制软编
```

注意：Allwinner 编码器的码率由它自己的配置决定（约 4 Mbit/s），
控制端的 ABR/码率指令在 `hw` 模式下会被忽略（日志里会写）。

### VE 卡死时的自动回落

H5 的 VE 偶发会卡在“等一帧编码完成”的中断里，`videolink_hwenc` 进程进入
D 状态（`SIGKILL` 也杀不掉）。这时 `videolink_pi.py` 的 4 秒无数据看门狗会：

1. 记录 `hw encoder stalled 4s, fallback to libx264`；
2. 杀掉采集端 ffmpeg、释放 `/dev/video0`；
3. 自动切到 libx264 继续推流（720p 约 12–15fps，480p 约 25fps）。

卡死的 hwenc 进程会一直占着 12MB 左右的 CMA，直到重启；所以调试时不要
连续快速 start/stop。正常使用（一次连接、一直推流）不受影响。要强制软编：

```bash
python3 videolink_pi.py --profile orangepi --codec h264
```

## 优雅退出与 CSI 驱动

之前 `systemctl stop` 会直接把 ffmpeg `SIGKILL`，`sun6i_csi` 有时会卡在半开状态，
严重时触发 16 秒硬件看门狗重启整机。现在：

- `videolink_pi.py` 捕获 `SIGTERM`/`SIGINT`，先 `SIGTERM` 停 ffmpeg/采集助手，
  等它正常关闭 V4L2，再退出；
- systemd 用 `KillMode=mixed`，只给主进程发信号，不直接杀整个 cgroup。

实测推流中 `systemctl stop` 不再重启，日志会打印 `bye`。

## 遥控执行器：PWM 电调 + 舵机

`videolink_pi_pwm.py`（systemd: `videolink-pi-pwm`，依赖 `pigpiod`）：

| 引脚 | PWM 通道 | 接什么 |
|---|---|---|
| GPIO12 (pin 32) | PWM0 | 模拟电调信号 |
| GPIO13 (pin 33) | PWM1 | 舵机信号 |

- 50Hz，1000–2000µs，1500 中位；后端 pigpio → sysfs → RPi.GPIO 软件 PWM
- 主服务把 `car`/`arm`/`stop` 通过 Unix 数据报转过来（30Hz），不每次起进程
- 安全：上电 3 秒中位、油门回中 200ms 才解锁、**400ms 无指令自动回中**、`--max-throttle` 限速
- 手感：`--throttle-expo 0.35`（指数曲线）+ `--slew-per-sec 3.0`（限加速率，防起步猛冲）

```bash
--max-throttle 0.3        # 首次测试
--invert-throttle / --invert-steer
--esc-gpio 18 --servo-gpio 19
--test                    # 台架自检（车轮架空！）
```

控制端（App 1.2+）提供 4 套方案：单摇杆 / 方向盘+油门刹车 / 体感转向+油门刹车 / 双摇杆，
在「设置 → 控制方案」里切换。

## 用命令行调试

`tools/vl_ctl.py` 会像控制端一样加 HMAC 签名，方便不开手机验证：

```bash
python3 tools/vl_ctl.py discover                                    # 广播发现
python3 tools/vl_ctl.py -H 192.168.1.50 -t ABCD-EFGH status
python3 tools/vl_ctl.py -H 192.168.1.50 -t ABCD-EFGH start 192.168.1.23
python3 tools/vl_ctl.py -H 192.168.1.50 -t ABCD-EFGH quality 1080p
python3 tools/vl_ctl.py -H 192.168.1.50 -t ABCD-EFGH bitrate 6000000
python3 tools/vl_ctl.py -H 192.168.1.50 -t ABCD-EFGH car 0.3 -0.2
python3 tools/vl_ctl.py -H 192.168.1.50 -t ABCD-EFGH stop
```

PC 上不装 App 也能看画面：

```bash
ffplay -fflags nobuffer -flags low_delay -probesize 32 -analyzeduration 0 \
  -protocol_whitelist file,udp,rtp videolink.sdp
```

## 实测（Pi 3B + OV5647 CSI 摄像头，Android 控制端）

| 画质 | 实际输出 | 控制端 OSD |
|---|---|---|
| 720p | 30.0 fps / 4.0 Mbps | 31fps、4232kbps、LOST 0.0% |
| 1080p | 30.0 fps / 8.1 Mbps | 31fps、8381kbps、LOST 0.0% |

- 1080p 必须加 `--denoise cdn_off`：默认降噪下 ISP 喂不满，只有 23–24 fps；
  关掉后稳定 30 fps（`rpicam-vid` 42% 单核、python 16%、60.7 °C）。
- 连续 60 秒 1080p：编码器重启 0 次、`frame gap` 0 次。

### Orange Pi Zero Plus2 + OV5640（`--profile orangepi`）

| 画质 | 采集 | 实际编码输出 | 备注 |
|---|---|---|---|
| 480p（640x480） | 30 fps UYVY | **28–30 fps / 1.5 Mbps** | 默认档位，CPU 约 1.3 核、温度 ~55°C |
| 720p（1280x720） | 30 fps UYVY | **11–12 fps / 3 Mbps** | 细节多但明显不流畅 |

- 采集端 30fps 是 OV5640 固定模式，`-framerate 25` 这类请求驱动会忽略；
- 一帧会被 x264 的 sliced-threads 拆成多个 slice，打包器按 `first_mb_in_slice`
  合并，不会把一帧拆成几帧发；
- 开启 `--rtp-direct` 后由 ffmpeg 直发 RTP，480p 稳定在 28–30fps、控制端 LOST 0.0%；
- 连续 60 秒 480p：无编码器重启、无 `frame gap`、温度 ~55°C。


## 控制端 ABR 在树莓派上的行为

树莓派改码率只能重启 `rpicam-vid`，相机重新初始化约 **2.5 秒**，所以：

- 启动/重连时总是用该档位默认码率（720p 4M、1080p 8M、ultra 2M，与 ABR 上限一致）；
- 运行中只接受**降码率**（20 秒最多一次），升码率不重启，重连后恢复；
- 想要「码率随 ABR 实时升降」，启动加 `--live-bitrate on`，代价是每次变化卡 ~2.5 秒。

## 遥测字段在树莓派上的映射

| 字段 | 来源 |
|---|---|
| `temp` | SoC 温度（`/sys/class/thermal/thermal_zone0/temp`），不是电池温度 |
| `rssi` / `link` | WiFi 用 `/proc/net/wireless` + 网卡速率；有线固定 `-40dBm` + 网口速率 |
| `bat` / `chg` | 固定 `-1`（OSD 显示 `--`）——树莓派没有电池 |
| `lat/lon/...` | 不下发（无 GNSS），控制端显示 `NO GPS` |
| `fc` | `{"connected":false,"armed":<arm 状态>}`，没接飞控 |
| `camEnc` | 固定 0（树莓派侧量不到相机→编码的耗时） |
| `ai` | 全空字符串/False，AI 伴飞是手机端的可选模块 |

## 排障

- **`Pipeline handler in use by another process`**：有别的进程占着摄像头，
  `sudo fuser -v /dev/video0` 查，停掉 ustreamer/motion 等占用方。
- **`vcgencmd get_throttled` 不是 0**：`0x50005` = 正在欠压 + 历史欠压/降频。
  换 5V/2.5A 以上的电源和粗一点的线，否则 USB 采集卡会枚举不出来、画面掉帧。
- **采集卡不出现在 `lsusb`**：先看供电，再换口/换线；Pi 3B 的 USB 口总共只有 ~1.2A。
- **控制端一直 `SIGNAL LOST`**：确认 5000/UDP 没被防火墙挡、树莓派和控制端在同一网段，
  `journalctl -u videolink-pi` 里应能看到 `start from x.x.x.x` 和 `streaming`。
- **配对提示反复弹**：配对码区分大小写去横线，`cat /var/lib/videolink-pi/pairing` 核对；
  `python3 videolink_pi.py --reset-pairing` 换新码后控制端要重新填。
- **PWM 不动**：`systemctl status pigpiod videolink-pi-pwm`；GPIO12/13 同时是 I2S 引脚，
  接了 I2S 音频会冲突，可换 `--esc-gpio 18 --servo-gpio 19`。
- **Orange Pi 上 `VIDIOC_STREAMON: Broken pipe`**：sensor 还停在上次的模式
  （比如测试时设过 JPEG 或 720p）。服务启动时本来会用 `media-ctl` 重设，
  手动跑的话先执行：
  `sudo media-ctl -d /dev/media0 --set-v4l2 '"ov5640 0-003c":0[fmt:UYVY8_2X8/640x480]'`。
- **Orange Pi 画面只有 10–12fps**：说明选的是 720p。H5 没有硬件编码器，
  720p 软编就是 12fps 左右；要流畅请用 480p（640x480，约 27fps）。
- **Orange Pi 上 `ffmpeg` 报 baseline profile 错误**：输入是 4:2:2（UYVY），
  必须先 `format=yuv420p`；本程序的 `v4l2:` 管线已经带了。

## 和手机端的差异

1. 没有 GPS / 电池 / 4G，遥测里相应字段是占位值；
2. `torch`（闪光灯）、`ai`、`aiptt` 只透传给 `--cmd-hook`，本程序不实现；
3. `car`/`ctrl` 摇杆指令透传给 `--cmd-socket`（PWM 执行器）或 `--cmd-hook` 脚本；
4. 编码器是 V4L2 硬编（不是手机 Qualcomm/MTK 编码器），延迟主要花在 libcamera 管线，
   720p 与 1080p 的差异比手机小。
