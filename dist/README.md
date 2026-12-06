# DualPhoneFPV 1.1 发布 APK

四个 APK 都是 universal（无 `.so`，不按 ABI 拆包），可安装到 armeabi-v7a / arm64-v8a / x86 / x86_64。

| 文件 | 用途 | 最低 Android |
|---|---|---|
| `DualPhoneFPV-source-modern-1.1.apk` | 推流端，Camera2 主线 | 5.0 / API 21 |
| `DualPhoneFPV-controller-modern-1.1.apk` | 控制端，Material 主线 | 5.0 / API 21 |
| `DualPhoneFPV-source-compat-1.1.apk` | 推流端，Camera1 兼容版 | **4.4 / API 19** |
| `DualPhoneFPV-controller-compat-1.1.apk` | 控制端，Holo/兼容版 | **4.4 / API 19** |

## 安装

- 旧设备用 `compat` 两个 APK；Android 5.0+ 用 `modern` 两个 APK。
- 推流端与兼容版包名不同（`.compat` 后缀），可同时安装。
- 两台手机第一次连接时，在推流端首页读取 8 位配对码，填入控制端设置页。
- 部分 MIUI 设备首次安装后，除 Android 相机权限外还要在系统「相机权限」中允许相机；
  否则 Camera1 会报 `Fail to connect to camera service`。
- 兼容版通过 `COLOR_FormatSurface` 编码，需要设备有可用的 H.264 硬件编码器；
  Android 4.4 模拟器的软件编码器不支持 Surface 输入（会提示「编码器不支持 Surface 输入」），
  真机不受此模拟器限制。

## SHA-256

```
03E9A05B583FFEB4BDC12C25E83C2929C7A8BCDE99D2E144A5CE99BBDDC9A4F1  DualPhoneFPV-controller-compat-1.1.apk
193F35C7DE148E1651CF1B6E3C4BBD8A3DC965AABAF659F05A5C95C9901963E7  DualPhoneFPV-controller-modern-1.1.apk
647FC1B5D1EDAA2D36B9B5D0B7D773435E084FFF20BE4BD582D694CFC7A062D0  DualPhoneFPV-source-compat-1.1.apk
64ED1ED8F6A407D83E54E3BF194795EBB695E420FAAA7DEF96ABA4FCC08CA4D4  DualPhoneFPV-source-modern-1.1.apk
```
