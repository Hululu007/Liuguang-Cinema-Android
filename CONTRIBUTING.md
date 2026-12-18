# 测试与发布

## 代码入口

- `app/src/main/java/cn/liuguang/cinema` 下的 `CinemaModel` 管理导航、请求和片单。窗口布局、键位和焦点在 `ui`，播放会话、缓冲与预取在 `player`。
- `data` 负责目录、记录、网盘和网络访问。受信任的目录组件在 `catalog` 的隔离进程运行。跨端配对、站点代读和同步在 `link`。播放、搜索或切换仓库前先取消过期任务，旧会话不能覆盖新选择。
- `app/src/main/assets/tokens.json` 与[电脑端设计文档](https://github.com/binchen6/Liuguang-Cinema/tree/main/docs/项目经验/专题/多端设计)一起维护。布局要分别验证点播空仓、仅直播、已导入点播三种状态。只用示例仓库和自己获准使用的测试媒体。
- 不要提交账号、接口密钥、测试数据、下载文件和签名材料。排查时先去掉 URL 参数、请求头、配对信息、用户路径和媒体标题。

## 在本地验证

按[项目首页](README.md)获取固定版本的字体和控件，运行单元测试、lint、编译与测试 APK 构建。可用以下命令准备一套隔离的模拟器数据。需要提供支持 libx264、AAC 和 libmp3lame 的 FFmpeg，以及支持 ES 模块的 Node.js。

```powershell
pwsh -File qa/make-media.ps1 -FFmpeg (Get-Command ffmpeg).Source
node qa/fixture-server.mjs qa-private/media
```

另开一个终端运行 `node qa/catalog-server.mjs`。两个进程只监听本机回环的 41791、41792 端口。模拟器通过 `10.0.2.2` 读取。用完后关闭两个服务，合成样片可重新生成。

启动器图标由同一份[自适应图标](https://developer.android.com/develop/ui/views/launch/icon_design_adaptive)提供前景、背景和单色层。[电视横幅](https://developer.android.com/design/ui/tv/guides/system/tv-app-icon-guidelines)使用 16∶9 画幅，品牌文字采用 MiSans VF。`LauncherDeviceTest` 通过系统的包管理器解析资源，检查图标主体、信号灯和两种尺寸的电视标题。传入 `-e art 1` 可把实际绘制结果写到调试应用的 `files/branding` 目录。

只在专用、无用户数据的 Android SDK 模拟器上操作。使用 `adb devices -l` 核对序列号。示例需要把占位序列号替换成测试机的实际值。Android 17 的网络测试需要授予该调试包本地网络权限。音频用例包含合成测试音，启动测试模拟器时可指定 `-no-audio`。

```powershell
$serial = 'emulator-<port>'
adb -s $serial install -t -r app/build/outputs/apk/debug/app-debug.apk
adb -s $serial install -t -r app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
adb -s $serial shell am instrument -w -r -e catalog 1 -e class cn.liuguang.cinema.HomeDeviceTest cn.liuguang.cinema.debug.test/androidx.test.runner.AndroidJUnitRunner
```

不同用例按各自要求使用新的调试配置，电视导航用例需运行真正的电视系统镜像。针对性运行时保留 `-e class` 和完整类名，按表替换额外参数。检查 instrumentation 输出中的实际测试数、断言和跳过条件。

| 用例 | 开关 | 检查范围 |
| --- | --- | --- |
| `HomeDeviceTest` | `-e catalog 1` | 仓库、输入法提交与再次编辑、搜索复用、详情、T4 多档地址与暂停换档。公开片单和断网切换默认跳过 |
| `HomeDeviceTest#disconnectedHomeWaitsForForegroundAndOnlyReplaysCurrentSiteOnce` | `-e catalog 1 -e reconnect 1` | 仅用于独立的 ranchu 模拟器。需要已连接的虚拟 Wi-Fi，且没有其他联网通道。测试会暂时断开虚拟 Wi-Fi，并在退出前重新连接 |
| `HomeDeviceTest#popularMovieSearchIsOptInAndSuspendsWhilePrivate` | `-e catalog 1 -e discovery 1` | 另行测试公开片单，需能访问豆瓣。可显式加 `-e resolver ali` 试用备用解析，仅对本次测试生效 |
| `ExternalMediaDeviceTest` | 无参数 | 核对外部授权视频的显示名称，媒体不存在时使用通用标题。API 29 以上还验证慢查询、取消和媒体库临时条目回收 |
| `DiscDeviceTest` | `-e disc 1` | EXO、IJK 播放本地文档与 HTTP 分段镜像，跨区段定位。本地临时文档用例需要 API 29 及以上 |
| `PlayerDeviceTest` | `-e media 1` | 解码、切换、定位、倍速、断网、离线和关闭。长稳态和姿态输入另有独立开关 |
| `VideoMenuDeviceTest` | `-e videoMenu 1` | 播放菜单按钮、暂停意图、实际渲染视图和测试色条 |
| `TelevisionDeviceTest` | `-e systemTv 1` | 每次用 `类名#方法名` 从空配置验证一条遥控路径 |
| `PictureDeviceTest` | `-e picture 1` | 合成片、显示能力与路径判断、开关切换及输出帧，需先准备下文中的文件 |
| `ExternalPlayerDeviceTest` | `-e picture 1` | Android 10 及以上由独立测试 APK 接收视频，检查内容授权、起播位置及返回暂停状态 |
| `PlayerSettingsDeviceTest` | `-e videoMenu 1` | 在空白调试配置中检查默认值、弹层选择与关闭 |
| `SettingSummaryDeviceTest` | 无额外参数 | 检查「我的」页长仓库计数、版本与联动状态。限制实际栏宽，验证换行、最后一个字符和相邻控件边界。另在系统大字号下浏览到页尾 |
| `VaultDeviceTest` | 无网络，调试包 | 在真实 Android Keystore 读回 8 KiB 到 2 MiB 的多段记录，检查长度、篡改、截断与错用记录名 |
| `PlatformDeviceTest` | 无参数 | 核对澎湃OS / 原生 Android 识别、焦点与实时通知构建、桌面双小部件刷新及已安装官方网盘/B 站客户端的签名与深链解析 |
| `HomeDeviceTest#immersiveCatalogSurfaces` | `-e catalog 1 -e header 1 -e palette all` | 手机上分别启用手势、三键、挖孔屏。四主题逐个验证海报、吸顶、回滚三态的图标、触控安全区和分类接缝，保存到调试包的 `files/header` |
| `RepositoryAddressDeviceTest` | `-e configTest 1 -e batch 1` | 专用模拟器依次验证批量导入、单独导入、刷新与加密存储重读。仅请求本人允许测试的配置 |
| `StageReviewTest` | `-e review 1 -e palette all -e pages empty,liveOnly,catalog,detail,live,player,land,playback` | 检查四套主题与横竖屏。输出放在模拟器调试包专用的 `files/review` |

Android 8 的大记录回归使用系统 Keystore。密文继续使用 v1 的 12 字节随机 IV、原记录名作为附加认证数据和整条记录的 16 字节认证标签。用 16 KiB 输入分段，结束时验证长度。解密成功前不暴露任何片段。升级测试使用上一版正式签名 APK 和非空数据，不得卸载、清数据或换密钥。

仓库回归要分清用户直接输入的地址、集合发现的子地址与电脑同步地址。后两类在首次读取、加密存储重读、手动或定时刷新、备用地址和重定向时都保留公网限制。用 `RepositoryRefreshTest` 检查旧记录兼容及本机测试服务器的请求次数。导入和刷新不执行仓库组件。不要把真实仓库、访问凭据或测试输出放进提交。

联动回归要在无痕关闭、未配对的空白调试配置中运行。可先运行 `VideoMenuDeviceTest`，保留同一配置再运行 `LinkedDeviceTest#windowsService`（由电脑端 `scripts/test-site-link-android.ps1` 提供临时邀请）。播放和遥控用例通过 `PlaybackTestSettings` 保存并恢复临时参数，包括无痕开关。联动测试会先确认本地已记录 41.412 秒。若前一用例遗留无痕，联动测试应直接报错，不得代替用户关闭隐私保护。

提交前还要检查实际应用的导航、滚动、键盘输入、返回、横竖屏切换和系统权限拒绝。单元测试、模拟器解码、真实设备显示和用户听感要分开记录。实物蓝牙、USB 数据线（ADB 反向隧道）、HDR、振动、网盘登录等场景要有相应的设备或测试账号。

## 画质回归

使用支持 zscale、libx265、libaom-av1、libvpx-vp9 和 libx264 的 FFmpeg。本地生成的图案只用于判断像素、控件与解码路径。每次使用下面的命令前，核实目标是专用测试机。

```powershell
$encoder = (Get-Command ffmpeg).Source
./qa/make-picture-media.ps1 -FFmpeg $encoder
./qa/make-picture-media.ps1 -FFmpeg $encoder -AlternateCodecs
./qa/make-picture-media.ps1 -FFmpeg $encoder -Calibration
$target = '/sdcard/Android/data/cn.liuguang.cinema.debug/files/picture'
adb -s $serial shell mkdir -p $target
adb -s $serial push qa-private/picture/. "$target/"
$runner = 'cn.liuguang.cinema.debug.test/androidx.test.runner.AndroidJUnitRunner'
$case = 'cn.liuguang.cinema.PictureDeviceTest'
adb -s $serial shell am instrument -w -r -e picture 1 -e decoder soft -e calibrate 1 -e class "$case#referenceSwatches" $runner
adb -s $serial shell am instrument -w -r -e picture 1 -e decoder hardware -e requireSmooth 1 -e class "$case#uhdDirect" $runner
```

- 无 HDR 输出的设备上，用 PixelCopy 比较 BT.709 参考片与 PQ、HLG 还原后的 8 个灰阶和 8 个彩色块。校准默认 AV1，可指定 `-e chartCodec VP9` 或 `-e chartCodec 8`。后者只核对 8 位传递函数。播放中切换用 `#hdr10` 与 `#hybridLogGamma`，默认 HEVC Main10。用其他解码器时明确加 `-e signalCodec AV1`、`VP9` 或 `8`，单独记下解码器、实测路径、输出帧与误差。
- `#ijkMotion` 用含连续 B 帧的 60 fps 测试片检查 IJK。加 `-e decoder hardware` 或 `-e decoder soft` 分别测量，需要用 4K 样本时加 `-e ijkUhd 1`。两张 PixelCopy 取样需有变化。开启 `-e requireSmooth 1` 时，14 次 IJK 帧率读数的中位数需达到 57 fps 且无再缓冲。记录实际内核和解码器。IJK 的瞬时帧率不能替代 EXO 的累计丢帧计数。
- `#sdrEnhancement` 在同一暂停帧比较像素。4K60 用例取约 7 秒窗口，严格判据为每秒输出至少 57 帧、丢帧率不超过 3%、无再缓冲。记录解码器与实测结果，包括未通过的窗口。模拟器的图案和能力判断均不能证明真机长播、杜比视界或 HDR 屏幕实际输出。真机应分原生屏、外接 HDR 屏和 SDR 屏实测，切换时检查音画与灰阶。
- 配置验证输入应仅通过管道写到调试包的 `cache/qa-configs.txt`，每行一个已获准测试的地址，至多 12 个。仅在专用 SDK 模拟器上用 `run-as`，不得把地址放入命令参数、仓库或报告。用例消费后删除输入，使用临时加密存储，不加载目录组件。逐站搜索与解码要另外验证。

## 断网后回到点播

- 先启动本地目录服务，在模拟器中导入测试仓库。关闭应用，在模拟器上断开唯一的网络，再冷启动。首次读取应出现「网络已断开，恢复连接后自动重试」。重新连接，确认目录请求只增加一次，仓库、搜索、详情与播放计数不变。
- 仅当直连站点读取首页或新分类遇到连接错误，且系统没有默认网络时，才登记本次失败。HTTP 403、503、证书、内容格式、授权错误以及追加分页保留手动重试。Android 3.0 的正式包在断网冷启动后仍需手动重试。
- 只有点播页在前台时才监听[默认网络变化](https://developer.android.com/develop/connectivity/network-ops/reading-network-state)。安卓 8 起用链路属性回调确认地址可用，等待 650 毫秒避开瞬时抖动。局域网目录可以在没有公网验证的网络上恢复。回调里不调用同步网络查询。网络恢复、手动刷新、切源和退出前台均撤销监听。
- 恢复前核对当前页面、仓库版本、站点实例和授权。断开时先切到「我的」，恢复连接不应在后台取片单。回到点播页才补一次。再次断开并换站后只应出现新站结果。等待时更改共享设置，提示应立即切换为手动重载，恢复后不发旧请求。页面重新测量也不能自动续读第二页，用户向上滑动到列表尾部或点「加载下一页」后才继续翻页。对照「失效目录」返回的 HTTP 503，不应进入自动重试。

## 从 3.0 覆盖升级的复验

- 对照[平台的升级条件](https://developer.android.com/google/play/app-updates)，以正式签名的 APK 比对包名、版本和签名。发行校验额外要求 `versionCode` 递增。`-UpgradeFrom` 会检查旧包的生产包名及签名，比较 Android 8 的 v2 签名与新版验证结果。不能拿调试包替代正式包。
- 在独立模拟器同一用户下安装原版 3.0，记录包管理器返回的 UID、首次安装时间和版本。导入本机测试仓，播放非首集并暂停，记下线路、集数、续播秒数、收藏和非默认主题或倍速。用隔离的电脑测试账号完成一次配对，关闭电脑端同步以便排除云端或联动重建数据的可能。不要保存配对码、设备密钥或可识别用户的截图。
- 公开前，在第二个测试环境覆盖安装已校验的草稿 APK，例如用 `adb -s $serial install -r $apk`。不要卸载、清除数据、恢复备份或重新导入。确认首次安装时间及 UID 保持不变，版本从 `30000` 升到 `30001`。断网启动时保存的信息应可见。恢复网络后检查目录和续播。
- 公开后，在保留旧版的设备上打开「我的 → 关于流光影院 → 检查更新」，确认显示「有新版本 3.0.1」，再点「查看新版本」。3.0 打开公开发布页，由浏览器下载，系统安装器确认后覆盖升级。若遇到域名解析问题，先到外观偏好搜索 DNS。记录应用内检查、下载和安装三个环节各自的结果。确认绑定能自动重连，不再申请配对码。检查更新不应再次推荐相同版本。
- 在 3.0.1 验证数字内容地址能显示提供方文件名、更新页解析失败时能直接选择备用服务，以及上面的断网恢复场景。`ExternalMediaDeviceTest` 还覆盖已删除媒体、查询超时和取消时不能回写。

## 发布正式版

1. 核实远端分支与标签，更新 `versionName`、`versionCode`、版本说明、原生依赖表及摘要。主分支的[构建工作流](.github/workflows/release.yml)需通过。确认新标签尚不存在后建立同名正式版草稿，保留空附件。
2. 为已验证的提交推送新标签。标签构建会核对草稿、重新构建并校验 APK。下载当前提交的 `Android-verified-<SHA>` 归档，逐项比对 `commit.txt`、未签名 APK 与 SHA-256。签名密钥不进入 CI。
3. 在维护者的 Windows 账户下用 PowerShell 7.4 运行下方脚本。首发创建全新身份时才传 `-Initialize`。同一应用后续升级必须保留原签名。密钥存放在用户目录的 `.android/Liuguang-Cinema-Android-release`，密码由 Windows 当前账户的 DPAPI 保护。该密文依赖原用户配置，单独复制到另一台设备不能保证可恢复。由密钥所有者另行制作、验证受保护的离线备份。
4. 用 `Test-ReleaseApk.ps1 -Signed` 核对新旧系统的证书一致。补丁版本用 `-UpgradeFrom` 传入已核验的上一个正式 APK。构建工具 37 的指纹行前缀按签名方案变化。只匹配证书摘要，不能用公钥摘要代替。验证官方包时传入首页公布的签名指纹 `-ExpectedCertificate`。若缺少本地指纹文件，先从已确认的原始签名包和保管的签名证书核对身份，勿重新初始化密钥。
5. 上传经过签名验证的 APK、原生组件源码包及每个文件的 SHA-256。重新下载草稿附件，确认文件大小和摘要。核对签名证书，在手机与电视测试启动和媒体播放。验证完成后才能公开，复查标签、下载链接和应用内更新检查。失败时保留草稿与日志，不覆盖已推送的标签。

```powershell
./scripts/Sign-ReleaseApk.ps1 -Tag v3.0.2 -Apk ./build/verified/app-release-unsigned.apk -Output ./build/Liuguang-Cinema-Android-3.0.2.apk
./scripts/Test-ReleaseApk.ps1 -Tag v3.0.2 -Signed -Apk ./build/Liuguang-Cinema-Android-3.0.2.apk `
    -UpgradeFrom ./build/Liuguang-Cinema-Android-3.0.1.apk `
    -ExpectedCertificate ec4cfb37ef3e86e0470b4790c6e044832dd37929c41bf2c9a5d625aa7695e429
./scripts/New-NativeSourceArchive.ps1 -Destination ./build/Liuguang-Cinema-Android-3.0.2-native-sources.zip
```

## 网盘分片与电视推送

用 `./gradlew.bat --offline :app:testDebugUnitTest --tests cn.liuguang.cinema.CloudPlaybackTest --tests cn.liuguang.cinema.CloudRangeProxyTest --tests cn.liuguang.cinema.TvPushServerTest` 验证回环 HTTP。分片测试使用固定种子的非周期数据，覆盖忽略非零偏移的 200、无效的 206、分片截断与超长、版本变化、回退、缓冲区复用和取消。并行窗口共用 16 MiB 分片预算，待任务实际退出后归还。

`TvPushPayload` 统一网页和接收端限制。原文件按 UTF-8 字节数计量，上限为 524288 字节。允许最坏情况下每字节转义成六个字符，另留 4096 字节给字段名、令牌和文件名。验证令牌、请求体长度、编码与解码后的大小后才交付。并发接收至多四个请求，正在解码的封装合计不超过一个最大请求体。

当上游忽略非零 Range 并以未声明长度的 200 返回整文件时，只有验证强 ETag 一致后才沿用探测长度。从文件开头顺序跳到目标偏移，只返回请求区间。小范围读完再发头，末尾校验截断或超长。重复版本头或相互矛盾的 Content-Type 不能作为拼接依据。电视端接收成功后的导入由当前应用会话处理，避免关闭扫码页时丢失已接受的任务。
