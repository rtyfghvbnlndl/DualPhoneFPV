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
384A9CCB09D53FBB9D66302B2150EEFCDC88B9742702855715246663DD3C250D  DualPhoneFPV-controller-compat-1.1.apk
3FF55EEEE3CB69A3D9B6CD9E60D3AB56014DC0B4A5633117E33FBD84A7C7B173  DualPhoneFPV-controller-modern-1.1.apk
45C1D6D31A956D441CD36D8E7B340ECFB89FCE1351829494C43B160E04A17AD3  DualPhoneFPV-source-compat-1.1.apk
72D529B6AF0504EA26F2A5848C5226A9F707049A835FAE86E2DD02DF7E82A87B  DualPhoneFPV-source-modern-1.1.apk
```
