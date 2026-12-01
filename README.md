# 500RR 路书

## Android 0.7.7 候选源码

将安卓手机上的高德摩托导航画面共享到 2025 款 ZX500RR 原车仪表。支持系统屏幕共享，以及已授权 root 手机的快捷投屏与关闭物理面板。APK 同时包含 LSPosed 模块。

[下载现行 Android 0.7.6 测试 APK](https://github.com/2331701435/zx500rr-roadbook/releases/tag/v0.7.6) · [下载上一版 Android 0.7.5 测试 APK](https://github.com/2331701435/zx500rr-roadbook/releases/download/v0.7.5/ZX500RR-Android-LSPosed-0.7.5.apk) · [源码和测试](tools/ZX500RRAndroid)

已发布的 0.7.6 包名为 `dev.zx500rr.test`，版本代码为 13。SHA-256：`1442d02d156c6fad8415fc918450a892bb236d7150ba98aa2bbfe2fb1baf4177`。本次更换了测试签名，不能直接覆盖安装 0.7.5。卸载旧版会清除应用内设置和连接记录，请先记录需要保留的信息。

上一版安装包 SHA-256 为 `e12c9942b59905659664b066eca6ee0a0b5a53bc04a9eb54342f68f208a9e033`。包名为 `dev.zx500rr.test`，版本代码为 12。

### 高德投屏

在高德开始摩托导航后，点「500RR 投屏」磁贴。连接仪表后锁定手机横屏；确认横屏且已发送首帧后，等待 5 秒再关闭手机物理面板，仪表继续显示。投屏期间转动手机不应切回竖屏；停止投屏后恢复原旋转模式。磁贴的固定横屏不需要开启悬浮按钮，不受旧方向和延时选项影响。若系统不支持读取及锁定方向，或未确认横屏，不关闭面板。手机真正锁屏时仍暂停地图，解锁后点「继续共享」。本页手动投屏及其悬浮窗选项不变。

### 仪表兼容性

- 2025 款 500RR：沿用原有连接、握手与磁贴投屏，不更改横屏或关面板流程。
- 2026 款 500RR（实验）：手机先连接自己的仪表 Wi-Fi，再选「2026 款 500RR Wi-Fi（实验）」并核对确认。无网关时将实验地址限定在当前无线接口的直连网段。仍需通过 800×400 H.264 双通道握手；未做 Android 实车验证。[协议参考：CarWithin](https://github.com/xmz28/CarWithin/pull/83)
- 其他车型：未验证。即使同样使用 Wi-Fi，也可能需要独立的协议适配，不能仅凭端口或品牌判断。
- 独立 GPS 测速已移除；GPX 路书与地图导航所需的定位仍保留。

### 从源码构建

准备 Python 3.10 或更新版本、JDK 17、Android SDK Platform 36 和 Build Tools 36.0.0。从仓库根目录执行以下命令。

```sh
python tools/ZX500RRAndroid/build.py --out build/ZX500RR-Android-LSPosed-0.7.7.apk
```

首次构建会下载并校验固定版本的 libxposed API，且在本机创建测试签名。覆盖安装需使用与手机上现有安装包相同的签名。测试目录中的 AnnexBStreamTest 接受 [211 字节的 H.264 初始帧样本](evidence/video/initial_video.h264) 作为第一个参数。
