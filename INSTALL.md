# 安装 CamryPlay

> [!CAUTION]
> 本项目只用于个人学习研究，不能商用，没有质量保证和售后。
> 安装会顶替车机里的「丰云悦享」。操作有风险，后果自己承担。先读完[风险说明](README.md#风险)和本文，再动手。
> **全程停好车操作，不要在行驶中安装或调试。**

一句话流程：打开车机 adb → 连电脑 → **备份** → 卸载「丰云悦享」 → 安装 CamryPlay → 重启车机 → 配对 iPhone。

- [准备](#准备)
- [第 1 步：打开车机的 adb](#第-1-步打开车机的-adb)
- [第 2 步：连上电脑](#第-2-步连上电脑)
- [第 3 步：备份](#第-3-步备份)
- [第 4 步：用 CamryPlay 替换「丰云悦享」](#第-4-步用-camryplay-替换丰云悦享)
- [第 5 步：重启车机](#第-5-步重启车机)
- [第 6 步：连接 iPhone](#第-6-步连接-iphone)
- [没有电脑：用安卓手机代替](#没有电脑用安卓手机代替)
- [更新版本](#更新版本)
- [恢复原车](#恢复原车)
- [常见问题](#常见问题)

## 准备

| 东西 | 说明 |
|---|---|
| 八代凯美瑞，先锋导航车机 | 支持哪些见 [README](README.md#支持的车机) |
| 双头 USB-A 数据线（公对公） | 要能传数据，只能充电的线不行 |
| 一台电脑 | Windows、macOS、Linux 都行。没有电脑看[这里](#没有电脑用安卓手机代替) |
| adb | 谷歌官方的 [Platform Tools](https://developer.android.com/tools/releases/platform-tools)，解压就能用 |
| CamryPlay 安装包 | 在 [Releases](https://github.com/camryplay/camryplay/releases/latest) 下载 `CamryPlay-版本号.apk`，或者自己编译。别处来的可能被动过手脚 |
| iPhone | 支持无线 CarPlay |

下面的命令都在 Platform Tools 解压出来的文件夹里运行，备份的文件也会存在这里。Windows 的 PowerShell 和 macOS、Linux 要把 `adb` 写成 `./adb`。

**动手前检查一遍：**

- [ ] 车停好了，电瓶电量正常，安装途中不会断电
- [ ] 数据线确认能传数据
- [ ] 知道自己的车机版本（设置 → 系统 → 系统信息 → 软件版本）
- [ ] 读完了[恢复原车](#恢复原车)，知道怎么退回去

## 第 1 步：打开车机的 adb

adb 的开关在原厂的调试菜单里：

1. 打开车机的 **设置 → 系统 → 系统信息**。
2. 在「**蓝牙地址**」那一行**连点 10 次**，会出来一个输入密码的页面。
3. 按车机版本输入密码：

   | 车机版本 | 密码 |
   |---|---|
   | 1.000145 及以上 | `pioneerdbmenudbg` |
   | 低于 1.000145 | `piodevelopdbg` |

   提示密码错就换另一个试。

4. 在列表里找到 **ADB On USB**，打开它。

> [!WARNING]
> 这个菜单是给厂家调试用的，**除了 ADB On USB，别的都不要点**。有些选项是日文的，里面有清日志、改时间、强制重启、改启动方式这一类。

车机每次重启后 adb 都会关掉。菜单里如果显示是开着的，但电脑连不上，**先关掉再打开一次**。

## 第 2 步：连上电脑

先在车机上打开 ADB On USB，**再**用数据线把车上能读 U 盘的那个 USB 口和电脑连起来。然后运行：

```bash
adb devices
```

看到一行编号后面跟着 `device` 就是连上了：

```text
List of devices attached
xxxxxxxxxxxxxxxx	device
```

再核对一下是不是支持的车机：

```bash
adb shell getprop ro.product.version
adb shell getprop sysdconf.com.ProductType
```

第一行应该是 `1.000145_5` 这样的版本号，第二行是 `819B`（燃油）或 `813B`（混动）。**不是这两种就到此为止，不要继续装。**

## 第 3 步：备份

**不要跳过。** 「丰云悦享」删掉以后不一定还能下载到。

### 必做：备份「丰云悦享」

先查它在哪：

```bash
adb shell pm path com.gtmc.app.fengyunyx.b819
```

没动过的车机会显示 `package:/data/app/FengYunYX.apk`。把 `package:` 后面的路径拷到电脑上：

```bash
adb pull /data/app/FengYunYX.apk FengYunYX.apk
```

车机的系统分区里还有一份出厂副本，一起拷出来：

```bash
adb pull /system/FengYunYX/FengYunYX.apk FengYunYX-factory.apk
```

> 如果第一条命令显示的不是 `FengYunYX.apk`，说明这个位置已经装过别的程序，拷出来的不是原厂应用。这时以 `/system/FengYunYX/` 里那份为准。

### 必做：确认备份是好的

比较车机上和电脑上的校验值，两边要**完全一样**：

```bash
adb shell md5sum /data/app/FengYunYX.apk
```

| 电脑系统 | 命令 |
|---|---|
| Windows | `certutil -hashfile FengYunYX.apk MD5` |
| macOS | `md5 FengYunYX.apk` |
| Linux | `md5sum FengYunYX.apk` |

文件大小在 20 MB 左右。把它再存一份到网盘或 U 盘，不要只放在这台电脑上。

「丰云悦享」的登录状态不在备份里，恢复以后要重新登录。

### 可选：多备份一些

想留得更全，可以把高德、腾讯地图、爱趣听、微信、语音这些应用也拷出来，一共约 500 MB。CamryPlay 不会改动它们的安装包，不备份也能装。

macOS 和 Linux（Windows 可以用 Git Bash）：

```bash
mkdir -p camry-backup
adb shell pm list packages -f > camry-backup/packages.txt
adb shell pm list packages -f -3 | tr -d '\r' | sed 's/^package://' | while IFS= read -r line; do
  adb pull "${line%=*}" "camry-backup/${line##*=}.apk" </dev/null
done
```

Git Bash 会改写 `/data` 开头的路径，要先运行 `export MSYS_NO_PATHCONV=1`。

想把车机存储里的文件也留一份（台架上约 460 MB）：

```bash
adb pull /sdcard/ camry-backup/sdcard
```

备份里可能有蓝牙地址、账号这类个人信息，**不要发到网上**。

## 第 4 步：用 CamryPlay 替换「丰云悦享」

车机只允许安装名单里的应用，所以 CamryPlay 用了「丰云悦享」的包名。两者签名不同，不能直接盖上去装，要先卸载原来的。

**1. 再确认一次备份已经做好，** 然后卸载：

```bash
adb uninstall com.gtmc.app.fengyunyx.b819
```

**2. 安装**（文件名换成你下载的那个）：

```bash
adb install CamryPlay-0.2.16.apk
```

两条命令都显示 `Success` 就行了。

> **以前装过别的 CarPlay 应用的**：卸载前先在那个应用和车机设置里把**车机热点关掉、Wi-Fi 打开**。不然车机每次上电会自己开热点，把 CarPlay 挤断。

**不用另外换「爱趣听」。** 如果它和 CarPlay 抢着放歌，点 CamryPlay 左侧的齿轮图标，在「系统设置」里打开「停用原厂爱趣听」。

## 第 5 步：重启车机

装完要真正重启一次。熄火再上电不算：这台车机平时上电是恢复上次的状态，不是重新开机。

```bash
adb reboot
```

屏幕会黑一会儿，中途可能花一下，等它自己回到桌面。然后点桌面上原来「丰云悦享」的位置，打开的就是 CamryPlay。打不开的话，照第 1 步再打开 adb，用命令打开：

```bash
adb shell am start -n com.gtmc.app.fengyunyx.b819/com.camry.play.MainActivity
```

重启后 adb 是关的，正常使用不需要它。以后要用，照第 1 步再打开。

## 第 6 步：连接 iPhone

**先检查：**

- 车机：Wi-Fi 打开，蓝牙打开，**车机热点关闭**
- iPhone：Wi-Fi 打开，蓝牙打开，**个人热点关闭**

**再配对：**

配对在车机自己的蓝牙设置里做。点 CamryPlay 首页的「配对」，或点「切换手机」里的「配对新手机」，都能打开蓝牙设置。

1. 打开车机的 **设置 → 蓝牙**，停在这一页。
2. 在 iPhone 的「设置 → 蓝牙」里点车机的名称，出厂默认是 `Car MultiMedia`。
3. 两边的配对码一样，就都点确认。以前配对过的手机不用再配。
4. 打开 CamryPlay，等它自动连接。没动静就点「立即连接」，连接失败后可点「重新连接」。
5. iPhone 问要不要使用 CarPlay 时，点允许。
6. 等画面出来。第一次可能要等几十秒，以后会快很多。

![连接中](screenshots/connecting.png)

以后上电会自动打开、自动连接。不想要的话，点左侧齿轮进入「系统设置」，关掉「开机自启」和「自动连接」。

**投屏时：**

- 三根手指一起往下滑，打开快捷面板
- 如果打开了「投屏时断开蓝牙」，出画面后会断开原厂蓝牙电话连接，避免来电页面盖住 CarPlay

**装好了的样子：**

- [ ] CarPlay 画面正常，能触摸
- [ ] 音乐和导航播报有声音
- [ ] 能叫出 Siri，说话听得到
- [ ] 方向盘左右键能切歌
- [ ] 手机导航时，快到路口仪表和 HUD 有转向箭头

## 没有电脑：用安卓手机代替

用一台安卓手机当电脑，过程一样，只是命令变成点按钮：

1. 手机上装一个 adb 工具。车友用得多的是「**甲壳虫 ADB 助手**」。
2. 双头 USB-A 线一头插车机，另一头经 USB-A 转 Type-C 的转接头（OTG）插安卓手机。
3. 照[第 1 步](#第-1-步打开车机的-adb)打开车机的 adb，再插手机，允许它访问 USB 设备。
4. 在工具的应用列表里找到「丰云悦享」，先**导出安装包**备份，再**卸载**。卸载时不要选保留数据。
5. 把 CamryPlay 安装包放到手机里，用工具安装到车机。
6. 从[第 5 步](#第-5-步重启车机)接着做。

这个办法来自车友的经验，我们没有逐步试过，按钮名称以工具为准。iPhone 不能用来安装。

工具里如果有命令行，前面的 `adb shell` 命令去掉 `adb shell` 就能用。

## 更新版本

新版直接盖上去装，设置和配对都会保留：

```bash
adb install -r CamryPlay-新版本.apk
```

- 装完也要[重启车机](#第-5-步重启车机)。
- 退回旧版要加 `-d`：`adb install -r -d CamryPlay-旧版本.apk`。
- 签名不同的安装包（比如自己编译的）盖不上去，要先卸载，设置会清空。

## 恢复原车

**1. 先在 CamryPlay 里还原设置**

- 在「系统设置」里关掉「停用车机语音」「停用原厂爱趣听」和「停用车机微信」。**这一步不做，卸载后它们还是停用的。**
- 在同一页关掉「屏蔽 4G 激活弹窗」。不关的话，卸载后车机也不再提醒激活 4G 流量。
- 断开 CarPlay 连接。
- 需要的话，在原厂的声音设置里把「导航混音」改回你原来的选择。

**2. 卸载 CamryPlay，装回原厂应用**

```bash
adb uninstall com.gtmc.app.fengyunyx.b819
adb install FengYunYX.apk
```

没有备份，就用车机里的出厂副本：

```bash
adb pull /system/FengYunYX/FengYunYX.apk FengYunYX.apk
```

**3. 重启车机**

```bash
adb reboot
```

重启途中屏幕可能会花一下，等它自己起来。

**4. 已经卸载了才想起来有应用还停用着**，用这两条恢复：

```bash
adb shell pm enable com.tencent.wecarspeech
adb shell pm enable com.tencent.wecarflow
```

> 恢复的步骤是按车机的实际情况写的，但整套流程还没有在车上完整走过一遍。

## 常见问题

**装不上**

| 现象 | 怎么办 |
|---|---|
| `adb devices` 里什么都没有 | 调试菜单里把 ADB On USB 关掉再打开；换能传数据的线；换车上另一个 USB 口 |
| 显示 `unauthorized` | 看车机屏幕上有没有询问，点允许 |
| 车机弹出「不支持 HUB」 | 拔线，关掉弹窗，先打开 ADB On USB，再插线 |
| `INSTALL_FAILED_UPDATE_INCOMPATIBLE` | 原来的应用还在，先做卸载那一步 |
| `INSTALL_FAILED_VERSION_DOWNGRADE` | 装的比现有版本旧，加 `-d` |

**连不上**

| 现象 | 怎么办 |
|---|---|
| 提示「手机没有连上车机热点」 | iPhone 打开 Wi-Fi、关掉个人热点；手机连着行车记录仪之类的 Wi-Fi 时先断开；再不行就在手机的 Wi-Fi 里手动选界面上提示的那个热点 |
| 提示「手机连上了热点，但没有开始投屏」 | iPhone 上关掉再打开蓝牙，然后点「重新连接」 |
| 提示「车机热点没起来」 | 车机设置里打开 Wi-Fi、关掉热点，再试；不行就重启车机 |
| 上电后半分钟左右投屏自己断了 | 车机设置里关掉热点、打开 Wi-Fi，再重启车机 |
| 一直连不上 | 依次试：重启 iPhone；重启车机；在 iPhone 和车机的蓝牙设置里都删掉对方，重新配对 |
| 更新后上电打不开应用 | 重新装一次，再用应用里的按钮重启车机 |

**用着不对**

| 现象 | 怎么办 |
|---|---|
| 来电时 CarPlay 没有接听按钮 | 重启 iPhone，有时要重启两次 |
| 来电时原厂电话页面盖住了 CarPlay | 在「系统设置」里打开「投屏时断开蓝牙」 |
| 仪表的转向一闪一闪，或者显示的是车机地图的 | 「导航」页打开「屏蔽车机导航」 |
| 仪表有转向，HUD 没有 | HUD 看来要到约 150 米才显示，再近一些看看 |
| 声音断断续续 | 在「系统设置」里把「热点频段」设为 5 GHz，也可以打开「停用车机语音」来减少处理器占用 |

**反馈问题**

上面都解决不了，就带上日志提 Issue。怎么打开调试模式、连车机 Wi-Fi、下载日志、提交，见 **[反馈问题](FEEDBACK.md)**。
