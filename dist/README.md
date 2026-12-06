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
38E6041F10005DB167A9D4245728DE8AC869CBD774535A84DFAC0D49E5D46E72  DualPhoneFPV-controller-compat-1.1.apk
9989E9F8694F5A73795733ED64434A419B90825FEB97CBA2A9196EFF74368220  DualPhoneFPV-controller-modern-1.1.apk
EAD741672B0A5667B2CA1C896CC8BA4360A384AE9D8A779D4DAA6742F4B375EC  DualPhoneFPV-source-compat-1.1.apk
327BCB20C4FD8F063EEBDE468A6177CCC9143E72252E8F904AE1B9852FF9EBA4  DualPhoneFPV-source-modern-1.1.apk
```
