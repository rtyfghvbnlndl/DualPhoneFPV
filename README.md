# VideoLink / DualPhoneFPV — 安卓手机低延迟图传

> 仓库：https://github.com/rtyfghvbnlndl/DualPhoneFPV  
> 发布 APK：见仓库 `dist/`（modern / compat 各两个：推流端 + 控制端）

把手机摄像头变成低延迟网络摄像头：**Camera2 → MediaCodec H.264 硬编 → RTP/UDP → PC / Linux 接收**。
实测（测试机 Android 10，WiFi）：

| 模式 | 帧率 | 端到端时延（玻璃→PC 解码帧） |
|---|---|---|
| 720p（默认，低延迟） | 30 fps | **~146 ms** |
| 1080p（高清） | 30 fps | **~185 ms** |

> 时延测量方法：手机拍桌面毫秒表，接收端解码后落盘裸帧，用「文件写入时刻 − 画面里的表读数」计算。
> 手机侧 `cam→enc`（相机→编码输出）在 App 界面上实时显示：720p 约 70 ms，1080p 约 113 ms。

## 两个版本：modern / compat

同一套源码构建两个独立 APK，互不影响：

| | `modern`（主线） | `compat`（兼容版） |
|---|---|---|
| 最低系统 | Android 5.0（API 21） | **Android 4.4（API 19）** |
| 相机 | Camera2 + MediaCodec Surface | Camera1 → GLES → MediaCodec Surface |
| 主题 | Material | Holo（Android 5.0+ 仍用 Material） |
| 分包 | 原生多 dex | `MultiDexApplication` + AndroidX multidex |
| 包名 | `dev.opencode.videolink` / `.controller` | `.compat` 后缀，可与主线共存 |
| 定位 | 主线性能/画质不变 | 720p 通常 10–30fps，低端双核自动 640x480 |

两个 APK 都**不包含任何 `.so` 原生库**，因此是 universal APK，可安装在
armeabi-v7a、arm64-v8a、x86、x86_64 设备上；没有按 ABI 拆包。

兼容版不是主线降级：主线仍走 Camera2，兼容版只在 `compat` flavor 中编译 Camera1 代码。
实测兼容版在测试机（Android 10，Camera1 路径）为 1280x720@30fps，熄屏 10 秒后仍保持
31fps / 4.4Mbps。

## 目录

```
videolink/
├── app/                     Android 推流端（Kotlin）
│   ├── src/main/            两端共用：控制/配对/定位/前台服务
│   ├── src/modern/          主线 Camera2 推流器
│   └── src/compat/          兼容版 Camera1 推流器 + multidex
├── controller/              Android 控制端（另一台手机）
│   ├── src/main/            共用 UI / RTP 接收 / 地图 / 配对
│   └── src/compat/          multidex 清单覆盖
├── pi/                      树莓派被控端（RTP 推流 + 配对控制 + 无头配网 + PWM 电调/舵机）
├── dist/                    发布用 APK（modern / compat）
└── receiver/
    ├── videolink.sdp         RTP 会话描述（端口 5000）
    ├── watch-windows.cmd     Windows 下 ffplay 低延迟播放
    ├── watch-linux.sh        Linux / Pi 下 ffplay 低延迟播放
    ├── gstreamer.sh          GStreamer 低延迟播放（latency=0）
    └── opencv_receiver.py    解成 OpenCV 帧（PyAV，喂算法用）
```

## 手机控制端（另一台手机）

`controller` 模块是独立的 APK（`dev.opencode.videolink.controller`），按无人机地面站设计：

- **发现/连接**：三种方式，按现场条件自动/手动选择：
  1. **同 WiFi 自动发现**：向全局广播 + 每个网卡的定向广播 + 上次地址单播发
     `discover`，1.6 秒内收多台设备；一台直接连，多台弹选择框，没找到每 3 秒重试。
     首次连接自动 `pair`，开发板没有屏幕也不需要手输配对码；
  2. **二维码 / 深链**：`videolink://connect?host=...&token=...`；控制端内置
     Camera1 + ZXing 扫码，不依赖 Play Services；板子上的 HTTP 页
     `http://<板子IP>:8080/` 就是它的“屏幕”，也可以直接点页面上的深链；
  3. **直连热点**：没有 WiFi 或路由器 AP 隔离时，板子开 `VideoLink-Pi` 热点，
     二维码里带 `ssid/pass/host=10.42.0.1`，控制端扫码后按提示入网；
- **解码兼容**：优先用系统 `video/avc` 解码器（小米 10 会选到 C2，老高通机
  自动回落到 OMX），避免硬编码 `c2.qti.avc.decoder` 在 Android 9 上初始化失败；
- **OSD 遥测**（叠加在画面上，全屏也可见）：
  - `DRONE` 无人机手机电量 / 充电 / 电池温度 / WiFi 信号 / 链路速率；
  - `GPS` 无人机端定位（未接飞控时）；接入 PX4 后自动切换为 `FC` 行（电压/电量/高度/速度/航向/卫星/模式/解锁状态）——字段已预留；
  - `VIDEO` 接收帧率 / 码率 / RTP 丢包率 / 录制状态 / ABR 当前码率；
  - `GND` 地面端电量 / WiFi 信号；
  - 低电量、弱信号、丢包时会变黄/红，视频中断显示 `SIGNAL LOST`；
- **自适应码率（ABR）**：链路差自动降码率，链路好逐步升码率；1080p 码率到底仍差会降到 720p，720p 满码率长期稳定会自动升回 1080p（带迟滞与冷却）；
- **录制**：地面端把收到的 H.264 直接封装成 MP4（从关键帧开始），保存在
  `Android/data/dev.opencode.videolink.controller/files/Movies/`；
- **全屏**：画面按真实宽高比居中（不拉伸），点画面/「全屏」进入横屏沉浸模式；
- **控制**（PX4 预留）：双虚拟摇杆（前后/左右 + 偏航/升降）、解锁/上锁、悬停；指令 10Hz 发送，被控端 400ms 无指令自动回零（失效保护）；当前显示「PX4 未连接」。

控制协议（UDP 5001，JSON）。被控端首次启动会生成 8 位配对码，控制端所有动作包都带
HMAC-SHA256 签名；未配对/签名错误的包只回 `{"ok":false,"error":"auth"}`，连续失败 5 次封禁来源 IP 60 秒：

```json
{"p":"{\"cmd\":\"start\",\"host\":\"<控制端IP>\",\"port\":5000,\"quality\":\"720p\",\"seq\":1764...}",
 "sig":"<HMAC-SHA256(配对码, p) 的十六进制>"}
```

`p` 内部是压缩 JSON，包含命令参数、`seq`（毫秒级递增序号，旧包/重放包会被丢弃）和 `ts`。
被控端未设置配对码时仍兼容旧的明文 JSON（升级后默认都会生成配对码）。

命令（`p` 内）：
```json
{"cmd":"discover"}
{"cmd":"status"}
{"cmd":"start","host":"<控制端IP>","port":5000,"quality":"720p|1080p|ultra","tcp":false}
{"cmd":"stop"}
{"cmd":"wifi"}
{"cmd":"quality","quality":"720p|1080p"}
{"cmd":"bitrate","bps":3000000}
{"cmd":"torch","on":true}
{"cmd":"arm","on":true}
{"cmd":"ctrl","x":0.0,"y":0.3,"r":0.0,"z":0.0}
```

`wifi` 让被控端停流并进入强制配网热点 `VideoLink-Pi`，供控制端的
「被控端换 WiFi（引导）」使用；只接受已配对控制端（带 HMAC）的请求。

未签名 `discover` 在已配对设备上只返回 `{"ok":true,"pairing":true,"auto_pair":...}`，
不泄露运行状态；配对窗口内或已配对的控制端会额外拿到 `name/mode/qualities/bitrates`
（控制端用来填设备选择框和画质列表）。

遥测（无人机端 → 地面端，UDP 5002，每秒）：

```json
{"type":"tele","w":1280,"h":720,"fps":30,"kbps":3300,"camEnc":67,
 "bat":62,"chg":true,"temp":34.0,"rssi":-34,"link":866,
 "lat":39.9,"lon":116.4,"speed":0.0,"alt":45.0,"acc":6.0,
 "age":1,"sats":12,"fix":"gps",
 "fc":{"connected":false,"armed":true}}
```

`age` 是定位距今秒数：地面站只在 `age<=30` 时把它当实时位置画箭头/记录回家点；
更旧的位置只作为地图中心兜底，OSD 标 `STALE`。`sats` 为参与定位的卫星数。

`fc` 为飞控字段预留（MAVLink 对齐）：`volt/bat/altRel/altMsl/gs/hdg/sats/fix/mode/armed`。
后续 USB 接 PX4 后填充 `FcBridge.data` 即可自动显示；端侧模型/自主控制只保留代码接口
（`DroneControl.setAutonomyVelocity`），不出现在界面上。



## 构建

需要 Android SDK 与 JDK 17+。

```bash
# 主线（Camera2 / Android 5.0+）
gradlew.bat :app:assembleModernDebug :controller:assembleModernDebug

# 兼容版（Camera1 / Android 4.4+）
gradlew.bat :app:assembleCompatDebug :controller:assembleCompatDebug

# 发布版（需要 keystore.properties，见下）
gradlew.bat :app:assembleModernRelease :controller:assembleModernRelease
gradlew.bat :app:assembleCompatRelease :controller:assembleCompatRelease
```

产物：

```
app/build/outputs/apk/modern/debug/app-modern-debug.apk
app/build/outputs/apk/compat/debug/app-compat-debug.apk
controller/build/outputs/apk/modern/debug/controller-modern-debug.apk
controller/build/outputs/apk/compat/debug/controller-compat-debug.apk
```

发布版在 `app/build/outputs/apk/<flavor>/release/` 与 `controller/.../release/`。
`dist/` 中是已签名的 universal APK。

发布签名：在项目根目录放 `keystore.properties`（已被 `.gitignore` 排除）：

```properties
storeFile=/absolute/path/release.jks
storePassword=...
keyAlias=videolink
keyPassword=...
```

兼容版最低 API 19，构建时会自动启用 v1+v2 签名，Android 4.4 可安装。
发布密钥不提交到仓库（`keystore.properties` / `*.jks` 已忽略），请离线备份；
后续升级必须使用同一密钥，否则无法覆盖安装。

## 使用

1. 手机与电脑连同一个 WiFi（建议 5 GHz）。
2. 电脑上先开接收端（首次运行在防火墙弹窗点“允许”）：

   ```
   receiver\watch-windows.cmd        # Windows
   receiver/watch-linux.sh           # Linux
   ```

   Windows 上如果不想每次点允许，可用管理员 PowerShell 加一条入站规则：

   ```powershell
   New-NetFirewallRule -DisplayName "VideoLink UDP 5000" -Direction Inbound `
     -Protocol UDP -LocalPort 5000 -Action Allow
   ```

3. 打开 App：填电脑的局域网 IP（`ipconfig` 里的 IPv4），端口默认 5000，选画质，点“开始推流”。
4. 状态栏会实时显示：`1280x720@30 · 30 fps · 3.5 Mbps · cam→enc 70ms`。

## 配对、熄屏推流与定位

**配对（必做一次）**

1. 推流端首页显示 8 位配对码，例如 `ABCD-EFGH`；
2. 控制端设置页填入该配对码（或连接失败时弹出的「配对控制」对话框）；
3. 控制端发出的命令带 HMAC-SHA256 签名；未配对、配对码错误、重放包都会被拒绝；
4. 推流端首页「重置」会换新配对码，旧控制端需要重新输入。

**熄屏/后台推流**

- 推流开始后自动启动前台服务，通知栏常驻「VideoLink 推流中」；
- 前台服务在相机初始化**之前**启动，看门狗/切画质重启时不再重复停启服务，
  避免 `startForegroundService()` 5 秒内未 `startForeground()` 被系统杀进程；
- Android 14 声明 `camera|location` 类型，配合 `PARTIAL_WAKE_LOCK` 与 WiFi 高性能锁，
  按电源键熄屏后图传/遥测继续；
- 兼容版 Camera1 使用独立 GL 线程消费 SurfaceTexture，不依赖 TextureView，熄屏也能继续；
- 通知上的「停止推流」可直接结束；
- 实测（测试机熄屏 12 秒）：控制端仍为 31fps / 4.1Mbps，`cam→enc 86ms`，无断流。

**启动即定位**

- App 启动时申请定位权限并注册 GPS + 网络 + PASSIVE，不再等推流；
- 上次位置持久化，冷启动/室内无 fix 也能显示地图真实中心（带 `NO GPS`）；
- 遥测带 `age` 与 `sats`，地面站区分实时定位（≤30s）和上次位置（`STALE`）；
- 手机定位只做 OSD/地图参考，不进入 PX4 控制回路。

MIUI 如仍杀后台，可在系统设置中把 VideoLink 设为「无限制/允许后台运行」；本项目不修改系统分区。

## 实现要点（为什么延迟低）

- **零拷贝**：Camera2 直接输出到 MediaCodec 的输入 Surface，不经过 YUV 内存拷贝。
- **Baseline / 无 B 帧**：编码器不带重排序延迟（本机高通编码器拒绝显式 Baseline 参数时会自动回退，实际输出仍为 Baseline，`has_b_frames=0`）。
- **1 秒 GOP + 每个 IDR 前重发 SPS/PPS**：接收端随时可加入，最长等 1 秒出画。
- **UDP + RFC 6184 RTP**：无 TCP 队头阻塞；NAL 超过 1200 字节自动 FU-A 分片。
- **接收端** `-fflags nobuffer -flags low_delay`：不做多余缓冲。
- **720p 档**默认开启：编码/传输/解码链路都更轻，实测比 1080p 少约 40 ms。

## 延迟优化记录（2026-12）

延迟不是 33.33ms，而是“当前画面有多旧”。30fps 的 33.33ms 是帧间隔；
实测 146ms 意味着管线里约有 4.4 帧。针对可控部分做了这些优化：

- 控制端接收队列从“最多 3 帧”压到 **最多 1 帧**：队列满时丢最旧帧，始终解码最新帧；
- 解码线程用 `poll(5ms)` 阻塞等待新帧，不再固定 sleep；
- 解码器一次吐出多帧时，**只把最后一帧送到 Surface**，避免 Surface 队列二次积压；
- 编码器低延迟模式增加 `KEY_OPERATING_RATE = fps`，并保留 Qualcomm vendor low-latency hint；
- UDP socket 设置 `IPTOS_LOWDELAY`（trafficClass 0x10）。

实测（测试机，720p30）：

```
cam→enc 84–88ms，30fps，LOST 0.0%
同机控制端：30fps / 4.0–4.1Mbps / 0.0% loss（队列=1 帧）
RTP 时间戳复测：解码完成 95–111ms，VSync 后 100–132ms，队列 q=0
```

把源端分辨率降到 640x480 后 `cam→enc` 仍为 83–87ms，说明主要延迟在相机 HAL/编码器
固定管线，继续降分辨率不会明显降低延迟；保持 720p 更划算。

同机复测中队列一直是 0：这台机器解码跟得上 30fps，所以 3→1 帧在当前负载下没有可测差异；
它的价值是把网络抖动/解码变慢时的最坏排队封顶在 1 帧，而不是当前的主要瓶颈。

为了验证队列上限的真实作用，用调试参数人为给解码线程加 40ms 压力（`decode_delay`）：

```
队列 1 帧: e2e 132–162ms, VSync 138–179ms, q=1
队列 3 帧: e2e 198–229ms, VSync 202–249ms, q=3
```

1 帧比 3 帧少约 **60–70ms**，正好对应两帧 33.33ms 的排队差，证明队列上限有效。
这是解码压力模拟，不是真实双机 WiFi（Mi10 当前不在线，无法做双机复测）。

只读相机探测结果（未改系统）：

```
high-speed 1280x720 / 1920x1080 ranges=[30,240], [240,240]（无固定 60fps 档）
CameraCharacteristics 未暴露 vendor key
HAL 字符串含 org.codeaurora.qcamera3.additional_hfr_video_sizes
          org.quic.camera2.customhfrfps.info / CustomHFRFpsTable
camxoverridesettings.txt 无低延迟/队列深度项
编码器 OMX.qcom.video.encoder.avc 720p 实测 83–184fps，不是瓶颈
```

结论：没有可直接调用的 60fps/低延迟 vendor tag；厂商 HFR 入口只存在于 HAL 私有 vendor tag，
要使用它需要 hidden API/vendor-tag 注入或改 CamX HAL，属于高风险实验。

## 关于 60fps

App 会自动挑选相机支持的最高帧率（上限 60），逻辑是：

1. 优先找高速（constrained high-speed）配置中 **精确的 60fps 档**（如 `[60,60]`）；
2. 否则用普通会话的 AE 最高帧率档（通常是 30）；
3. 高速会话失败会自动回退普通会话。

**测试机的实际情况**（日志实测）：

```
high-speed 1920x1080 ranges=[30, 240], [240, 240]
high-speed 1280x720  ranges=[30, 240], [240, 240]
```

即标准 Camera2 只暴露「30–240 可变」和「240 固定」两档，没有 60fps 档；把 `[30,240]` 收窄成 `[60,60]` 会被相机 HAL 拒绝
（`IllegalArgumentException: Fps range [60, 60] ... not a supported high speed fps range`）。
所以这台手机在标准 API 下 30fps 就是上限（MIUI 相机 App 的 60/240fps 走的是厂商私有 HFR 通道）。

换到暴露 `[60,60]` 高速档的机型（不少骁龙/联发科设备有 720p120/1080p60 档），或改用支持 60fps 的 UVC 摄像头，即可直接 60。
App 无需改动，会自动选中。

## 遥控车模式（差速，双电调）

架构（参考 OpenBot / ESP32 遥控车项目）：

```
地面手机 --WiFi--> 车机手机 --USB OTG--> ESP32 --PWM/PPM/SBUS/CRSF/iBUS--> 电调/飞控
```

- 车机手机（装推流端 APK）固定在车上：负责摄像头图传、手机 GPS/IMU 遥测、把摇杆指令转成
  ESP32 串口命令；
- ESP32 固件：`esp32/rc_car/rc_car.ino`，输出
  - **PWM**：GPIO25/26 两路电调（50Hz，1000–2000µs）；
  - **PPM**：GPIO27 汇总 8 通道（22.5ms 帧）；
  - **数字协议（运行时单选）**：SBUS（100k 8E2 反相）、CRSF（420k）、iBUS（115200），
    在 App 的「PWM + PPM / SBUS / CRSF / iBUS」下拉框切换；
  - 通道语义：CH1 转向、CH2 油门，其余中位；
- 串口协议（115200 8N1）：
  `DRIVE <left> <right>\n`、`STOP\n`、`PROTO OFF|SBUS|CRSF|IBUS\n`；
- 手机端 App：模式选「遥控车模式」→ 连接 ESP32（USB）→ 地面站摇杆驾驶。
  链路失联 500ms（手机）/400ms（ESP32）双看门狗回中位；
- **无霍尔/编码器**：速度开环，打滑/坡度会改变实际速度，GPS 速度只用于 OSD 显示。

ESP32 注意：
- 经典 ESP32 开发板用 USB-UART（CP2102/CH340）；ESP32-S3/C3 原生 USB 枚举为
  Espressif USB Serial/JTAG（VID 0x303A），App 两种都支持；
- 手机必须用 **OTG 转接头/扩展坞**（USB-C 母口）连接 ESP32；连接后 App 内点
  「连接 ESP32（USB）」并允许 USB 权限；
- 首次测试请架空车轮、限速 `MAX_THROTTLE=0.3`，确认方向/中位/失控回中后再落地。

**安全**：车模式使用手机 GPS/传感器只做显示与记录，不参与电机闭环；没有霍尔时无法做
速度闭环，坡道/打滑需人工修正。无人机模式下手机传感器仍严格禁止进入 PX4。


**结论（重要）**：

- **PX4 不处理 MAVLink `GPS_INPUT`**（PX4 源码 `mavlink_receiver.cpp` 中无该消息处理）；
- PX4 仅通过 `HIL_GPS` 接收外部 GPS，且必须开启 `MAV_USEHILGPS=1` 等 HIL 开关。
  `HIL_GPS` 是**仿真**消息，把它当真实 GPS 注入飞控属于伪造传感器数据，
  会让 EKF 融合不可信位置，可能直接导致炸机/飞丢——**禁止用于实飞**；
- 手机 GNSS 的精度（米级）、高度精度、更新率、延迟抖动、完好性（无 RAIM）
  都不满足飞行要求；室内/多路径/遮挡会丢失或跳变；
- 手机 IMU/气压/磁力计同样不能作为飞控传感器（时间同步、标定、振动、
  延迟均不满足），只能用于 HIL 实验室仿真，不能装机飞行。

**本项目的数据只用于地面站显示（参考信息），不进入飞控控制回路**：

- 无人机端手机的 GPS/电量/温度/WiFi 信号 → 地面站 OSD，仅只读展示；
- `fc` 字段预留给「飞控 → 手机 → 地面站」的**只读**遥测（后续 USB MAVLink 接收），
  方向是飞控输出，不向飞控注入；
- `DroneControl` 的摇杆是**显式人工控制**（PX4 Position 模式），与传感器融合无关，
  且有 400ms 无指令自动回零；飞行前仍需在 PX4 侧完成解锁/模式/失控保护检查。

**如果要真正使用外部位置源**：

- 室外：在飞控 GPS1/GPS2 接正规 GNSS 模块（u-blox M9/M10 等，带完好性监测），
  这是唯一可靠的“主 GPS”方案；
- 室内/无 GPS：使用 PX4 官方 external vision（`ODOMETRY` / `VISION_POSITION_ESTIMATE`
  + `EKF2_EV_CTRL`），并严格做时间同步、坐标系对齐、协方差标定和系留测试；
- 手机适合做：地面站显示、航线参考、影像回传、日志记录，**不适合做飞控传感器**。

目标飞控 **微空 MicoAir H743 V2** 的 PX4 支持从 **1.16.0** 开始，编译目标
`micoair_h743-v2`；GPS 请接飞控的 GPS1（UART3）或 GPS2（UART2）。



结论：**在这台测试机上做不到**，原因是相机管线而不是网络/编码：

- 720p30 下仅 `cam→enc`（传感器→编码器输出）就 **66–70ms**，30fps 时一帧 33ms，这已经是 2 帧管线；
- 想靠 240fps 高速档把「按帧计的延迟」除以 8（理论 cam→enc ~15ms、端到端 <50ms），
  但本项目实测该 ROM 下高速档不可用：`camera error 2` + HAL `waitUntilDrainedLocked: Connection timed out (-110)`，
  即使带 TextureView 预览目标、关掉厂商低延迟参数也一样，帧一帧都送不出来；
- 也就是这台测试机的 `240fps` 只对 MIUI 相机 App 开放，第三方 App 用标准 Camera2 拿不到。

要真正 <50ms，需要换一条硬件路径：

1. **UVC 摄像头（60/120fps，MJPEG 或 YUYV）接到 PC / Pi**：链路 30–50ms 可期，这是最省事的路；
2. **换一台 Camera2 高速档可用的手机**（dumpsys 里 high-speed ranges 含可用的 `[60,60]`/`[120,120]`）；
3. 厂商私有 HFR 通道（Xiaomi `CustomHFRFpsTable` / `shootFPS` 等 vendor tag）——需要逆向且会被 hidden-API 限制，不建议。


## 调试模式（USB，不经 WiFi）

想排除网络因素时：

```
adb reverse tcp:5000 tcp:5000
```

App 里选 **TCP（调试）**，IP 填 `127.0.0.1`，电脑端用：

```
ffplay -fflags nobuffer -flags low_delay -f h264 -listen 1 tcp://127.0.0.1:5000
```

## 已知限制

- 兼容版（Android 4.4/5.0）使用 Camera1 → GLES → MediaCodec Surface：上限 720p，
  实际 10–30fps，取决于 CPU/GPU、光线和厂商 Camera1 实现；低端双核自动降到 640x480。
- 兼容版要求厂商 H.264 编码器支持 `COLOR_FormatSurface`（绝大多数 4.4 硬件编码器支持）；
  4.4 模拟器的软件编码器不支持，会提示「编码器不支持 Surface 输入」，真机不受影响。
- 兼容版在部分 MIUI/厂商 ROM 上首次安装后，除 Android 相机权限外，还需要在系统
  「相机权限/应用权限」里允许相机（AppOps）。主线不受影响。
- Android 4.4 的 HTTPS 栈较旧，少数高德瓦片域名可能协商失败；地图会退回缓存/网格，
  图传、遥测和控制不受影响。
- UDP 丢包会花屏到下一个 IDR（≤1 秒），WiFi 差时可把 GOP 调小或换 5 GHz。
- 改端口需同时改 `receiver/videolink.sdp` 里的 `m=video 5000 ...` 和 App 里的端口。
- 实测时延不含显示器 VSync 与播放器缓冲；ffplay 观看通常再加 10–40 ms。
- 手机长时间推流注意散热与供电。
- 控制端必须填写配对码；升级后旧版控制端（明文协议）无法再控制已配对的推流端。
- Android 13+ 需允许通知，前台服务通知才能正常显示（拒绝通知不影响推流本身）。
- 仓库不包含设备 IP、配对码、定位记录、签名密钥或本机 SDK 路径；发布 APK 使用独立
  发布证书，`keystore.properties` / `*.jks` 已被 `.gitignore` 排除。
