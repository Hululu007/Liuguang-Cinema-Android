# 流光影院 Android 第三方声明

[MIT](LICENSE) 适用于本项目原创代码。应用不内置视频订阅、第三方站点代码、网盘凭据或厂商授权包。开源库、字体、站点与外部服务分别适用各方的许可与条款。内置文档在「我的 → 关于流光影院 → 第三方许可原文」离线阅读，原文也在[源码树](app/src/main/assets/legal/第三方许可原文.md)中。

## 电视搜索读音表

电视端离线拼音索引使用 [Unicode 17.0.0 Unihan](https://www.unicode.org/Public/17.0.0/ucd/Unihan.zip) 的 kMandarin、kHanyuPinlu 和 kXHC1983 数据，按 Unicode License v3 分发。索引去掉声调、合并重复读音，保留常见多音字。转换程序见 [New-MandarinIndex.ps1](scripts/New-MandarinIndex.ps1)，许可全文收录在应用内。

## SharedViewKit

扫码入口使用金标联盟 [SharedViewDemo](https://gitee.com/itgsa_sharedviewkit/SharedViewDemo) 中的 SharedViewKit 1.0.0.5。参考工程采用 MIT 许可，版权归金标联盟所有。原文收录在应用内许可页。按上游提交 `f7b128fb78b348d89b476ed27e837fe12ce992a4` 固定构件，通过 `scripts/Get-SharedViewKit.ps1` 验证 SHA-256 后使用。源码库不提交下载的 AAR。

## 播放器原生库

应用使用 FFmpeg 项目代码，FFmpeg 采用 LGPL 2.1 或更高版本。与 3.2.0 安装包配套的[原生组件源码](https://github.com/binchen6/Liuguang-Cinema-Android/releases/download/v3.2.0/Liuguang-Cinema-Android-3.2.0-native-sources.zip)和校验值随 APK 一同发布。允许依照适用的开源许可证修改、替换相应库，及为调试这些修改所必需的逆向工程。

- [GSYVideoPlayer 15.0.0](https://github.com/CarGuo/GSYVideoPlayer/blob/v15.0.0/doc/IJK_FFMPEG6_NATIVE.md) 提供 Maven 构件 `io.github.carguo:gsyvideoplayer-ex_so:15.0.0`。Java 绑定来自 `io.github.carguo:gsyijkjava:1.0.0`，对应源码 JAR 一并提供。GSY 与 IJK 的 Android 绑定采用 Apache 2.0，原生播放器与依赖保留各自的许可。IJK 源于 bilibili/ijkplayer。项目未改动这些预编译库。播放器会话、数据源、输出视图及双端联动由本项目实现。
- IJK 的构建输入来自[上游固定版本](https://github.com/CarGuo/ijkplayer/blob/4af4d9f9712efac867eef7de28372c7676335388/init-android-ffmpeg6.sh)。FFmpeg n6.1.7 已包含该分支针对 IJK 的补丁。三组构建参数均禁用 GPL 与 nonfree 组件。OpenSSL 3.5.10 使用 Apache 2.0，libyuv 使用 BSD 类许可，SoundTouch 使用 LGPL。
- 三种 ABI 各含 `libijkffmpeg.so`、`libijkplayer.so`、`libijksdl.so`。核对二进制来源可运行 [Test-ReleaseApk.ps1](scripts/Test-ReleaseApk.ps1)。该脚本还验证 64 位动态库 ELF 和 APK 的 16 KiB 对齐。

| 组件 | 对应源码提交 |
| --- | --- |
| ijkplayer | [4af4d9f9712efac867eef7de28372c7676335388](https://github.com/CarGuo/ijkplayer/tree/4af4d9f9712efac867eef7de28372c7676335388) |
| FFmpeg | [7b4aad19e204f16200e23756e6a3fa9d1b3097d4](https://github.com/CarGuo/FFmpeg/tree/7b4aad19e204f16200e23756e6a3fa9d1b3097d4) |
| OpenSSL | [938b2b47eb2a7c2d12fd0f23aa14b560249883ca](https://github.com/openssl/openssl/tree/938b2b47eb2a7c2d12fd0f23aa14b560249883ca) |
| libyuv | [a0c7dd3e4b095649881f39152655437b8cde1589](https://github.com/Bilibili/libyuv/tree/a0c7dd3e4b095649881f39152655437b8cde1589) |
| SoundTouch | [6bf39cd3bf6b0c156267d12446b0d6bdcfcd53c2](https://github.com/Bilibili/soundtouch/tree/6bf39cd3bf6b0c156267d12446b0d6bdcfcd53c2) |

### 重建与替换

1. 在 Linux x86-64 上准备 Bash、Git、Perl、Make、NDK。解压配套源码包，核对 [New-NativeSourceArchive.ps1](scripts/New-NativeSourceArchive.ps1) 中每个下载文件的 SHA-256。可从上表的 Git 仓库检出相同提交。按 [IJK 构建说明](https://github.com/CarGuo/ijkplayer/blob/4af4d9f9712efac867eef7de28372c7676335388/doc/FFMPEG6.md) 使用固定提交，三个 ABI 的完整参数在 `android/contrib/ffmpeg6/*.flags`。
2. 在 IJK 根目录设置 `ANDROID_NDK`。arm64 和 x86_64 使用 r28c，分别运行 `android/contrib/compile-ffmpeg6.sh arm64` 与 `android/contrib/compile-ffmpeg6.sh x86_64`。32 位 ARM 使用 r22b，运行 `android/contrib/compile-ffmpeg6.sh armv7a`。脚本检查源码标识。应在完整 Git 检出目录内运行，可用对应 tar 包核对具体源码。
3. 取 `android/contrib/build/ffmpeg6-<参数>/output/` 的三件动态库，分别放进本项目的 `app/src/main/jniLibs/arm64-v8a/`、`x86_64/`、`armeabi-v7a/`。移除 `app/build.gradle` 里的 `gsyvideoplayer-ex_so` 依赖以避免重复。不要把不同构建的库混用。
4. 按[构建说明](README.md)安装依赖、构建调试包，或用自己的签名打包。自行编译的文件通常与上游发布版字节不同，官方二进制哈希检查不适用于修改版。使用不同的应用标识以便与官方包共存。

## 其他库和资源

播放器使用 AndroidX Media3 1.9.3，包括 `media3-effect` 的 OpenGL 视频效果接口（Apache 2.0）。项目自有的清晰度和 HDR 转 SDR 着色器随[应用源码](app/src/main/assets/shaders)提供。色彩还原不包含杜比授权解码库。

| 范围 | 来源与许可 |
| --- | --- |
| 界面、窗口与媒体 | Kotlin、kotlinx.coroutines、AndroidX（含 Emoji2 1.4.0、App Startup 1.1.1）、Compose、Material、Material Icons、Media3、AndroidX JavaScriptEngine，Apache 2.0 |
| 传输、图像、检索和二维码 | OkHttp、Okio、Coil、RE2/J、Gson、Jsoup（MIT）、ZXing、JourneyApps ZXing Android Embedded，Apache 2.0 / MIT |
| 脚本隔离运行时 | [Skulpt 1.2.0](https://github.com/skulpt/skulpt)（MIT），由构建脚本校验固定摘要后打包至隔离 V8 沙箱使用，源码仓库不分发预编译文件 |
| 磁力媒体 | [libtorrent4j 2.1.0-39](https://github.com/aldenml/libtorrent4j/tree/v2.1.0-39)，MIT。[libtorrent](https://github.com/arvidn/libtorrent/tree/24a3adf35d3e689bde700371337aad61b160bafa)，BSD。Boost 使用 Boost Software License 1.0 |
| 安全粘贴 | [金标联盟公开粘贴控件](https://www.itgsa.com/documents/6878116550951936)与[示例](https://gitee.com/anquanyinsi/secruityclipboarddemo)。构建脚本向公开下载地址请求 SecurityPasteView 并校验哈希，仓库不分发 SDK 文件。能力不可用时使用用户主动触发的系统粘贴 |
| 字体 | [MiSans](https://hyperos.mi.com/font/) VF 4.009。Copyright © 2020–2025 Beijing Xiaomi Mobile Software Co., Ltd. All Rights Reserved. APK 包含未修改的字体和原始授权协议。项目源码不转发字体包 |
| 交互与资料 | 与[流光影院桌面端](https://github.com/binchen6/Liuguang-Cinema)共用图标、部分放映室插画、多端设计参数和协议语义。TVBox 兼容开发参考 [FongMi/TV](https://github.com/FongMi/TV) 的公开约定，未移植其应用源码 |

## 联网服务

片源、网盘、音乐、弹幕、字幕、投屏及语音服务会按功能访问选定服务商。应用不提供任何厂商密钥。请参阅[用户协议](app/src/main/assets/legal/用户协议.md)和[免责声明](app/src/main/assets/legal/免责声明.md)。
