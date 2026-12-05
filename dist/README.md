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

## SHA-256

```
177E869F93A1571322F4CC13FDE2EB11FF8A4F3874C2135894ECB0395D809774  DualPhoneFPV-controller-compat-1.1.apk
8EEADC5C53422E44D4B0C8238804BDD60AEF93FFBE844AB0B0FAC59F2947FB74  DualPhoneFPV-controller-modern-1.1.apk
A974A5BAA1CF3D4521D0E60B9C1E0C45561E6352ABF9DA4B3E68C64581DB1A47  DualPhoneFPV-source-compat-1.1.apk
0AE136B7C2BF5F25796842FF11FA1C6FD5E036FF172F18C12809291F99F3A69A  DualPhoneFPV-source-modern-1.1.apk
```
