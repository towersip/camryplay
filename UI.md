# CamryPlay 新版 UI 预览

基于 iOS 26 / 27 CarPlay（Liquid Glass）视觉语言重绘，专为八代凯美瑞先锋车机 **1280×720** 横屏打造。全程使用原生 Android View + 离线缓存 Canvas 绘制，**零第三方 UI 依赖**，支持**自动随车灯切换白天 / 黑夜**以及 **小 / 中 / 大** 三档等比缩放。

[返回主文档](README.md) · [下载最新版 APK（Releases）](https://github.com/towersip/camryplay/releases/latest) · [安装文档](INSTALL.md) · [更新日志](CHANGELOG.md)

## 设计与性能亮点

- **左侧 116dp 真实 CarPlay 纯图标窄 Dock**：顶部显示系统实时时钟与真实连接通道胶囊（`USB` / `5G` / `2.4G`），6 枚大号无文字苹果风 Squircle 应用图标，底部支持分屏首页与全屏投屏一键切换并留有底部安全边距。
- **首页分屏仪表盘**：左侧凯美瑞车头 + 矢量导航路线主视图大卡（含四段连接实时进度与一键进入投屏），右上 2×2 快捷入口，右下 Now Playing 实时曲目与方向盘/触控切歌卡片。
- **日夜双主题 + 三档等比缩放**：外观跟随原车大灯或手动切换；「界面大小（小 / 中 / 大）」同时作用于应用自身 UI（即时生效）与 CarPlay 投屏画面（重连生效）。
- **车机硬件级流畅渲染**：流光壁纸半分辨率离线缓存、英雄车头位图缓存、图标 `Shader` 与首页/顶栏视图复用，针对 i.MX6 + Vivante GC2000 大幅降低掉帧与内存分配。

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
| **显示画面（16:9 实时预览 · 白天）** | **系统设置与在线更新** |
| ![显示画面](screenshots/ui/display-day.png) | ![系统设置](screenshots/ui/settings.png) |

## 诊断日志与交互弹窗

| 连接与日志流 | 投屏中三指下滑快捷面板 |
|---|---|
| ![日志流](screenshots/ui/logs.png) | ![快捷面板](screenshots/ui/quick.png) |
| **多台 iPhone 切换面板** | **在线升级与手机传包面板** |
| ![切换手机](screenshots/ui/phones.png) | ![软件更新](screenshots/ui/update.png) |

---

> 所有截图均在 **1280×720（160 dpi，默认「中」号缩放）** 环境下由应用原生界面直接渲染采集，手机名、曲目与车速为示例数据。
