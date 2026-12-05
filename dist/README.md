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
BAD227EA705FEFF1E4D3478AD451C87D15F28E30362D95FCFF2E04FC7139E3AA  DualPhoneFPV-controller-compat-1.1.apk
3E2A9806F75DD0E738456ECC986DCF2ECB285573AA92DF90D59E66C7612BA363  DualPhoneFPV-controller-modern-1.1.apk
878994960CCB24FDE5699D4F802810608208B288D326EA26C72E6E104704BF92  DualPhoneFPV-source-compat-1.1.apk
4ED39EF5F5EF7F38334A7A99A2A5F287E14CBCB1B81CE7765D18214237B217D1  DualPhoneFPV-source-modern-1.1.apk
```
