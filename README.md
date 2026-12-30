# 鸟瘾闹钟

每次响铃，鸟瘾闹钟都会从手机里的音库随机选一段鸟鸣。醒来时，看看今天是哪只鸟叫醒了你。想自己猜一猜，也可以开启「认鸟挑战」，先听声音，再看鸟名。

这是基于 [ylmyg/bird_alarm](https://github.com/ylmyg/bird_alarm) 开发的个人分支，使用 Kotlin 和 Jetpack Compose，适用于 Android 8.0 及以上版本。

## 应用特色

### 每次随机选一段鸟鸣

应用内置了 10 种鸟的录音，安装后就能离线使用。你可能听到四声杜鹃、大杜鹃、蛇雕、中华鹧鸪、强脚树莺、远东树莺、大山雀、笑翠鸟、绿啸冠鸫或噪鹃。

- **闹铃渐响**默认用 30 秒逐渐升到设定音量。可以改为 10 秒或 60 秒，也可以关闭。
- **清晨鸟鸣合唱**让一只鸟先开口，随后再加入其他鸟的叫声，最多能同时听到三种鸟。
- **认鸟挑战**会暂时隐藏响铃页面和通知里的鸟名，给出三个选项。随时可以关闭闹钟或贪睡。开启挑战后，合唱会自动关闭。

### 按所在地和季节选鸟

选择城市，或允许应用跟随手机的大致位置。应用会向 iNaturalist 查询周围 100 公里内全年的观鸟记录，按月份保存在手机上。使用手机定位时，经纬度保留一位小数后再发送。

开启「按所在地和季节选鸟」后，闹钟会优先播放音库里当地当月有记录的鸟种。没有匹配的录音时，就从全部可用录音中随机选择。响铃时无需联网。

想多听几种附近的鸟，可以进入「当地鸟鸣」，逐种下载、全部下载，或选择「随机下载」并指定数量。批量下载可以在后台继续，通知栏会显示进度。中断后，点击「继续上次下载」就能接着下载剩余鸟种。

### 扩充音库与每日一鸟

在音库里输入中文名、英文名或学名，就能搜索本地名录。想找特定地区的录音，可以用 xeno-canto 高级查询。下载完成后，录音会自动加入闹钟的随机选择范围。

也可以从手机导入音频。应用会保存一份副本，你可以为它补充录音者、来源链接和许可协议。

「每日一鸟」每天介绍一种鸟，配有照片，可以试听或下载它的叫声。

### 刚睡醒时怎么操作

在全屏响铃页面的任意位置，**上滑关闭闹钟，下滑贪睡 5 分钟**。关闭时有一次长震，贪睡时有三次短震。也可以直接点击屏幕上的按钮。

提前醒了，可以在响铃前 10 分钟出现的倒计时通知里选择「跳过本次」。贪睡期间也能从通知里提前结束贪睡。

手机夜间重启后，即使还没有首次解锁，应用也能重新安排闹钟，到点播放内置鸟鸣。

### 重复规则与光闹钟

| 重复规则 | 什么时候响铃 |
| --- | --- |
| 自定义 | 按选中的星期响铃。双击任意一天可以全选或清空 |
| 工作日 | 按中国节假日安排响铃，调休补班日照常响，周末休息日和法定节假日不响 |
| 节假日 | 周末和法定节假日响铃，调休补班日休息 |
| 课表 | 配合 Cadence，分别设置有早八和没有早八的起床时间。更新失败时沿用已知日期的课表，缺少记录的工作日按早八时间响铃 |

使用光闹钟时，可以在设置里开启「联动 HA 光闹钟」，再为每个闹钟单独设置提前亮灯的时间。应用通过 Webhook 把亮灯计划发送给 Home Assistant。使用早鸟派光闹钟（Ulight）并填写绑定 ID 后，Home Assistant 离线时，支持的手机还可以通过蓝牙直接写入计划。

## 初次使用

1. 跟随引导检查通知、全屏通知、精确闹钟和后台运行权限。以后可以在「设置 → 权限自检」中重新检查。
2. 想在线查询录音，登录 [xeno-canto 账户页](https://xeno-canto.org/account)，复制 API Key，填入引导页或「设置 → xeno-canto API Key」。使用内置鸟鸣、搜索本地名录和导入音频都可以跳过这一步。
3. 想听附近的鸟，可以选择所在地并下载当地鸟鸣。稍后也可以从「设置 → 重新进入引导」补充设置。
4. 在「闹钟」页面添加闹钟，选好时间和重复规则，保存后查看下次响铃时间。

在「设置 → 测试闹钟」中点击「运行」，锁定屏幕，10 秒后即可检查响铃页面、音量和手势。试响会直接启动响铃服务。要确认系统能按时唤醒手机，可以另外设置一个几分钟后响铃的闹钟，锁屏等待。

## 开发者构建

准备 JDK 17 和 Android SDK 37。项目的 `minSdk` 为 26，`targetSdk` 为 36。

构建前，将以下两个仓库放在同一父目录下。[settings.gradle.kts](settings.gradle.kts) 会向上查找设计库。

- `bird_alarm` 为本项目。
- `coloros-ui-kit/android` 提供界面组件。

在本项目根目录执行以下命令构建通用 APK。

```bash
./gradlew :app:assembleRelease
```

Windows PowerShell 下使用仓库自带的 Gradle Wrapper。

```powershell
$env:JAVA_TOOL_OPTIONS = '-Djdk.net.unixdomain.tmpdir=C:\Windows\Temp'
.\gradlew.bat :app:assembleRelease
```

生成的安装包位于 `app/build/outputs/apk/release/app-release.apk`。当前 [Release 配置](app/build.gradle.kts) 使用本机的调试签名。覆盖安装需要与已安装版本使用相同的签名。

## 更新记录

### 2026-12-30 · 2.1.1

- 后台暂时读不到课表时，保留已知日期的响铃和亮灯时间。
- 在亮灯前 15 分钟和 4 分钟复查光闹钟计划，给蓝牙直连留出时间。

### 2026-12-30 · [2.1](https://github.com/ErikaAlk/bird_alarm/releases/tag/v2.1)

- 发布 Android 通用安装包，支持 Android 8.0 及以上版本。
- 从 1.4.0 升级的用户可以在「设置」中开启「清晨鸟鸣合唱」或「认鸟挑战」，也可以按所在地和季节选鸟。

### 2026-12-29 · 2.0.7

- 重新编写响铃服务、播放器和录音转码。录音无法读取时，仍会播放系统闹铃。
- 换上新的应用图标，薄荷绿底色上是一只白色小鸟。关于页和「每日一鸟」的占位插图使用同一只鸟。
- 「云端备份」会把较大的备份分段上传，音库超过 100 MB 也能备份到 Cloudflare 代理的服务器。
- 鸟种名录更新到 IOC World Bird List 15.2。
- 源代码采用 Apache License 2.0。

### 2026-12-28 · 2.0.6

- 切换页面的动画还在播放时，可以直接侧滑返回。
- 「当地鸟鸣」支持后台批量下载、随机下载和继续上次下载。
- 录音可用性检查结果保存在手机上，减少重复查询。
- 「云端备份」把加密后的数据保存到自己的 WebDAV 服务器，支持每日自动备份和历史恢复。说明见 [cloud-backup](cloud-backup/README.md)。

## 数据来源与致谢

感谢 **ylmyg** 创作了最初的[鸟瘾闹钟](https://github.com/ylmyg/bird_alarm)。

感谢 [xeno-canto](https://xeno-canto.org/) 和 [iNaturalist](https://www.inaturalist.org/)，也感谢在这两个平台上分享鸟鸣录音、观鸟记录和照片的每一位鸟友。

- 内置录音来自 [xeno-canto](https://xeno-canto.org/)。在「设置 → 关于鸟瘾闹钟 → 内置鸟鸣」里点击鸟名，可以查看录音者和许可协议。各条录音的来源也列在 [BirdAlarmAssets.kt](app/src/main/kotlin/com/birdalarm/bird_alarm/BirdAlarmAssets.kt) 中。
- 「每日一鸟」的照片来自 iNaturalist 和 Wikimedia Commons，卡片上标有作者和许可协议。
- 鸟种名录由 [IOC World Bird List 15.2](https://www.worldbirdnames.org/) 的多语言名录生成，按 [CC BY 3.0](https://creativecommons.org/licenses/by/3.0/) 授权使用，只保留学名、中文名和英文名。生成工具是 [update_names.py](tools/update_names.py)。当地观鸟记录来自 iNaturalist。
- 内置城市坐标来自 GeoNames，按 CC BY 4.0 授权使用。城市搜索使用 Open-Meteo，节假日与调休数据来自 timor.tech。

## 许可

Copyright 2026 ErikaAlk

本仓库当前版本的源代码和应用图标按 [Apache License 2.0](LICENSE) 授权。

以下内容由各自的权利人授权，使用时遵守对应的许可协议：

- `app/src/main/assets/sounds` 中的录音采用 CC BY-NC-SA 4.0 或 CC BY-NC-ND 4.0，均不允许商业使用。每条录音的录音者和许可协议列在 [BirdAlarmAssets.kt](app/src/main/kotlin/com/birdalarm/bird_alarm/BirdAlarmAssets.kt) 中。
- `app/src/main/assets/data` 中的鸟种名录采用 CC BY 3.0，城市坐标采用 CC BY 4.0。

Git 历史中的早期版本包含 [ylmyg/bird_alarm](https://github.com/ylmyg/bird_alarm) 的代码和素材，权利归原作者所有，不在本许可证的授权范围内。
