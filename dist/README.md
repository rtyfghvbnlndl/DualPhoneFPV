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
C02DF665976EED6D3895622FA88338079DE2923FEC863ECF25D26669EC6AC9A3  DualPhoneFPV-controller-compat-1.1.apk
53D9B1967DDD7B85C965EAF5D0B6BE29FAF5441897E1A25DD61ABD23E8405B96  DualPhoneFPV-controller-modern-1.1.apk
C5624BCB7F2786A90B48499DA8A1E79914E66164DC5B7C8036DE1E87192186E8  DualPhoneFPV-source-compat-1.1.apk
915D9F5D5D6861D60D1239670B5D6DB4C439521CD56C23597DDE176EA877B4E7  DualPhoneFPV-source-modern-1.1.apk
```
