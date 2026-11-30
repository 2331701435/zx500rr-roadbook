# 500RR 路书

## Android 0.7.5

将安卓手机上的高德摩托导航画面共享到 2025 款 ZX500RR 原车仪表。支持系统屏幕共享，以及已授权 root 手机的快捷投屏与关闭物理面板。APK 同时包含 LSPosed 模块。

[下载 Android 0.7.5 测试 APK](https://github.com/2331701435/zx500rr-roadbook/releases/download/v0.7.5/ZX500RR-Android-LSPosed-0.7.5.apk) · [源码和测试](tools/ZX500RRAndroid)

安装包 SHA-256 为 `e12c9942b59905659664b066eca6ee0a0b5a53bc04a9eb54342f68f208a9e033`。包名为 `dev.zx500rr.test`，版本代码为 12。

### 高德投屏

从高德点「500RR 投屏」磁贴，首次可选「固定横屏」。允许悬浮窗后，手机竖放时仍请求横屏，长按磁贴可改方向。采用 root 共享时，可等路书自动关闭物理面板再把手机放入口袋。手机真正锁屏时，仪表显示暂停画面；解锁后点「继续共享」。[操作与测试范围](results/ANDROID_500RR_075.md)

### GPS 测速仪

连接仪表后，在首页点「GPS 测速仪 → 发送车速到仪表」并允许精确位置。手机锁屏后仍通过前台定位服务向仪表发送速度。离车时可点「仅在手机预览」。保留了原有高德投屏功能。[使用方法及模拟仪表实测](results/ANDROID_500RR_074.md)

### 从源码构建

准备 Python 3.10 或更新版本、JDK 17、Android SDK Platform 36 和 Build Tools 36.0.0。从仓库根目录执行以下命令。

```sh
python tools/ZX500RRAndroid/build.py --out build/ZX500RR-Android-LSPosed-0.7.5.apk
```

首次构建会下载并校验固定版本的 libxposed API，且在本机创建测试签名。覆盖安装需使用与手机上现有安装包相同的签名。测试目录中的 AnnexBStreamTest 接受 [211 字节的 H.264 初始帧样本](evidence/video/initial_video.h264) 作为第一个参数。
