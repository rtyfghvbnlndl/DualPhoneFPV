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
6339F886ED63584EFB5FCB19C9F8D396E62214FC531831CF0CB438B9A26AFACE  DualPhoneFPV-controller-compat-1.1.apk
D46854B6132F0BE4F2087C893C6C0785591EB199BA2CACBBB83652B0C4F2EC17  DualPhoneFPV-controller-modern-1.1.apk
3CCDED5C9001001DA4FA3F87A25B974B4AC084726E49A497442AB144492B84FA  DualPhoneFPV-source-compat-1.1.apk
2B8824F71E55B894C97292D4CF7C8DB9C71ADC9A957F9DA3A2B9B01436A05F7B  DualPhoneFPV-source-modern-1.1.apk
```
