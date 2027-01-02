# CamryPlay

给广汽丰田八代凯美瑞的先锋车机做的**CarPlay 接收端**，有线无线都行。装上以后，iPhone 的 CarPlay 直接显示在原车屏幕上，转向提示、歌名、方向盘按键也接到原车的仪表和 HUD。

> [!CAUTION]
> **这是个人学习研究项目，不是产品。** 没有质量保证，没有售后，不能用于商业用途。
> 安装会顶替车机里的「丰云悦享」，运行时会用到系统最高权限（root）。
> 动手前请先读完下面的[风险](#风险)，并按[安装文档](INSTALL.md)备份。装了就表示你自己承担全部后果。

> [!TIP]
> **[下载最新安装包（Releases）](https://github.com/towersip/camryplay/releases/latest)** · [查看白天和黑夜界面](UI.md)

![已连接（新版 UI）](screenshots/connected.png)

[新版 UI 预览](UI.md) · [安装文档](INSTALL.md) · [每个版本的功能](CHANGELOG.md) · [反馈问题](FEEDBACK.md) · [开发规范](CONTRIBUTING.md) · [授权协议](LICENSE)

## 风险

**安全**

- 行车时不要操作车机，不要因为调试分心。只在停好车以后安装、设置和测试。
- 导航提示可能晚、可能错、可能不出现。以路面标志和手机为准。

**车机**

- 装错、断电或者遇到没测过的系统版本，车机可能死机、重启、没有声音，严重时可能要去店里处理。
- 厂家或 4S 店可能因为改装拒绝保修，要不要装请先想清楚。
- 「丰云悦享」被顶替后，它的功能（车辆消息、驾驶评分等）和桌面上对应的卡片都不能用了。
- 要升级车机系统，建议先[恢复原车应用](INSTALL.md#恢复原车)。装着 CamryPlay 升级会怎样，没有测过。

**它会对车机做什么**

| 做的事 | 影响多久 |
|---|---|
| 通过原厂自带的服务执行写死的 root 命令：开热点、读鉴权芯片、截图等 | 用完就结束 |
| 改运行中的蓝牙服务的内存，让 iPhone 能接上 | 车机重启后还原 |
| 连接时临时改这台手机的蓝牙服务设定 | 手机转到 Wi-Fi 后改回；中途断电的，下次打开应用时改回 |
| 插上 iPhone 走有线时，把 USB 口临时切成设备 | 拔线或断开后切回 |
| 走有线时改运行中的连接管理服务的内存，免得误弹「不支持HUB」 | 车机重启后还原 |
| 打开「仪表音源名改为 CarPlay」或「屏蔽车机自带导航」时，投屏期间改仪表、地图服务的内存 | 断开投屏后还原 |
| 打开「仪表音源名改为 CarPlay」时，改原厂页面管理服务的内存，切到爱趣听就打开 CamryPlay | 关掉开关时还原，应用中途退出时断电后还原 |
| 打开「停用车机语音」「停用原厂爱趣听」「停用车机微信」时，停用对应的应用 | **一直有效**，卸载前要自己关掉 |
| 打开「屏蔽 4G 激活弹窗」时，把车机存的流量卡状态改成已激活（只影响弹不弹这一页，不会真的激活流量） | **一直有效**，卸载前要自己关掉 |
| 打开「屏蔽 4G 激活弹窗」时，加一条防火墙规则，不让车机查到流量卡状态的那台服务器（`ctms5g.com`） | 断电后失效，每次启动重新加，关掉开关时撤掉 |
| 「播报降音」改的是原厂的「导航混音」设置 | **一直有效**，可以在原厂设置里改回 |

它不写系统分区，不改系统文件，不放开机脚本。程序和数据都在应用自己的目录里，卸载时一起删掉。

**其他**

- 只支持 iPhone，不支持安卓和鸿蒙手机。
- 没有经过苹果的 MFi 认证，和苹果、丰田、广汽丰田、先锋、腾讯、高德都没有关系。
- 本项目免费。遇到付费出售安装包或代装的，和本项目无关，安装包也可能被动过手脚。

## 支持的车机

只为这一种车机写，别的车型装不上，或者装上也用不了。

| 项目 | 情况 |
|---|---|
| 车型 | 八代凯美瑞，先锋导航车机。819B（燃油）测得最多；813B（混动）做了适配，没有完整测过 |
| 系统 | Android 7.1.2，1280×720 |
| 车机版本 | 1.000145 测得最多。1.000062、1.000065、1.000132 只核对过蓝牙部分，其他功能可能有出入 |
| 手机 | iPhone，用数据线或无线 CarPlay |

## 核心功能

**连接**

- 无线 CarPlay：蓝牙握手后自动切到车机热点，手机上不用输密码
- 上电自动打开，自动连接上次的手机；插上 iPhone 自动走有线；可以保存多台手机、随时切换
- 连接过程分蓝牙、鉴权、Wi-Fi、画面四段显示用时，连不上时能看出卡在哪
- 用车机自带的苹果鉴权芯片，安装包里不带任何提取出来的证书或密钥

**画面和声音**

- 1280×720，30 或 60 帧，硬件解码
- 触摸操作，三档界面大小，白天黑夜跟随车灯
- 音乐、导航播报、Siri、CarPlay 电话，走原车的声道
- 三指下滑打开快捷面板，投屏时也能改设置、断开连接

**仪表和 HUD**

- 手机导航的转向、距离、路名显示到仪表和 HUD
- 按车速决定提前多远显示，也可以一直显示
- 仪表指南针跟着车头转（GPS 加车机陀螺仪）
- 仪表显示歌名和歌手，可选显示 CarPlay 名称、图标、专辑、歌词
- 可以屏蔽车机自带地图发到仪表和 HUD 的信息，免得互相覆盖

**方向盘**

- 上一首、下一首，可选双击暂停
- 语音键唤起 Siri，或者留给车机语音
- 电话键接听和挂断 CarPlay 电话
- 在「系统设置」里把「方向盘 MODE 键」设为「不拦截」「仅拦截」或「全屏/分屏」（全屏/分屏支持投屏触屏标定程序坞导航位，未标定时安全退回原生主屏键）

**排查问题**

- 车机状态自检、测试转向和测试曲目，不连手机也能试
- 日志页和手机端导出，手机扫码就能下载日志、截取车机画面

哪一版加了什么，见[每个版本的功能](CHANGELOG.md)。

### 还做不到的

- 在应用里配对和删除手机：要到车机的蓝牙设置里做
- HUD 上的箭头可能比仪表晚出来。实车上看到约 150 米才显示，看来是车自己定的
- 原厂桌面上的卡片不会显示 CarPlay 的内容

## 界面

左侧六个图标从上到下依次打开首页、导航 HUD、媒体与方控、显示画面、系统设置、连接与日志。已连接时，点首页的「进入投屏」打开全屏画面。

下图由当前应用在 1280×720 测试环境中渲染，手机、曲目、用时和车速均为示例。更多日夜界面和软件更新入口见 [UI 预览](UI.md)。

| 白天，未连接 | 连接中 |
|---|---|
| ![未连接](screenshots/idle-day.png) | ![连接中](screenshots/connecting.png) |
| **连接失败，直接写出原因** | **切换手机** |
| ![连接失败](screenshots/failed.png) | ![切换手机](screenshots/phones.png) |
| **导航** | **媒体** |
| ![导航](screenshots/navigation.png) | ![媒体](screenshots/media.png) |
| **系统设置** | **显示画面** |
| ![系统设置](screenshots/base.png) | ![显示画面](screenshots/display-day.png) |
| **HUD 测试** | **日志** |
| ![HUD 测试](screenshots/debug-hud.png) | ![日志](screenshots/logs.png) |

投屏时三指下滑可打开快捷面板。下图未连接真实手机，投屏背景为黑色。

![快捷面板](screenshots/quick.png)

## 安装

安装包在 **[Releases](https://github.com/towersip/camryplay/releases/latest)** 下载，每个版本都带更新说明与车机端在线升级清单（`latest.json`）。

完整步骤见 **[INSTALL.md](INSTALL.md)**，里面有备份、没有电脑时的办法、恢复原车和常见问题。大致过程：

1. 在车机的原厂调试菜单里打开 adb
2. 用数据线连上电脑，或者连一台安卓手机
3. **备份**原来的「丰云悦享」
4. 卸载「丰云悦享」，装上 CamryPlay
5. 重启车机
6. 在车机的蓝牙设置里和 iPhone 配对，再打开应用

## 自己编译

发版流程使用 JDK 17、Android SDK 36、NDK 28.2.13676358 和 Gradle 9.5.0。仓库没有附带 Gradle 启动脚本，请使用本机的 `gradle`。主机原生测试还需要 `cc` 和兼容的系统库。

```bash
# 跑测试，顺便把每一页界面画到 app/build/screens
gradle :app:testDebugUnitTest -PdebugPage=false

# 正式版，出来的安装包没有签名
gradle :app:assembleRelease -PdebugPage=false
```

装到车机前要用自己的密钥签名：

```bash
zipalign -p 4 app/build/outputs/apk/release/app-release-unsigned.apk aligned.apk
apksigner sign --ks 你的密钥.jks --v4-signing-enabled false --out CamryPlay.apk aligned.apk
```

安装包名必须是 `com.gtmc.app.fengyunyx.b819`。车机只允许安装名单里的应用，换成别的名字会被系统拒绝。

| 目录 | 内容 |
|---|---|
| `app/src/main/java/com/camry/play` | 应用主体：蓝牙、热点、音视频、仪表、按键 |
| `app/src/main/java/com/camry/play/carplay` | CarPlay 协议：iAP2、配对、AirPlay 接收 |
| `app/src/main/java/com/camry/play/ui` | 界面 |
| `app/src/main/jni` | 几个很小的 C 程序：DHCP、加解密转接、内存修补 |
| `app/src/stubs` | 车机类库的空壳，只在编译时用 |
| `tools/probe.sh` | 只读的车机探测脚本 |

想改代码、提 Pull Request，先读[开发规范](CONTRIBUTING.md)。

## 授权协议

[PolyForm Noncommercial License 1.0.0](LICENSE)，以英文原文为准。大意：

- **可以**：个人学习、研究、试验，修改代码，在非商业前提下转发
- **不可以**：任何商业用途，包括出售安装包、收费代装、预装在出售的设备里、放进收费的软件或服务
- 转发时要带上 [LICENSE](LICENSE) 和 [NOTICE](NOTICE)

因为禁止商用，它不是严格意义上的「开源许可证」，准确的说法是源码公开、仅限非商业使用。

## 反馈问题

遇到问题，请打开调试模式，重现一次，再提 [Issue](https://github.com/camryplay/camryplay/issues)。**详细的问题描述和日志必填**，视频或图片可选。手机怎么连车机 Wi-Fi、怎么下载日志、Issue 怎么写，见 **[FEEDBACK.md](FEEDBACK.md)**。

日志里有手机名、蓝牙地址、路名这类信息，提交前先删掉。

## 开源项目与致谢

本项目基于开源/源码公开项目二次开发，车机端保持**零第三方 UI/网络运行时依赖**（仅打包 Kotlin 标准库，加解密与音频编解码动态加载车机系统自带库）。向以下项目与社区致谢：

### 上游与参考项目
- **[CamryPlay（上游原项目）](https://github.com/camryplay/camryplay)** — 本仓库核心代码基础（CarPlay 有线/无线协议栈、先锋车机仪表/HUD/方控/蓝牙/USB 适配，PolyForm Noncommercial License 1.0.0）
- **[DiPlay for Camry](https://github.com/ppxpp/DiPlay-for-Camry)** — 在线升级（OTA）架构、清单规范、局域网/热点传包升级与八代凯美瑞适配参考
- **[DiPlay](https://github.com/shihabal3amri/DiPlay)** — DiPlay 上游项目

### 运行时与系统动态库
- **[Kotlin Standard Library](https://github.com/JetBrains/kotlin)**（Apache License 2.0）— 唯一打包进 APK 的语言标准库
- **[libopus](https://github.com/xiph/opus)**（BSD-3-Clause）— 运行时动态加载车机系统自带 `/system/lib/libopus.so`，用于 CarPlay 通话与 Siri 语音编解码
- **[OpenSSL](https://github.com/openssl/openssl) / [BoringSSL](https://boringssl.googlesource.com/boringssl/)** — 运行时动态加载车机系统自带 `libcrypto.so`，用于配对与加密通道运算

### 构建与自动化测试工具（不打入安装包）
- **[Gradle](https://github.com/gradle/gradle)**（Apache License 2.0）— 项目构建系统
- **[JUnit 4](https://github.com/junit-team/junit4)**（EPL-1.0）— 单元测试框架
- **[Robolectric](https://github.com/robolectric/robolectric)**（MIT / Apache-2.0）— 离线 1280×720 界面渲染与端到端交互测试

### 社区贡献者
- 感谢帮忙在实车上测试、录视频、发日志的车友。
- 感谢以下朋友的帮助，排名不分先后：
  - [@Radishsss](https://github.com/Radishsss)
  - 去哪
  - 周柏豪
  - Mirai
