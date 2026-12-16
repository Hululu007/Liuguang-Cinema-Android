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
| `StageReviewTest` | `-e review 1 -e palette all -e pages empty,liveOnly,catalog,detail,live,player,land` | 检查四套主题与横竖屏。输出放在模拟器调试包专用的 `files/review` |

联动回归要在无痕关闭、未配对的空白调试配置中运行。可先运行 `VideoMenuDeviceTest`，保留同一配置再运行 `LinkedDeviceTest#windowsService`（由电脑端 `scripts/test-site-link-android.ps1` 提供临时邀请）。播放和遥控用例通过 `PlaybackTestSettings` 保存并恢复临时参数，包括无痕开关。联动测试会先确认本地已记录 41.412 秒。若前一用例遗留无痕，联动测试应直接报错，不得代替用户关闭隐私保护。

提交前还要检查实际应用的导航、滚动、键盘输入、返回、横竖屏切换和系统权限拒绝。单元测试、模拟器解码、真实设备显示和用户听感要分开记录。实物蓝牙、USB 网络共享、HDR、振动、网盘登录等场景要有相应的设备或测试账号。

## 断网后回到点播

- 先启动本地目录服务，在模拟器中导入测试仓库。关闭应用，在模拟器上断开唯一的网络，再冷启动。首次读取应出现「网络已断开，恢复连接后自动重试」。重新连接，确认目录请求只增加一次，仓库、搜索、详情与播放计数不变。
- 仅当直连站点读取首页或新分类遇到连接错误，且系统没有默认网络时，才登记本次失败。HTTP 403、503、证书、内容格式、授权错误以及追加分页保留手动重试。Android 3.0 的正式包在断网冷启动后仍需手动重试。
- 只有点播页在前台时才监听[默认网络变化](https://developer.android.com/develop/connectivity/network-ops/reading-network-state)。安卓 8 起用链路属性回调确认地址可用，等待 650 毫秒避开瞬时抖动。局域网目录可以在没有公网验证的网络上恢复。回调里不调用同步网络查询。网络恢复、手动刷新、切源和退出前台均撤销监听。
- 恢复前核对当前页面、仓库版本、站点实例和授权。断开时先切到「我的」，恢复连接不应在后台取片单。回到点播页才补一次。再次断开并换站后只应出现新站结果。等待时更改共享设置，提示应立即切换为手动重载，恢复后不发旧请求。对照「失效目录」返回的 HTTP 503，不应进入自动重试。

## 发布正式版

1. 核实远端分支与标签，更新 `versionName`、`versionCode`、版本说明、原生依赖表及摘要。主分支的[构建工作流](.github/workflows/release.yml)需通过。确认新标签尚不存在后建立同名正式版草稿，保留空附件。
2. 为已验证的提交推送新标签。标签构建会核对草稿、重新构建并校验 APK。下载当前提交的 `Android-verified-<SHA>` 归档，逐项比对 `commit.txt`、未签名 APK 与 SHA-256。签名密钥不进入 CI。
3. 在维护者的 Windows 账户下用 PowerShell 7.4 运行下方脚本。首发创建全新身份时才传 `-Initialize`。同一应用后续升级必须保留原签名。密钥存放在用户目录的 `.android/Liuguang-Cinema-Android-release`，密码由 Windows 当前账户的 DPAPI 保护。该密文依赖原用户配置，单独复制到另一台设备不能保证可恢复。由密钥所有者另行制作、验证受保护的离线备份。
4. 用 `Test-ReleaseApk.ps1 -Signed` 核对新旧系统的证书一致。构建工具 37 的指纹行前缀按签名方案变化。只匹配证书摘要，不能用公钥摘要代替。验证官方包时传入首页公布的签名指纹 `-ExpectedCertificate`。若缺少本地指纹文件，先从已确认的原始签名包和保管的签名证书核对身份，勿重新初始化密钥。
5. 上传经过签名验证的 APK、原生组件源码包及每个文件的 SHA-256。重新下载草稿附件，确认文件大小和摘要。核对签名证书，在手机与电视测试启动和媒体播放。验证完成后才能公开，复查标签、下载链接和应用内更新检查。失败时保留草稿与日志，不覆盖已推送的标签。

```powershell
./scripts/Sign-ReleaseApk.ps1 -Tag v3.0 -Apk ./build/verified/app-release-unsigned.apk -Output ./build/Liuguang-Cinema-Android-3.0.apk
./scripts/Test-ReleaseApk.ps1 -Tag v3.0 -Signed -Apk ./build/Liuguang-Cinema-Android-3.0.apk
./scripts/New-NativeSourceArchive.ps1 -Destination ./build/Liuguang-Cinema-Android-3.0-native-sources.zip
```
