# 500RR 路书

## 最新测试版 · Android 0.7.6

[下载 0.7.6 APK](https://github.com/2331701435/zx500rr-roadbook/blob/a2c131176fd0921189a409e49599de0e999ea9ae/results/ZX500RR-Android-LSPosed-0.7.6.apk)（在 GitHub 文件页点 Download raw file） · [0.7.6 源码](https://github.com/2331701435/zx500rr-roadbook/tree/release/android-0.7.6)

点「500RR 投屏」直接进入投屏；确认横屏且发出首帧后等 5 秒关闭手机面板。投屏时锁定横屏，停止后恢复原旋转模式。已通过构建和旋转逻辑测试，尚未在真实仪表验证。

0.7.6 使用新签名，不能覆盖 0.7.5；卸载旧版会清除应用内设置和连接记录。请先记录要保留的信息。SHA-256：`1442d02d156c6fad8415fc918450a892bb236d7150ba98aa2bbfe2fb1baf4177`。

## 历史版本 · Android 0.7.2

将安卓手机上的高德摩托导航画面共享到 2025 款 ZX500RR 原车仪表。支持系统屏幕共享，以及已授权 root 手机的快捷投屏与关闭物理面板。APK 同时包含 LSPosed 模块。

[下载 Android 0.7.2 测试 APK](https://github.com/2331701435/carwithin-500rr/releases/download/v0.7.2/ZX500RR-Android-LSPosed-0.7.2.apk) · [源码和测试](tools/ZX500RRAndroid)

安装包 SHA-256 为 `200828cbc458c70ccac43c6a68afa1a4fd562d70e6e863c742434e0bd1869c9f`。包名为 `dev.zx500rr.test`，版本代码为 9。

### 车旁测试

停车开启仪表投屏，手机连接仪表网络后，在路书里点「使用已连的仪表 Wi-Fi」，核对网络并点「使用此 Wi-Fi」。进入「展开地图、GPX 与测试工具」→「发送动态测试图」。需要配对时可从「查找并连接仪表」选择自己的仪表。连接各阶段保存在「查看连接记录」。

看到测试图持续变化后，停止测试，在高德选择摩托路线并开始导航。已启用 root 一键共享并添加快捷开关的手机，可下拉点「500RR 投屏」。

0.7.2 已在没有默认网关的 Android 15 模拟链路上完成两条 TCP 通道的握手，接收端解出 18 帧不同的 800×400 画面。原车的持续导航显示仍待现场验证。[模拟仪表验证数据](results/ANDROID_072_GATEWAY_EMULATOR_VERIFICATION.json)

### 从源码构建

准备 Python 3.10 或更新版本、JDK 17、Android SDK Platform 36 和 Build Tools 36.0.0。从仓库根目录执行以下命令。

```sh
python tools/ZX500RRAndroid/build.py --out build/ZX500RR-Android-LSPosed-0.7.2.apk
```

首次构建会下载并校验固定版本的 libxposed API，且在本机创建测试签名。覆盖安装需使用与手机上现有安装包相同的签名。测试目录中的 AnnexBStreamTest 接受 [211 字节的 H.264 初始帧样本](evidence/video/initial_video.h264) 作为第一个参数。
