# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

`bird_alarm`（鸟瘾闹钟）是一个 Android 闹钟 App，用随机鸟鸣叫醒，可从 xeno-canto 下载鸟声。
**只针对 Android**。这是 [ErikaAlk](https://github.com/ErikaAlk/bird_alarm) 基于个人使用习惯对原作者项目的 fork，所有改动仅为自用。
**2.0（2026-09-26）起是纯 Kotlin + Jetpack Compose**，界面全走设计库 coloros-ui-kit；1.x 是 Flutter，已整体删除。

## 环境与命令

- 工具链和设计库同一代：Gradle 9.7.1 / AGP 9.4.1 / Kotlin 2.4.20 / Compose BOM 2026.09.00，compileSdk 37，**targetSdk 36**（见锁屏一节），minSdk 26。
  AGP 9 内置 Kotlin，app 模块不要 apply `org.jetbrains.kotlin.android`。升级跟着设计库一起升。
- **设计库经 includeBuild 接入**：`settings.gradle.kts` 逐级往上找 `coloros-ui-kit/android`，两个仓库要并排放在 `code/` 下。
  构建用的是**设计库主检出的工作树**，它切到哪个分支，这边就编进哪个分支的代码；别在设计库主检出里切分支做实验，另开 worktree。
- **Windows 上跑 Gradle 先设** `$env:JAVA_TOOL_OPTIONS='-Djdk.net.unixdomain.tmpdir=C:\Windows\Temp'`，否则 agent 的 shell 里报
  `Unable to establish loopback connection`。设了就能在 Windows 直接构建，不用再去 WSL（Flutter 时代的 WSL 构建路径作废）。
- `.\gradlew.bat :app:testDebugUnitTest`：JVM 单测（`app/src/test`）。排程与课表 / 节假日（`ScheduleTest`）、倒计时和文案、每日一鸟（`TextTest`）、
  照片查找与缓存（`BirdPhotosTest`）、响铃页手势与三种震法（`RingGestureTest`）、响铃抽鸟（`RingPoolTest`）、光闹钟蓝牙帧与亮灯计划（`LightClockTest`）。改了逻辑必跑。
- `.\gradlew.bat :app:assembleRelease`：日常装机的包，`app\build\outputs\apk\release\app-release.apk`（单个通用包，没有原生库，不用再按架构拆）。
  Windows 上改一处重新构建约 1 分钟。
- **release 一直用 debug 签名**（`app/build.gradle.kts` 写死），换签名就装不上旧版，只能卸载重装、闹钟和设置全丢。
- **versionCode 从 5041 起**：Flutter 版按架构拆包时 versionCode = 架构号 × 1000 + 版本号（手机上的 arm64 包是 2040），新版要比它大才能覆盖安装。
  之后每发一版加一。版本名只在 `app/build.gradle.kts`，关于页和设置页读 `BuildConfig.VERSION_NAME`，不用再手动同步。
- `install.ps1`（本地工具，在 `.gitignore` 里）：构建 + adb 覆盖安装 + 启动。
- 模拟器 `pixel9_api36` / `pixel9_api36_2`（见 `~\.claude\ENVIRONMENT.md`）。没装 Cadence 的那台读不到课表，课表规则走「按早八」兜底。

## 架构

`BirdApplication` 在首次解锁后的 `attachBaseContext()` 安装云端备份，早于业务读取设置；锁定启动完全跳过凭据加密存储与 WorkManager。进程在解锁前已经启动时，`BootReceiver` 的解锁分支和 `MainActivity` 会补齐初始化。恢复或取消恢复后等待 `Store.syncAfterRestore()` 完成实际闹钟重排，再清理恢复记录。模块与备份格式见 `cloud-backup/README.md`。

单 Activity + Compose 界面 + 原生闹钟引擎（沿用 1.x 的 Kotlin 引擎，没重写）。

- **引擎是闹钟的真正执行者**，App 关闭也能响：
  - `AlarmShared.kt`：排程工具函数（`armAlarmAt`、`armNextUpcoming`、「已守护」通知 id=`1011`）和 `AlarmControl`（界面对引擎的全部操作：`schedule`/`cancel`/`stopSound`/`snooze`/`test`/`editFadeIn`，Flutter 时代是 MethodChannel 的那一串方法）。
    排闹钟只用 `AlarmManager.setAlarmClock` + `setExactAndAllowWhileIdle`，**不挂前台服务**（整夜挂前台是耗电元凶）。
  - `BootReceiver.kt`：收 `LOCKED_BOOT_COMPLETED` / `BOOT_COMPLETED` / `MY_PACKAGE_REPLACED`，按 `upcoming_triggers` 补排最近一次（`armNextUpcoming`），
    `restoreSnooze` 用广播请求码 1005 恢复贪睡。正式闹钟和贪睡分别使用查看入口 1001、1018。只有系统下一次闹钟的时刻及入口均匹配且尚未到点时才复用。正式闹钟还要排除同刻的旧版贪睡。仅贪睡到点时保留后面的正式广播和倒计时。
    通知取消以当前等待投递的时刻为准，到点后仍可跳过或结束贪睡。正式闹钟还须核对整组来源 ID。保留广播时若来源发生变化，只刷新仍在显示的同一时刻的正式倒计时通知。
    通知受阻后返回应用时按当前队列和贪睡截止时间补发缺失的倒计时通知，不重新注册响铃广播。
    首次解锁前只用已存时刻。解锁后由 `refreshQueue` 补足 8 次，系统时间或时区变化也触发重算。正式响铃或跳过后剩余不超过 3 次就补足，使用 `goAsync` 等待排程完成。补足队列保留当前播放和贪睡，下一次未变时响铃中只更新时刻表。
    `upcoming_local_times` 和 `skipped_local_times` 分别保留排程和跳过记录的本地设定时间。换时区时只换算仍在队列中的来源和 `deferred_local_times` 中因换区暂时过期的来源，夏令时顺延后同刻触发的来源可以重新分开。重新排程或全部取消时清空暂存时刻。排程只读当前时区未来的跳过记录，保存时清理在所有时区均已过期的记录。贪睡使用绝对时刻。
    **重启后不解锁也能排、能响**（v2.0.3）：`BootReceiver` / `AlarmReceiver` / `AlarmSoundService` 标了 `directBootAware`，引擎 prefs 在设备加密存储（见下）。
    这三个组件和它们调到的代码**只能碰设备加密存储和 APK 里的东西**：`bird_alarm_app`、`filesDir`、`cacheDir` 解锁前都读不到（凭据加密存储），
    下载的鸟鸣也在那里，所以 `ringablePool()` 会跳过读不到的文件、只从内置的里抽。
    首次解锁后的 `BOOT_COMPLETED` 只负责补排，保留正在启动和已经播放的响铃服务。旧进程的响铃记录由 `BirdApplication.onCreate` 处理。
    **解锁前没有全屏响铃页**：`MainActivity` 不是 `directBootAware`（`Store.init` 要读凭据存储），全屏意图和 `startActivity` 都拉不起它（logcat `result code=-92`），
    锁屏上只有响铃通知，关闭 / 贪睡按钮不用解锁就能点。要做解锁前的响铃页，得让 MainActivity 在未解锁时跳过 Store、只画 `RingScreen`，解锁后再重建。
    验证方法：模拟器上 `adb shell locksettings set-pin 1234` 设锁屏密码（没密码的话开机自动解锁，测不出来），`adb reboot`，不解锁，
    `dumpsys activity users` 显示 `RUNNING_LOCKED`。`dumpsys alarm` 中核对同一时刻的 `setAlarmClock` 和精确闹钟。超过 10 分钟时还应有倒计时广播，进入 10 分钟内改查通知 1010。贪睡中重启还要核对 1005。
    测完 `locksettings clear --old 1234`。重启前通过无障碍桥返回桌面并用 `am kill` 结束后台进程。`am force-stop` 会阻止包接收开机广播。
    对照用 `pm disable com.birdalarm.bird_alarm/.BootReceiver`，**等它写进 `/data/system/users/0/package-restrictions.xml` 再重启**，否则停用没落盘、重启后照样生效。
    2026-09-26 在 API 36 模拟器上实测：`adb install -r` 本身不清闹钟（停用接收器照样在），`MY_PACKAGE_REPLACED` 只是兜底。
    **ColorOS 真机上覆盖安装会清掉闹钟**（2026-12-25，PJZ110）：熄屏时安装，一分半钟后进程仍未启动、闹钟一个不剩，打开 App 才补排。用 adb 装完必须启动一次 App。
  - `AlarmReceiver.kt`：正式闹钟的两路广播按 `upcoming_triggers` 首项核对，贪睡按 `snooze_until` 核对。先验证来源和时刻再撤销排程。正式倒计时通知 1010，贪睡通知 1017。`upcoming_alarm_groups` 保存每次响铃的全部闹钟 ID，`skipped_alarm_ids` 按时刻记录已跳过的 ID。旧版 `skipped_triggers`、`skip_trigger_at` 仍按整个时刻跳过。`upcoming_alarm_ids` 保存首个闹钟 ID，响铃后 `active_alarm_id` 跟踪贪睡来源。
  - `AlarmSoundService.kt`：前台服务，负责响铃和测试倒计时，通知 id=`1001`。贪睡（`ACTION_SNOOZE`）5 分钟。`ACTION_ARM` 只用于测试。设置与通知通过测试截止时间核对取消操作，正式响铃接管后作废。
    正式响铃由接收器确定鸟鸣、传递当轮 URI 并调用 `prepareAlarmWake`。服务先发布前台通知，再申请音频焦点并播放。申请和归还焦点都使用 applicationContext 的 AudioManager。
    进程中断后，`BirdApplication.onCreate` 将旧的 `ringing_asset` 暂存在内存并清除界面标记。系统以空 Intent 重建服务或重新投递当轮 URI 时仅取回一次原鸟鸣，保留原触发时刻。已登记贪睡、主动关闭和新的响铃都不能恢复旧播放。
    媒体服务中断时，`NativeAlarmPlayer` 按播放器实例和当前触发时刻校验，释放失效播放器和音频焦点，延续渐响进度重建一次播放器。关闭、贪睡和新一轮播放取消待执行的恢复。
    测试倒计时用 `elapsedRealtime` 记录截止时间。仅在服务重建、没有正在响铃或贪睡的闹钟且未超过截止时间 10 秒时恢复。测试时间不进入正式队列。测试倒计时持有最多 11 秒的局部唤醒锁，取消、开始响铃或服务销毁时释放。
  - `RingNotification.kt`：响铃服务的三种前台通知，以及打开主界面和响铃页的 Intent、公开显示的通知渠道，接收器和排程共用。
  - `NativeAlarmPlayer.kt`：`MediaPlayer` 播放，主鸟读取失败时改用系统闹铃；`ensureRingingAsset()` 在响铃那一刻随机选鸟并写入 `ringing_asset`；闹铃渐响（读 `fade_in_seconds`）。
  - `BirdAlarmAssets.kt`：内置 10 种鸟鸣（`starters`，音库和原生共用这一份）。
    加载自定义音库与导出备份使用 `BirdSound.savedLibrary`，编号必须非空、唯一且不能使用内置前缀。恢复旧备份时先逐条迁移路径。已保存的音库无法解析时进入只读状态，保留原始偏好值与引擎响铃列表，禁止新增录音、替换或下载。
    本机录音准备试听失败时后台复查音轨和时长。不可用路径与响铃列表一起写入设备偏好，不进入备份。回到前台或重新选择录音时复查不可用文件，媒体服务重启和超时不标记文件损坏。
    新导入和转码后的文件记录 `localBytes`，引擎按路径保存 `sound_sizes`。响铃抽取和音库可用性均核对实际大小，旧版没有大小的录音仍检查文件可读且非空。
    音库变更和本地文件检查共用 `libraryLock`。在后台确认 `commit()` 成功后再更新界面、响铃列表和成功提示。写入失败恢复偏好内存值，仅移除本次发布的新文件。
  - `DownloadNotifier.kt`：下载进度通知（id=`1013`，Live Update）。`AudioTranscoder.kt` 在后台用缓存文件分块处理 PCM，转 m4a 并放大 2.5 倍。下载队列共用一个通知。导入和转码校验完成后，文件原子移动到音库。
    下载进度通知由系统在最后一次更新一分钟后清除。接收和转码期间由当前任务定期续期，普通进程冷启动只清理本应用下载渠道遗留的常驻进度通知。
    应用进程共用一个 `AudioWorkspace`，仅在首次音频任务开始前清理 `cacheDir/audio-work` 内遗留的普通文件。正式音库和其他缓存独立保存。
    回到前台时，`Store.refreshRecordings` 在后台按响铃抽取条件检查本地文件。`BirdSound.localMissing` 仅保存在内存中。搜索结果允许重新下载失效的录音，新文件通过校验后再替换音库记录。
    `RecordingBackup.kt` 通过备份 SDK 的 `exportSecrets` 和 `importSecrets` 在加密清单中保存备份前已缺失录音的 ID 与相对路径。备份和恢复都以普通文件为准，恢复时 ID 和相对路径都匹配才允许文件缺失。
  - 引擎状态都在 prefs `bird_alarm_native`，**一律经 `nativePrefs(context)` 取**（`AlarmShared.kt`），别再直接 `getSharedPreferences(PREFS_NAME)`：
    它在设备加密存储（`/data/user_de/0/<包名>/shared_prefs/`），2.0.2 及以前在凭据加密存储，解锁后第一次用到时 `moveSharedPreferencesFrom` 整份搬过来，
    搬完记 `moved_to_device_storage`，只搬一次（覆盖安装时 `MY_PACKAGE_REPLACED` 就会触发）。键：`ringing_asset`、`launch_alarm`、`upcoming_triggers`、`sound_pool`、`sound_names`、`skip_trigger_at`、`snooze_until`、`fade_in_seconds`。
- **界面层**：
  - `Store.kt`：进程级单例，界面全部状态（Compose state）和业务：闹钟、音库、设置、下载、试听、光闹钟推送。`sync()` 把「接下来 8 次」交给引擎，再推给光闹钟（两把锁，推送慢不挡排闹钟）。
    仅在偏好中没有闹钟记录时创建默认闹钟。编辑器新建时使用 UUID，兼容旧数字编号，列表内编号必须非空且唯一。记录解析失败时禁止改写、重算排程和更新亮灯时间，倒计时读取引擎尚未消费的队列。导出备份前检查闹钟记录。
    App 自己的数据在 prefs `bird_alarm_app`。
  - `Model.kt`：数据模型（JSON 与 Flutter 版同格式）和排程纯函数（`nextOccurrence`、`upcomingOccurrences`、`lightStartTimes`、`countdownText`…）。
  - `LightClock.kt`（光闹钟蓝牙帧、`lightPlan`，纯函数）、`LightClockLink.kt`（扫描、连接、写入、核对）、`LightSync.kt`（后台复查：系统闹钟 + 前台服务）。
  - `Calendar.kt`：`ChinaWorkdayCalendar` / `ChinaHolidayData`（节假日）/ `CadenceSchedule` / `scheduleDayOf`。
  - `MainActivity.kt`：监听 `ringing_asset` 交给 Store、响铃时点亮屏幕 / 响完释放、主题与系统栏。
  - `ui/`：`App.kt`（三个 tab 横滑翻页 + 悬浮底栏 + 新建闹钟按钮 + 二级页导航 + 响铃页接管）、`AlarmsScreen.kt`（闹钟页、编辑面板）、
    `LibraryScreen.kt`（鸟鸣页、每日一鸟、xeno-canto 查询）、`SettingsScreen.kt`（设置、权限自检、关于）、`RingScreen.kt`（响铃页）、
    `Page.kt`（页面骨架、主题色、小部件）、`Icons.kt`（图标，Lucide 路径）、`Illustration.kt`（吉祥物，与桌面图标共用 `drawable/bird.xml`）。
- **覆盖安装的数据迁移**：第一次启动把 Flutter 的 `FlutterSharedPreferences`（键带 `flutter.` 前缀，整数存成 long）原样搬进 `bird_alarm_app`
  （`Store.migrateFromFlutter`，只搬一次，原文件不删）。Flutter 下载的鸟鸣在 `app_flutter/bird_sounds/`，音库里存的是绝对路径，照用。
  Flutter 版给引擎的内置鸟鸣路径带 `flutter_assets/assets/` 前缀，播放和取鸟名时都先去掉它（`BirdAlarmAssets.LEGACY_PREFIX`），覆盖安装后还没打开 App 就响也不会退成系统铃声。

## 设计

- **页面切换用设计库 `CoNavHost`**（`App.kt`），三个 tab 连同悬浮底栏是起始页，二级页用 `coPage` 注册（设计库 #64 起，用 `composable` 会直接报错）。转场途中可以侧滑或切换，页面从当前位置继续。`rememberNavController()` 放在响铃判断外面，
  响铃时页面整体拿出组合，响完回到原来的页面。转场期间的连点由 `push` / `pop` 核对当前页面后忽略。清单中的 `enableOnBackInvokedCallback` 供侧滑返回使用。
- **引导换步不移动整页**（`SetupScreen.kt`、`GuideScene.kt`）：插画卡、进度和顶栏经 `guideShared` 留在原位，其余内容先淡出再淡入。
  四幅插画画在同一张画布上，按 `rememberGuideWeights` 的占比混合位置，加新插画时要给每个部件写出它在各幅中的位置。
  手机里的画面是真机响铃页截图 `drawable-nodpi/guide_ring_light` 和 `guide_ring_dark`，按应用自己的深浅选用。响铃页改版后要重新截取，裁掉状态栏，等通知横幅收起后再截。
- 遵循全局 DESIGN.md（`DESIGN_SYSTEM_REVISION = "2026.09.24-coloros17"`，写在 `ui/Page.kt`），界面只用 coloros-ui-kit 的组件和 token。
  库里缺的通用件、库的 bug 修在库里，不在这里另起一套。
- 主题色是薄荷绿，按设计库 README 的比例自己派生（`BirdThemeColor`）。十六进制只在主题色、冷启动底色（`res/values*/themes.xml`，库 `bgGrouped` 的镜像）和插画里出现。
- **面板里装卡片分组用 `CoBottomSheet(grouped = true)`**（编辑闹钟面板就是）：底色换成 surfaceGrouped，否则亮色下白卡片放在白面板上看不出分组。深色下两种底色相同。
- 滚轮 `CoNumberPicker` 不用给宽度，默认 64dp；闹钟卡片上的 `CoSwitch` 直接放，点开关不会连带触发卡片点击。
  这两处以前要在这边绕：滚轮画布宽 0、数字全被裁掉；一点开关连编辑面板一起弹出，面板底部的“删除闹钟”正好在底栏位置，连点两下就误删（2026-09-26 模拟器上真删掉过一个）。
  修复在设计库 #14（`a4b4431`），**设计库主检出要包含它**，否则两个问题都会回来。

## 锁屏全屏响铃的关键约束（动 targetSdk 或响铃页前必读）

- **全屏响铃 = `MainActivity`(`showWhenLocked`) + 应用内响铃页 `RingScreen`**，**不是**从后台启动新 Activity。
  横向可用宽度达到 440dp 时，响铃信息和操作分列显示。手势监听留在整屏外层。
  在 `prepareAlarmWake` 请求唤醒前读取锁屏和交互状态。息屏且未锁定时，若已解锁过、可新发高优先级全屏通知，就只保持 CPU 唤醒，由系统全屏通知点亮屏幕。提前点亮会使系统误以为用户正在操作桌面。更新已有的 1001 通知时，应用仍须负责点亮屏幕。
  targetSdk ≥ 34 的后台启动限制（BAL）会拦掉前台服务 / 广播里的 `startActivity`（logcat：`Background activity launch blocked`），
  所以 App 在后台时靠响铃通知的**全屏意图**把 MainActivity 拉起来（系统允许），App 在前台时 MainActivity 本来就在锁屏上。2026-09-26 在 API 36 模拟器上两条路都实测过。
- **必要代价**：App 在前台时锁屏点亮会显示本应用界面。这是全屏响铃与 Live Updates 同时成立的前提，**不要为了「锁屏不显示 App」去掉 `showWhenLocked`**。
- `targetSdk` 保持 **36**（Live Updates 需要）。`prepareAlarmWindow` 只设 `setShowWhenLocked` / `setTurnScreenOn`，**不要 `requestDismissKeyguard`**（不用解锁就能关 / 贪睡）。
- **响铃页显示与否只看 `ringing_asset`**：MainActivity 监听这份 prefs（同进程里引擎写入会回调到主线程），有值就显示 `RingScreen`，被清掉（关闭、贪睡、通知里关）就收起。
  `last_trigger_at` 标识本轮响铃。连续到点时，播放器可以复用同一条鸟鸣，响铃页要重建手势并在操作前核对触发时刻。
  所以不再需要 Flutter 时代的每秒轮询、`consumeLaunchAlarm`、`_lastDismissedAt` 那一套去重。
- **省电 vs 屏幕常亮**：`prepareAlarmWindow` 会加 `FLAG_KEEP_SCREEN_ON`，配合 `showWhenLocked` 会让本应用整夜强制亮屏（实测整夜掉电 ~50% 的元凶之一）。
  响铃结束必须 `releaseAlarmWindow` 清掉它（`ringing_asset` 变空时自动调，退到后台时再兜一次）。**只清这两个 flag，绝不动 `setShowWhenLocked` / `setTurnScreenOn`**，
  并且原生还在响（`ringing_asset` 非空）就不释放。
- 响铃页背景用 `bgGrouped`。ColorOS 上次要按钮是半透明白色材质，放在纯白的 `bg` 上看不出底色。
- 响铃开始时，页面（连同编辑面板、弹出菜单这些独立窗口）先拿出组合，否则会压在响铃页上面点不到。响铃中返回键不退出。
- 正式闹钟到点后 60 秒内，若广播尚未送达，保留有效的原来源和已登记广播，重算后续时刻。等待读取课表期间若已开始响铃，用户编辑仍须更新后续正式队列。空队列只调用 `cancelRegular()`。
  闹钟编辑通过 `alarmEditLock` 串行提交，和音库共用 `recordWriteLock` 在后台确认写入，成功后才更改闹钟列表、贪睡和引擎排程。编辑锁不等待读课表、网络或蓝牙。
  旧存档允许缺少 `repeatDays`，空数组表示每天。字段存在时只接受由 1 到 7 的整数构成的数组，损坏时保留原始记录并进入只读状态。
  一轮结束后重排，有贪睡在等的那一轮不重排。贪睡由 `AlarmSoundService.snooze()` 记下 `snooze_until`，
  通知栏和响铃页上的贪睡都算；**它必须在 `NativeAlarmPlayer.stop()` 之前写**：`stop()` 清 `ringing_asset` 时，同在主线程的监听会被同步回调。
  撤贪睡一律走 `cancelSnooze()`（撤 1005 + 清 `snooze_until`）：只撤闹钟不清记录，界面会以为贪睡还在、下一轮响完跳过重排（例：贪睡中另一只闹钟响了又被关掉）。

## 课表规则与 HA 光闹钟

同刻的多个闹钟只推送一次亮灯时刻。选择仍能执行的最大提前量，保留同组已开始的日出。蓝牙接管时按当前时间重算。正式响铃和贪睡的来源顺序保持不变。

- **「课表」规则**（`RepeatRule.ClassSchedule`）是一个闹钟两个时间：早八那天响 `time`，其余工作日响 `noEarlyTime`，休息日不响。用户明确要求合成一个闹钟，别拆回去。
  某天几点响统一走 `BirdAlarm.timeOn(date)`。
  没有 Cadence 时编辑面板不提供「课表」，已使用课表规则的闹钟仍显示当前规则。
  保存已启用的课表闹钟、从列表开启课表闹钟都要检查读取课表权限。停用或保存关闭状态不申请。
- 早八按 `scheduleDayOf()` 判：Cadence 课表里第一节 9 点前开始 = 早八；否则工作日 = 无早八，休息日 = 节假日。**课表里没有这天（没装 Cadence、没授权、超出范围）的工作日按早八**，
  宁可 7 点响，不能 8:30 才响、睡过第一节课。别改成「不知道就当没课」。
- 每次排程和回到前台时读今天起 14 天（Cadence 一次最多 8 天，分两段）。接口约定在 Cadence 仓库的 `docs/对外接口.md`，
  两段查询共用 `acquireUnstableContentProviderClient`，避免课表进程崩溃时系统终止闹钟进程。两段独立更新，`cadence_first_classes` 仅保存本机时区和每天首课分钟数，无课记为 -1。查询失败时沿用同一时区对应日期的记录，权限失效或卸载时清除。
  manifest 里的 `<queries><provider>` 和 `READ_SCHEDULE` 权限缺一不可。保存启用的「课表」闹钟时，若 Cadence 可用且尚未授权则申请读取权限。权限自检仅在课表闹钟启用时显示该项。
- **光闹钟联动推的是一串时刻**：`Store.pushLight()` 把接下来 8 次响铃各减提前量 POST 给 HA webhook（`{"linked":true,"times":[秒]}`），HA 自己挑最近一次写进灯。
  修改联动配置和恢复备份时通过 `syncLightSettings()` 先登记系统复查，再异步推送。首次请求中断时也要保留下一次复查。
  `LocalLightHistory` 将本机联动记录保存在首次解锁后可用的 `noBackupFilesDir`。云端恢复时保留本机写入的蓝牙计划与待取消地址，只在联动身份匹配时沿用亮灯时刻。完成或取消恢复后再监听本机配置变化。
  这样手机几天不开 App 灯也照样亮。别改成只推「下一次」。内容没变不重复推（后台复查除外）。
  时刻表用 `lightTimes()` 算，**包含正在亮的那一次**（开始亮后 40 分钟内）：少了它，响铃后一推送 HA 就会把灯改成下一次、打断日出。
  正在亮的从 `bird_alarm_light_told`（上次告诉灯的时刻）里找，闹钟被跳过或删掉后也认得出来。
- **HA 离线时手机直连光闹钟**（`Store.pushDirect` → `writeLightPlan`）：webhook 失败，再探测同一地址的 `/manifest.json` 也不是 200，才走蓝牙。
  保存地址前按主机查询系统明文请求策略。旧配置若受策略限制，直接说明原因并沿用蓝牙联动，不发送明文推送。
  HA 在线时常驻占着灯的蓝牙连接，灯不广播，手机扫不到；HA 掉线后灯才重新广播。写完必须断开，HA 恢复后才连得上。
  - 协议以 `Workspace/lab/ha-dorm/early-bird-clock/PROTOCOL.md` 为准。只连广播里绑定 ID 与设置一致的灯（宿舍里可能有同款），**握手只能用这个 ID**；
    仓库是公开的，ID 不写进源码。
  - 灯里只有一个「日出唤醒」，星期只勾 7 天内同一时刻真正要亮的那几天，手机之后连不上时不该亮的日子也不亮。铃声、音量、持续时间原样写回。
  - 后台复查用 `AlarmManager` 定时（请求码 1015）、由前台服务 `LightSyncService`（通知 id=`1016`）执行，**两样都不能换成 WorkManager**：
    ColorOS 冻结后台应用，WorkManager 的任务要等打开 App 才放行；只用广播的话，唤醒 3 秒后又被冻结，蓝牙来不及连（2026-12-25 在 PJZ110 上实测）。
  - 复查闹钟一次只排一个，由 `pushLight` 结束时排下一个（成功 1 小时、失败 30 分钟、蓝牙写完则赶在那次亮完之后）。提前返回的分支只要还联动着，就要保证有一个在等。关闭联动或清空地址后，若待取消地址与当前绑定 ID 匹配本机直连记录，即使超过 24 小时仍要核对星期计划。
    重启和覆盖安装后由 `BootReceiver` 在解锁后检查联动开关和地址。启用且地址有效、有 24 小时内待重试的取消请求或仍有匹配的直连计划需要取消时补排。超过 24 小时的直连取消改为每 6 小时复查。旧地址的待取消记录不进入云备份。服务初始化 Store 时关闭自动同步，由服务负责当轮复查。
  - 蓝牙直连只支持 Android 12 及以上。直连写入的日出记录 `KEY_DIRECT` 仅保存在本机。关闭联动时若 HA 离线，按原地址和绑定 ID 核实，再读回灯的时间、星期和启用状态。只取消仍匹配的日出，亮灯期间延后。
  - 联动开关、地址和绑定 ID 变更与光闹钟同步共用 `lightLock`。待取消地址、重试期限和亮灯记录随设置一起提交，写入确认后更新界面、同步和本机历史。
  - 地址变化且仍联动时，只有新地址离线且当前计划为 `LightPlan.Off` 才能按待取消的原地址核对旧直连记录。原 HA 在线时即使超过 24 小时也重试该地址的取消请求。原 HA 也离线时，蓝牙取消仍核对绑定 ID、日出和亮灯状态。
  - 后台触发的重排走 `Store.resync()`，只更新正式队列，空队列使用 `cancelRegular()`。应用冷启动通过 `restoreSnooze` 按原时间补排贪睡。蓝牙直连成功后用 `programmedTimes` 记录实际写入的亮灯时刻。复查保留较早的截止时间。
- HA 侧（`Workspace/lab/ha-dorm`）：24 小时内没有要亮的就关掉日出唤醒；开始亮后 40 分钟内不改灯。设备的「时间」是开始变亮的时刻，所以提前量直接减。

## 其他容易踩的点

- **响铃相关设置必须落到原生 prefs**：`Store` 经 `AlarmControl.editFadeIn` 写入 `bird_alarm_native`。调整渐响时在后台依次确认应用设置和引擎副本保存成功，关闭时同时记住上次时长。
- **响铃通知先定鸟再建通知**：`ring()` 里先 `ensureRingingAsset()` 再 `buildNotification`，否则通知里鸟名会回退成「鸟鸣」。
- **节假日在线获取**：timor.tech 按年缓存。启动、返回前台和补排正式队列时按七天有效期检查当年和次年，合并进行中的请求。先用本地数据排程，在线数据变化后重算。内置表只到 2026，跨年靠在线。
- **Live Updates**：用 extra 字符串 `android.requestPromotedOngoing`，在「即将响铃」倒计时、「正在响铃」和「下载进度」上提级；守护态通知是普通通知、没有关闭键。
- **响铃页的盲操手势**（`RingScreen`）：整屏上滑关闭、下滑贪睡，阈值 120dp 或甩动 900dp/s，**松手才执行**。越线极短一震、关闭一记长震、贪睡三记短震，
  **三种必须能闭眼分辨**。震动走 `Haptics`（`Vibrator` + 指定振幅 + `USAGE_ALARM`），**别换成 `performHapticFeedback`**（强度由系统设置决定，实测基本感觉不到）；
  manifest 里的 `VIBRATE` 权限必需。阈值别调小，也别改成单击 / 双击。`RingGestureTest` 守住这几条。
- **所在地**（`BirdPlace.kt`）：定位、选择城市和自动更新都走 `BirdPlace`，同一时间只有一次更新。跟随定位时在回到前台后检查（15 分钟一次，进入当地鸟鸣页也检查），离开查询中心 50 公里才重新读取观鸟记录。
  只申请使用期间的大致位置。季节选鸟的开关只改变是否启用，有可用记录时直接开启。权限失效时保留记录，在设置页和权限自检给出开启入口。
  系统对粗略定位最多每 10 分钟更新一次坐标，测试换地方时两次设置位置要间隔 10 分钟以上。
  所在地名称只显示城市，取 `assets/data/cities.json` 中最近的一座，200 公里内没有城市时显示“当前位置”。表中依次为名称、纬度、经度，中国为地级市与自治州驻地，其他地区为首都、一级行政区驻地和十万人以上的城市。
- **录音检查结果**（`AvailableBirds`）：只在下载和选取每日一鸟时查询 xeno-canto，列表和搜索不得成批查询，官方不鼓励大规模自动请求。结果写在 `noBackupFilesDir/bird_recordings.json`，与密钥无关。
  有录音的结果长期保留，下载前用 `Http.hasAudio` 确认，失效后重新查询。没有录音的结果保留 30 天。结果在 `Store.ensureNames()` 中先于名录读取。
- **批量下载**（`AvailableBirds.download` + `BirdDownloadService`）：任务在 `Store.scope` 中执行，`dataSync` 前台服务（通知 id=`1019`）保证退到后台后继续。批量下载期间不发单条录音的通知（1013），结束时才用它显示结果。
  剩余鸟种写在 `noBackupFilesDir/bird_downloads.json`，断网、连续 3 条失败、进程结束或系统时限到达后，由用户在当地鸟鸣页点“继续上次下载”。用户主动停止时清除。服务只能在前台时启动。
- **面板的未保存改动**：可编辑的面板给 `CoBottomSheet` 传 `dirty`，顶栏的“取消”用 `LocalCoBottomSheetCancel`，保存成功后用 `LocalCoBottomSheetClose`。
- **每日一鸟的照片**（`BirdPhotos`）：先 iNaturalist（**必须带 `photo_license` 过滤**，票数最高的常是 All rights reserved），没有再退到 Wikimedia Commons 物种分类。
  「查失败」和「确实没有」必须分开：失败不写缓存、下次重试，「没有」记 7 天。图片自己下到本地再显示（能设超时、能重试）。**署名不能省**。
- **鸟鸣库搜索**：`filterNames` 搜索词为空时返回空。完整名称优先，其余按名录顺序补足，最多展示 30 条。
- xeno-canto 的 v3 查询接口要 API Key。缺少密钥时直接打开填写面板，保留查询内容，等用户再次点击后才发送。密钥写入成功后才取消高级查询和按鸟种查找的旧任务并更新设置。401 / 403 时提示去设置里检查。录音文件本身（`/{id}/download`）不要 Key，下载期间更换密钥不会中断文件传输。
- **星期格双击全选**：自己按时间戳判双击（单击零延迟），判「已全选则清空」要看**第一下之前**的选择。
- **列表项别用左滑手势**：整页左右滑动要留给翻页。删除走长按卡片的菜单或编辑面板里的删除（闹钟随手能重建，DESIGN §11.4 不再二次确认）。
- **行尾 ">" 箭头 = 进下一页**（权限自检、关于、xeno-canto 查询）；单个文本输入（webhook、API Key）开面板、行尾只写当前值不带箭头；
  就地执行的动作（测试闹钟）写「运行」；跳外部的行用外链图标。
- **「还有多久响铃」只在 App 内**（闹钟页大标题下的状态行），不为它加常驻通知。
- 已知遗留（1.x 就有）：旧存档中自定义规则的空数组表示**每天都响**，编辑时按七天全选显示，清空后不能保存。没有「只响一次」。

## 仓库约定

- `origin` = `ErikaAlk`（用户的 fork）；`upstream` = 原作者 `ylmyg`。改动推到 `origin` 并在 `origin` 上开 PR，不直推默认分支。`gh` 默认仓库已设为 `ErikaAlk/bird_alarm`。
- 更新记录统一写入根目录的 [CHANGELOG.md](CHANGELOG.md)，注明日期和版本号，按时间倒序排列，与代码同提交。README 只保留链接。
- 关于页有原作者致谢与免责说明，改关于页时务必保留。
- 源代码按 Apache License 2.0 授权，录音、名录和城市数据按各自的许可协议使用，范围写在 `README.md` 的「许可」。不要合入 `upstream` 的代码和素材，它没有许可证。
- 鸟种名录 `assets/data/ioc_names.json` 由 `tools/update_names.py` 从 IOC 官方文件生成，升级版本时同步关于页和 `README.md` 里的版本号。
- `install.ps1` / `鸟瘾闹钟-修复方案.html` 在 `.gitignore` 里，是本地工具 / 文档。
