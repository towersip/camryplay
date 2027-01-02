# CamryPlay 新版 UI 预览

以下界面由 CamryPlay 在 **1280×720、160 dpi、默认「中」号** 的测试环境中渲染。手机名、连接用时、曲目、日志和设备 ID 均为示例数据。快捷面板下方的黑色区域在实车投屏时显示手机画面。

[返回主文档](README.md) · [下载最新版 APK（Releases）](https://github.com/towersip/camryplay/releases/latest) · [安装文档](INSTALL.md) · [更新日志](CHANGELOG.md)

## 从哪里进入

- **左侧图标**从上到下依次为首页、导航 HUD、媒体与方控、显示画面、系统设置、连接与日志。左上角的 `5G` 和 `2.4G` 表示车机热点频段，有线连接显示 `USB`。
- **首页**左侧可以连接、配对和切换手机。连接成功后点「进入投屏」。右上角有「软件更新」，右下角可以切歌或断开连接。
- **显示画面**可设置外观跟随车灯或固定为白天、黑夜。「界面缩放大小」有小、中、大三档。应用界面调整后即可预览，投屏画面在重连后生效。

---

## 首页分屏仪表盘（黑夜 / 白天）

| 黑夜 · 已连接 | 白天 · 已连接 |
|---|---|
| ![黑夜首页](screenshots/connected.png) | ![白天首页](screenshots/ui/home-day.png) |
| **黑夜 · 连接中（四段实时进度）** | **白天 · 等待接入** |
| ![连接中](screenshots/ui/home-run.png) | ![等待接入](screenshots/ui/home-idle-day.png) |

## 核心功能页

| 导航 HUD 与原车仪表预览 | 媒体与方向盘控制 |
|---|---|
| ![导航 HUD](screenshots/ui/navi.png) | ![媒体与方控](screenshots/ui/media.png) |
| **显示画面（白天）** | **系统设置（启动与连接）** |
| ![显示画面](screenshots/ui/display-day.png) | ![系统设置](screenshots/ui/settings.png) |

## 诊断日志与交互弹窗

| 连接与日志流 | 投屏中三指下滑快捷面板 |
|---|---|
| ![日志流](screenshots/ui/logs.png) | ![快捷面板](screenshots/ui/quick.png) |
| **切换手机** | **软件更新（右上角可进入手机传包）** |
| ![切换手机](screenshots/ui/phones.png) | ![软件更新](screenshots/ui/update.png) |

---

点左侧蓝色波形图标打开「连接与日志」。开启调试模式后可导出日志和截取车机画面，操作步骤见[反馈问题](FEEDBACK.md)。
