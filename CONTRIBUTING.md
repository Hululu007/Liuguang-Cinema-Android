# 测试与发布

## 代码入口

- `app/src/main/java/cn/liuguang/cinema` 下的 `CinemaModel` 管理导航、请求和片单。窗口布局、键位和焦点在 `ui`，播放会话、缓冲与预取在 `player`。
- `data` 负责目录、记录、网盘和网络访问。受信任的目录组件在 `catalog` 的隔离进程运行。跨端配对、站点代读和同步在 `link`。播放、搜索或切换仓库前先取消过期任务，旧会话不能覆盖新选择。
- 以目录返回的能力判断按钮和文件夹。独立 `action` 优先于 `cate` 对象和普通作品，不能用片名或共用的占位编号去重。仅在用户点击时分发。类型 3 回到原站点组件，类型 4 只访问当前接口的同源公网地址，禁止重定向、账户头和自动重发。不要把操作内容、配置或授权数据传给配对设备。
- `CatalogCommandsTest` 覆盖同名作品、重复占位编号、无编号动作、非法指令和同源限制。使用空账号的独立调试包 `cn.liuguang.cinema.qa.debug`，其中 `WebMediaDeviceTest` 只连接模拟器内部的回环服务。使用 `DirectoryInventoryDeviceTest#scenarios` 的 `-e cardShapes 1` 选项可复查目录字段分布，只查询首页和分类，不触发详情、播放器和动作。只记录封闭的字段名、类型和数量。音乐、有声书及广播按音频缓冲、持续推进、停顿和跳时复验，不要求视频帧。
- `app/src/main/assets/tokens.json` 与[电脑端设计文档](https://github.com/binchen6/Liuguang-Cinema/tree/main/docs/项目经验/专题/多端设计)一起维护。布局要分别验证点播空仓、仅直播、已导入点播三种状态。只用示例仓库和自己获准使用的测试媒体。
- 不要提交账号、接口密钥、测试数据、下载文件和签名材料。排查时先去掉 URL 参数、请求头、配对信息、用户路径和媒体标题。

## 复用工具与测试数据

使用同一套已安装的 JDK、Android SDK、Gradle 用户目录和 FFmpeg。提交中不包含这些工具。优先运行增量任务，依赖齐全时可加 `--offline`。不要把 `clean`、创建虚拟机或下载系统镜像放进常规测试步骤。固定手机、小屏、平板和电视布局测试配置，启动只读实例，单次测试数据用完即清。电视布局不能替代真机遥控器与解码验收。

用 PowerShell 7.2 及以上版本生成合成样片。目录 `qa-private/fixtures` 跨版本复用。生成器会检查脚本、编码器、参数、输出文件及分片的 SHA-256，变化后重建对应样片。可以用 `-Force` 主动重做。定制目录请加 `-OutputDirectory`。关掉一次性服务、移除本轮端口映射并清理临时报告，保留共享素材和正式归档。

## 动效、连续调节与系统深浅色

手机根标签统一经过 `JoinedPages`，`PageStrip` 处理拖动、松手、取消和中途改向。层级页用 `pageTravel` 控制上层，系统返回进度使用同一时钟。扫码相机独立 Activity 只共享图标，按 [SharedViewKit](https://gitee.com/itgsa_sharedviewkit/SharedViewDemo) 能力与坐标元数据决定是否接入。更新构件时同步检查下载脚本与 Gradle 内的摘要、许可、最小系统版本和无协议时的系统回退。

`CinemaSlider` 集中定义轨道、拇指、缓冲、键盘和读屏行为。新场景在 `RailUse` 添加规格，保持触点、命中区和滚动位置不变。设置页优先使用 `SettingRail`，加减步长只影响按钮。界面字号拖动限于样张预览。跟随系统的两套选择、字号的小数范围及旧值兼容由 `Appearance` 和 `TextSizes` 管理，修改时一并检查本地重置、备份和恢复。

隔离游客包用 `-PisolatedQa=inventory` 构建，`-PisolatedQa=true` 的回归包可能已有真实账号。只读模拟器可使用 `AppearanceDeviceTest` 的 `-e appearanceQA 1` 和 `NavigationRenderTest` 的 `-e renderQA 1`。设备帧间隔使用 `NavigationDeviceTest` 的 `-e motionQA 1`，按需加 `-e timing 1` 查看首帧分段。用 `-e localTargets 1 -e shortMotion 1` 仅采集本机点击目标，单独测外部触摸，避免把界面自动化等待算入帧时间。测量用 `-PmeasureMotion=true` 关闭游客包调试标志。分别记录运行时编译状态、刷新率、首次和重复操作。帧提交时长包含流水线等待，不能直接取倒数当作实际显示帧率。

电视候选使用 `TvCatalogPredictionsTest` 和 `TitlePronunciationsTest` 检查满片单、未授权站点、片库词与同名来源。用 `LocalProxyEndpointTest` 验证同类公开地址、端口与代理回调、编码地址和越界拒绝。用 `BiliWebPageTest` 检查官方分集、分 P 和错误地址。真机目录回归可用 `-e official 1 -e item 3` 从第四张起找最多十个条目，命中官方页才测试首集。将 `-e diagnose 1` 和 `-e decode 1` 分成两次运行，前者可能再次查询组件，后者必须使用正常播放链路。

### 封面与进度

- 仅在 inventory 游客包用 `-e coverQA 1` 跑 `CoverFlowDeviceTest` 与 `PosterGridDeviceTest`。前者在回环 HTTP 服务检查首图、内存复用、同图并发、取消、跨端口重定向。后者用实际 `Artwork` 校验网格翻页前后中心像素。遇见 `foreground-request` 且系统拦截后台启动，可显式启动该游客包内的 `androidx.activity.ComponentActivity`。截图同步开销计入网格耗时，不能和网络耗时直接比较。
- 观看记录与收藏变化时仅使本机相应索引失效。用 `MediaIndexTest` 覆盖并发清空、同集别名歧义、不同设备存储隔离以及大列表复用。切源、授权和取消后检查旧结果不能覆盖新界面。
- 七仓按组件类型和用途分层抽取。分别记录首页、刷新、分类、搜索、详情、分集、出画和音频推进，区分不提供此功能、未抽到、上游错误和应用缺陷。同类问题保留样本与原始结果，修复或环境改变后再针对性复验。保持站点原顺序和动作。

### 七仓抽测范围

以下两组均为旧版抽测，不能用作 3.2.3 的通过数。复验时按当轮清单逐仓、逐站记录尝试数和成功数，清单变化、复测与仓外样本单列。按[目录兼容验证](qa/目录兼容验证.md)区分组件加载、首页、分类、筛选、搜索、详情、分集和设置交互。按[媒体响应分流验证](qa/媒体响应分流验证.md)区分原站返回地址、实际媒体响应和解码。视频需要同时观察出帧、音频输出与进度推进，纯音频另记。

七仓历史索引包含 636 个入口，按站名和用途筛出 165 个主站候选。跨轮次曾取得播放地址的有 121 个，实际渲染视频帧并输出音频缓冲的有 113 个。同一轮有推荐、刷新、分类、搜索、详情、选集、地址和音画，且进度推进至少一秒、未记到解码失败的有 64 个。

另一次在备用机重读 639 个入口，每仓另抽 3 个。21 个样本中 19 个返回首页或分类，13 个返回地址，11 个观察到音画。两组样本有重叠，不能相加。结果只反映当时的选片、线路和账号状态。纯音乐检查音频，工具和登录入口检查交互。短测不代表完整观看或全部站点可用。

## 网盘分片与电视推送

WebDAV 与网盘预读的设置值、常见边界、受控样片命令及实测数据见 [WebDAV 与网盘并行读取](qa/WebDAV与网盘并行读取.md)。`CloudSettings` 以连接数和单块上限识别预设，预读策略沿用已有的开关与数值参与偏好同步。复测保守、稳定、激进、自定义和恢复默认，保留旧版自定义组合。另查播放器缓冲倍数、单连接、无版本标识、原站忽略范围、跨域重定向和切集取消。协议回环、模拟器与真机解码分别记录。

用 `./gradlew.bat --offline -PisolatedQa=true :app:testDebugUnitTest --tests cn.liuguang.cinema.CloudPlaybackTest --tests cn.liuguang.cinema.CloudRangeProxyTest --tests cn.liuguang.cinema.DavReadAheadTest --tests cn.liuguang.cinema.TvPushServerTest` 验证实际回环 HTTP。分片样本使用固定随机种子，避免对齐偏移时文件头和目标分片恰好相同。覆盖错误的 200、206、分片截断与超长、版本变化、探测失败、前缀已发送后的回退、乱序完成、缓冲区复用，以及读端离开后取消阻塞请求和释放额度的时机。

当上游忽略非零 Range 并以未声明长度的 200 返回整文件时，只有验证强 ETag 一致后才沿用探测长度。从文件开头顺序跳到目标偏移，只返回请求区间。小范围读完再发头，末尾校验截断或超长。重复版本头或相互矛盾的 Content-Type 不能作为拼接依据。电视端接收成功后的导入由当前应用会话处理，避免关闭扫码页时丢失已接受的任务。

在已授权的空白回归设备安装 `-PisolatedQa=true` 的 debug 与 androidTest 包后，用 `adb -s $serial shell am instrument -w -e localTransfer 1 -e class cn.liuguang.cinema.LocalTransferDeviceTest cn.liuguang.cinema.qa.debug.test/androidx.test.runner.AndroidJUnitRunner` 验证 WebView 文件上传、Media3 定位与 Android 上的播放模板解析。两个服务仅监听回环。测试不需要真实仓库、网盘登录和相册。

`TvPushPayload` 统一生成网页和接收端限制。文件、文本按原内容的 UTF-8 计量。单个 JSON 请求允许最坏情况下每字节六字符转义，另留 4096 字节给字段名、会话与文件名。服务端必须验证令牌、完整体长、UTF-8 和解码后的大小，再进入导入回调。解码并发上限为四个连接，同时处理的请求体合计不超过一个最大封装的字节数。超过并发额度会提示稍后重试。退出推送页时撤销原令牌和未完成的上传，已接收的播放请求可发完回执。

## 弱网、画质与账号边界

- 用 `./qa/Test-Hfr.ps1 -Serial $serial -Case fixed,weak` 分别测固定的 240、480、720 三档和限速下的自动切换。固定组记录视频帧、音频输出、实际推进和轮询最大间隔，自动组同时检查换档和再次缓冲。`-e diagnoseStall 1` 只在合成视频测试的界面连续超过 1.1 秒未响应时限量采集主线程和播放线程的方法名。模拟器硬件解码器和手机硬件解码器结果须分别报告。
- 对隔离回归包运行 `./qa/Test-Hfr.ps1 -Serial $serial -Case baseline,normal,burst,scarce`。记录实际刷新率、播放帧、渲染丢帧、跳帧、音频欠载和缓冲次数。额定刷新率不能替代实际帧数。对比关闭和开启弱网优化的快网组，再核对短时抖动、持续带宽不足和恢复。不要代用户修改系统刷新率。
- 另用无账号游客包运行 `./qa/Test-Hfr.ps1 -Serial $serial -Case reject`。分别验证拒绝、慢请求取消、错误内容回退和成功切换。两类测试各自复用对应素材和端口，不可同时占用同一端口。
- `VaultDeviceTest` 用临时存储校验代查与显式组件凭证复用、同仓同摘要批量授权、账号更换、单站解除、全局退出与偏好修改时间。旧代查授权不得自动提供明文；关联存储不包含 Cookie。测试只使用合成凭证，不读取真实 Cookie。对已授权的回归包，可为 `LoginFlowDeviceTest#authorizedBiliSources` 指定 `-e verifiedPlayback 1 -e verifyIndex 1 -e pinStart 1`，核对指定档起播、手动换档和回到自动时的实际帧与音频解码器。视频输入格式可以早于画面数秒改变，验收须等帧回调并同时核对欠载与再缓冲。`player.VideoSwitchDeviceTest` 还覆盖合并音轨 ID、首字节耗时缺测时的缓冲计算、失败通知去重与旧会话隔离。

## 账号与游客分开复验

先按[组件账号验证](qa/组件账号验证.md)核对仓库、组件摘要、服务、账号与授权方式。分别测试「优先使用本站的播放方案」默认开启和主动关闭。前者由站点先处理分享和磁力，后者复测可由应用处理的未关联分享和磁力，并确认 UC 与明确授权的线路仍交给站点。另测[宿主网盘直连](qa/宿主网盘直连验证.md)。每种入口分别记录所选分集、媒体响应和解码结果。

按[脚本代查](qa/脚本授权代查验证.md)验证手动进入、设置操作和原词原页搜索，排除预加载、远端调用和旧授权。内置 B 站的[媒体库复验](qa/B站媒体库验证.md)须区分登录后的只读合并与额外授权的写入。使用受控回复验证写入，不允许为回归改动真实收藏和观看记录。

若实机已有的站点测试包不是空白，不清空它。联动开发可用 `-PisolatedQa=siteLink` 构建独立的 `cn.liuguang.cinema.sitelinkqa.debug` 及其测试包；七仓场景仍要求 `physicalQa=1`、无账号、无绑定和临时存储。原站点测试包、主应用与账号测试包均保留。切换变体后重新构建成对 APK 并核对元数据。

手机上的回归包已有登录数据时，用 `-PisolatedQa=inventory` 分别构建 `:app:assembleDebug :app:assembleDebugAndroidTest`，安装前核对包名为 `cn.liuguang.cinema.inventoryqa.debug` 及其测试包。不要卸载或清空已有的账号包。两种变体共用构建输出路径，切换后重新检查 APK 元数据。原生目录和模拟器复验使用无账号、未配对的数据目录。

仅在机主明确授权后，原 `-PisolatedQa=true` 的回归包可运行 `DriveReuseDeviceTest#officialDirectoryWithExistingSession` 并传 `-e verifyLocalDrives 1`，按需用 `-e drive QUARK` 等限定服务。只用本机已选账号读取官方个人目录。测试输出不得包含链接、口令、文件名、Cookie 或账号标识。个人目录、分享文件命中和解码输出必须分别统计。离线运行 `CloudEpisodeTest`、`ShareBrowserTest`、`PlayerEnvelopeTest` 和 `AdaptiveQualityTest` 检查协议与选档。

## 目录回调与连续直播

运行 `node qa/test-directory-search.mjs` 可在离线环境核对实际脚本桥接的默认对象与箭头工厂、普通工厂、类、`__jsEvalReturn`、表单、JSON、显式请求头、签名地址、数字直播房间的取号表达式和搜索结果。构造或工厂异常不得重复初始化。需要使用项目已有的 Node.js。另跑 `./gradlew.bat --offline -PisolatedQa=true :app:testDebugUnitTest --tests cn.liuguang.cinema.LocalProxyEndpointTest --tests cn.liuguang.cinema.SpiderProxyServerTest --tests cn.liuguang.cinema.ProxyFrameTest --tests cn.liuguang.cinema.ProxyStreamTest --tests cn.liuguang.cinema.DetailIdentityTest`。

另跑 `./gradlew.bat --offline -PisolatedQa=true :app:testDebugUnitTest --tests cn.liuguang.cinema.DirectoryMediaTest`。用回环代理核对完整 GET、HEAD、开放范围、指定起止范围、后缀与越过文件末尾的请求。组件返回 200 时按完整响应处理。206 必须匹配播放器请求，核对起止位置、总长度和实际字节数。拒绝多范围、重复或冲突的长度头、错位分片与未知总长度的后缀请求。

普通有限帧上限为 16 MiB。可信本机组件的大媒体流走可取消管道。非零偏移可能从任意字节开始，不能按 `#`、`[`、`{`、`<` 判断为文本或重写片段。以 `#` 开头的 17 MiB 非零偏移响应须能整段读完。另测小帧的字节保真、完整 HLS 清单的代理地址改写和取消后重新定位。用 [目录组件复验](qa/目录兼容验证.md)中的原生窗口用例补验跨进程读取。

组件的本地地址只可作为当前站点的回调指令。直播需用完整 FLV 头确认，不能只信 MIME。仅在 200 响应的 9 字节直播头已核实时清除旧长度、旧范围，并兼容 FLV 类型别名。完整 HLS 改写后重新计算输出长度。检查播放器提前退出、切换来源、撤销授权、上游中断和下一次请求。专用空白设备的 `DirectoryInventoryDeviceTest#scenarios` 配合 `-e decode 1 -e line 0 -e sampleMs 68500` 可将单个样本延长至 68.5 秒，跨过普通目录响应超时和套接字空闲检查。只在已授权且不计流量的网络上使用，记录视频帧、音频缓冲和实际推进时间。

## 订阅与播放复验

用 `LiveImportTest`、`RepositoryInputTest` 核对 M3U、TXT、JSON、直播分组和同频道多线路。分别用网络列表、粘贴文本、本地选择的文件检查相对地址、重复频道、私有路径和 HLS 媒体清单误判。脚本另按 [UZ 视频扩展验证](qa/UZ视频扩展验证.md)复验，清单导入、用户授权、沙箱返回条目和实际出画分开记录。

`SearchProgressTest` 检查目录冷启动、翻页和取消。在最多两个站点的首轮搜索里，只有本地目录的第一页超时才可在原并发限制下追加一次 2.8 秒的请求。重试过程仍由原查询持有，切仓、切词或更换范围会取消。结果页从全屏或小窗返回时核对状态栏反差、当前来源及其进度。

用 `SubscriptionManifestTest` 检查顶层数组、嵌套对象、带转义或实际换行的标签、直播内联频道、重复站点、镜像识别和取消。用 `SubscriptionDeviceTest#publicManifest` 可在独立游客包传入 `subscriptionQa=1`、`manifest` 和可选的 `uz=1`，只取公开清单并汇总数量。不要在参数里传入私人令牌或在仓库里保存实际订阅。这个用例跳过目录准备和片库写入，不能代替播放测试。

`SubscriptionBranches` 按层读取，最多 120 个地址，保留单个输入的失败提示和批量输入的部分结果。主备合并要求同级、明确标为备用或镜像、至少两个唯一名称匹配并达到较长列表的三分之二。相对路径基于响应地址，历史和授权仍按原地址区分。手机和电脑统一使用相同的仓库请求标识。清单不能借嵌套地址读入设备本地文件。

目录预算按原始文本编码为 UTF-8 后的字节数统计，每次展开和本机目录总量上限为 64 MiB。联动批次中的仓库内容预算为 24,000,000 字节。测试需覆盖中文、表情、JSON 转义、上限前后各一字节，以及旧目录超限时仍能删除或缩小。

`PlayerDeviceTest#hlsSplicesAndClock` 核对带插播的可控 EXO 清单，记录实际分片请求、净化时长、换档、续播与主动定位。另测无标记正片、独立音轨、字幕、加密、直播和不连续时间线。弹幕同时覆盖电视剧与同名动画，手动选源后再切集。小窗往返检查播放位置和返回层级，分享测试停在系统面板。

## 偏好迁移与设备联动

配套 Windows 3.2.0。按[联动进度验证](qa/联动进度验证.md)分别核对局域网、USB 和仅经典蓝牙。检查新配对、保留旧选择、单向与双向授权、打开记录、切集、断线恢复及无痕。连接成功后另测浏览、互动、解析和实际播放。仅局域网或 USB 可测试用户单独允许的媒体转发。

目录联动新增卡片类型时，复验 `LinkedBrowseTest`、`NativeShelfCardsTest`、`DetailIdentityTest` 和 `LinkedEpisodeTest`。`browseCards` 由电脑握手提出，手机按已授权站点确认。无编号推荐只共享显示信息，文件夹使用独立只读句柄，详情身份只取手机保留的原始卡片。站点交互仍须单独授权。详见[目录兼容验证](qa/目录兼容验证.md#联动目录卡片)。

联动原生入口用 `phoneEntry` 协商。按[原生窗口接力](qa/目录兼容验证.md#联动原生窗口接力)分别验证协议、手机前台提示和组件实际保存。回归要包括旧端兼容、无标签内嵌表单、二维码、拒绝、断开和取消后重放。仅收到手机接手回执时，不能认定设置保存成功。

`LinkedChoices` 校验通用字段。`pref.v2.<id>` 的值为带 `value` 与 `at` 的记录，按字段记录 UTC 毫秒，时间偏移按毫秒、比例按小数传输。显式重置用 `~` 表示。作品的重排和跳过时间单独核对。用 `PreferenceInteropTest` 比较 `app/src/test/resources/preferences-v2.txt` 与 Windows 同名测试数据，复验旧值迁移、同时间戳、多次同步、断线重连和正在编辑的滑动条。用户凭据、系统权限、脚本信任与实际媒体文件均不进入偏好数据。

联动人验单独跑 `LinkedBiliReviewTest`、`LinkInteropTest` 和 [VerificationDeviceTest](qa/组件账号验证.md#b-站官方验证与复用)。Windows 配套运行 `scripts/test-site-link-jvm.ps1`，单独 JVM 报告中的跳过不计为协议通过。核对同一会话合并请求、手机主动打开、过期、授权变化、断线后旧网页退出，电脑仅获得封闭的状态，禁止发送网页、凭据或验证码。登录过期、内容权限和人工验证应分别给出处理方法。

## 在本地验证

按[项目首页](README.md)获取固定版本的字体和控件，运行单元测试、lint、编译与测试 APK 构建。可用以下命令准备一套隔离的模拟器数据。需要提供支持 libx264、AAC 和 libmp3lame 的 FFmpeg，以及支持 ES 模块的 Node.js。

```powershell
pwsh -File qa/make-media.ps1 -FFmpeg (Get-Command ffmpeg).Source
node qa/fixture-server.mjs qa-private/fixtures/media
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
| `PlayerDeviceTest#davBuffersAndSeeks` | `-e media 1`，实体机另加 `-e physicalQa 1`，用独立传输验收包和 41791 样片服务 | [WebDAV 限速回环对照](qa/WebDAV与网盘并行读取.md)分别记录首帧、播放余量、跳转恢复、音视频输出及上游并发 |
| `PlayerDeviceTest#inAppVideoAndPerEpisodeComments` | `-e media 1`，使用独立游客包和 41791 样片服务 | [应用内小窗与分集弹幕](qa/应用内小窗验证.md)检查画面与进度、暂停、恢复、关闭、切集和禁用小窗。系统画中画另测 |
| `SettingsFlowDeviceTest` | `-e settingsMode Small`，另测 `Phone`、`Tablet`、`Tv`，`-e enlarge 1` 使用 125% 字号 | 各自固定模拟器的空白 QA 包。检查 24 个分组、逐行文字边界、跨页定位、左栏与内容的焦点往返。仅测试游客可加 `-e screens 1` |
| `PlayerDeviceTest#unmarkedLiveWindowAndVodResume` | `-e media 1` | 本地滚动 HLS 的最早分片返回 410，验证无直播标记、点播续播、过期进度再进直播 |
| `VideoMenuDeviceTest` | `-e videoMenu 1` | 播放菜单按钮、暂停意图、实际渲染视图和测试色条 |
| `RemoteDeviceTest` | `-e remote 1`，使用横屏 SDK 隔离游客包和 41791 样片服务 | [电视遥控器验证](qa/电视遥控器验证.md)覆盖字幕、弹幕、长按和微调、分栏全屏、小窗恢复、选集与换台。另用 `RemotePlaybackTest` 检查时间步进和设备识别 |
| `FeedDeviceTest` | `-e feed 1`，使用独立调试包，不需要目录服务 | [信息流与回顶验证](qa/信息流与回顶验证.md)覆盖短页滑动、请求计数、回顶和电视焦点。用 41792 目录服务另测实际页面 |
| `ReadingDeviceTest`、`OfflineMediaDeviceTest` | 使用获准的独立调试包，按阅读记录选择测试分支 | [首次阅读与离线播放](qa/首次阅读与离线播放.md)覆盖前台倒计时、即时拒绝、协议更新、桌面组件清理、本地文件确认、静态和动态 DASH、恢复联网时丢弃已取消的操作 |
| `TelevisionDeviceTest` | `-e systemTv 1` 验证自动识别。宽屏 AOSP 隔离游客包可用 `-e tvMode 1` | 从空配置按方法验证。后者由设置进入 TV 布局，只在专用模拟器识别并关闭系统首次全屏教学。检查 1080p 浅色与 720p 深色大字。九键确认、混输、歧义、演职员预览、菜单范围、结果回焦均须检查发起请求次数。标题与选源提示逐行核对末字和可见边界 |
| `PictureDeviceTest` | `-e picture 1` | 合成片、显示能力与路径判断、开关切换及输出帧，需先准备下文中的文件 |
| `ExternalPlayerDeviceTest` | `-e picture 1` | Android 10 及以上由独立测试 APK 接收视频，检查内容授权、起播位置及返回暂停状态 |
| `PlayerSettingsDeviceTest` | `-e videoMenu 1` | 在空白调试配置中检查默认值、弹层选择与关闭 |
| `SettingSummaryDeviceTest` | 无额外参数 | 检查「我的」页长仓库计数、版本与联动状态。限制实际栏宽，验证换行、最后一个字符和相邻控件边界。另在系统大字号下浏览到页尾 |
| `VaultDeviceTest` | 无网络，调试包 | 在真实 Android Keystore 读回 8 KiB 到 2 MiB 的多段记录，检查长度、篡改、截断与错用记录名；分集保留最近 30 条、旧集名归一化续播与无痕不写入 |
| `LinkedDeviceTest` | 单独运行 `nativeDirectoryLibrary`、`sameKeyDoesNotExposeAnotherDirectorySession`、`directorySessionBoundaries`、`parsesBluetoothOnlyAndDualRouteInvitationsOnAndroid` | 测试目录原生库、同名键隔离、取消重进及蓝牙和双通道邀请，不写出邀请文本 |
| `LinkedDeviceTest#synchronizationVisitsAllLocalBookmarksAcrossSessionRecreation` | 仅空白调试配置 | 每次发送后重建会话，检查 1,000 条记录不回绕，中断前后游标、空应答与最终余量 |
| `DirectoryInventoryDeviceTest#inspect` | `-e inspectSources 1`，可加 `-e tools 1` | 只读七仓清单与特殊站点协议，不加载组件 |
| `DirectoryInventoryDeviceTest#scenarios` | `-e scenarios 1 -e maxSites 16`，可加 `-e siteFilter 玩偶` | 专用模拟器中自动启用、首页、刷新、分类、搜索、详情与播放地址解析；加 `-e decode 1` 才验证真实解码。另加 `-e recover 1` 验证同集空地址和 404、410、超时后的有限换线，原线路失败及换线结果分别留档。`-e dns ali` 仅在本次进程使用选定解析，退出恢复。`-e wallpaper 1 -e window 1` 单站验证预览、保存及重读，缺图也算失败 |
| `PlatformDeviceTest` | 无参数 | 核对澎湃OS / 原生 Android 识别、焦点与实时通知构建、桌面双小部件刷新及已安装官方网盘/B 站客户端的签名与深链解析 |
| `HomeDeviceTest#immersiveCatalogSurfaces` | `-e catalog 1 -e header 1 -e palette all` | 手机上分别启用手势、三键、挖孔屏。四主题逐个验证海报、吸顶、回滚三态的图标、触控安全区和分类接缝，保存到调试包的 `files/header` |
| `RepositoryAddressDeviceTest` | `-e configTest 1 -e batch 1` | 专用模拟器依次验证批量导入、单独导入、刷新与加密存储重读。仅请求本人允许测试的配置 |
| `StageReviewTest` | `-e review 1 -e palette all -e pages empty,liveOnly,catalog,detail,live,player,land,playback` | 检查四套主题与横竖屏。输出放在模拟器调试包专用的 `files/review` |

Android 8 的大记录回归使用系统 Keystore。密文继续使用 v1 的 12 字节随机 IV、原记录名作为附加认证数据和整条记录的 16 字节认证标签。用 16 KiB 输入分段，结束时验证长度。解密成功前不暴露任何片段。升级测试使用上一版正式签名 APK 和非空数据，不得卸载、清数据或换密钥。

仓库回归要分清用户直接输入的地址、集合发现的子地址与电脑同步地址。后两类在首次读取、加密存储重读、手动或定时刷新、备用地址和重定向时都保留公网限制。用 `RepositoryRefreshTest` 检查旧记录兼容及本机测试服务器的请求次数。配置读取与刷新不执行仓库组件；本机导入完成后应用可后台预热并自动启用组件，首次目录请求按需补齐。声明摘要和固定 SHA-256 必须通过，电脑同步来源仍需单独授权。不要把真实仓库、访问凭据或测试输出放进提交。

电视搜索用例依赖本地目录与媒体样例。分别运行 `TelevisionDeviceTest#searchWithNineKeys`、`#immediateImeInitialsAndMixedSpelling`、`#confirmInputAndSearch`、`#menuScopeAndAmbiguousInitials`、`#fourthLetterAndEditing`、`#remoteHistoryAfterScroll` 和 `#searchUsingRemote`。核对请求次数、系统输入法、返回、跨站复用和首个结果焦点。用 `DT` 验证真实片单的预测海报可直达详情，返回后焦点停在原卡片，上键回到候选词。确认前两个站点都不应接到搜索，确认后各有一次。另用 `HomeDeviceTest#automaticRoutesRecoverMissingUrlAtTheMatchingEpisodeOnly`（`-e catalog 1 -e media 1`）核对手动、自动、进度、清晰度和出帧。用 `PlayerEnvelopeTest`、`RouteRecoveryTest`、`TitlePronunciationsTest`、`TvKeypadTest`、`CatalogMemoTest`、`DirectoryProtocolTest`、`OpeningShelfTest` 检查发音、分类、账号和缓存边界。

目录兼容检查用 `DirectoryCompatibilityTest` 和 `PublicLookupTest`。原生库另跑 `LinkedDeviceTest#nativeDirectoryLibrary`、`#nativeLibrarySurvivesTwoRepositoriesAndSessionRecreation` 与 `#nativeLibraryCanUseMatchingHostDependenciesOutsideRepository`，在同一实机进程核对单仓、双仓同库及清理会话后重读。会话专属只读 ZIP 映像使用内容校验缓存，结束后只回收本次副本；实机拒绝硬链接时不修改系统保护。`.so.数字` 依赖保留，ABI、缺库、符号、JNI、命名空间和格式错误须分别说明。同时检查首页主列表、补充推荐和分类。只有状态提示的结果不能作为影片，仍然有效的分类和筛选要保留。对同名等长的原生库换版及同长度 ZIP 损坏分别复测。网络检查应实际构建加密 DNS 客户端，核对独立目录进程、对端隔离进程和默认系统解析的边界。

拼音索引在 `app/src/main/resources/cinema/mandarin.tsv`，来源和许可见 [第三方组件](THIRD_PARTY.md)。只在维护数据时运行 `./scripts/New-MandarinIndex.ps1`，脚本复用已校验的本地 Unihan 压缩包。普通构建无需下载或重复生成。发布前核验 APK 中的表和许可。

联动回归要在无痕关闭、未配对的空白调试配置中运行。可先运行 `VideoMenuDeviceTest`，保留同一配置再运行 `LinkedDeviceTest#windowsService`（由电脑端 `scripts/test-site-link-android.ps1` 提供临时邀请）。播放和遥控用例通过 `PlaybackTestSettings` 保存并恢复临时参数，包括无痕开关。联动测试会先确认本地已记录 41.412 秒。若前一用例遗留无痕，联动测试应直接报错，不得代替用户关闭隐私保护。电脑脚本的 `-BulkSync` 仅接受新建的隔离游客数据，初始 580 条电脑收藏和 1,020 条安卓收藏，两端均要核对实际条数和重连。虚拟蓝牙使用两台固定只读模拟器，`Test-AndroidRadio.ps1` 仅确认测试机之间的系统配对。实体设备需人工确认。

提交与正式发布前以正常入口人工检查实际应用的导航、全部菜单与设置分区、滚动、键盘输入、返回、横竖屏、深浅主题、小屏及大字；测试用例只作辅助，不作为人工验收的替代。预测返回分别检查取消和完成；标准 Material 规格不等同于 OEM Activity 转场。系统权限拒绝与真实设备授权需另行核对。单元测试、模拟器解码、真实设备显示和用户听感要分开记录。实物蓝牙、USB 数据线（ADB 反向隧道）、HDR、振动、网盘登录等场景要有相应的设备或测试账号。系统适配页人工分开检查真实能力、五类静态示例与通知演示，核对未知下载总量、暂停、完成、联动等待和授权失败。静态示例或模拟器通知不能证明 HyperOS/ARM 真机支持；Media3 原生媒体通知不作为自定义岛替换。

## 画质回归

使用支持 zscale、libx265、libaom-av1、libvpx-vp9 和 libx264 的 FFmpeg。本地生成的图案只用于判断像素、控件与解码路径。每次使用下面的命令前，核实目标是专用测试机。

```powershell
$encoder = (Get-Command ffmpeg).Source
./qa/make-picture-media.ps1 -FFmpeg $encoder
./qa/make-picture-media.ps1 -FFmpeg $encoder -AlternateCodecs
./qa/make-picture-media.ps1 -FFmpeg $encoder -Calibration
$target = '/sdcard/Android/data/cn.liuguang.cinema.debug/files/picture'
adb -s $serial shell mkdir -p $target
Get-ChildItem qa-private/fixtures/picture/*.mp4 | ForEach-Object {
    adb -s $serial push --sync $_.FullName "$target/"
    if ($LASTEXITCODE) { throw "无法传输 $($_.Name)" }
}
$runner = 'cn.liuguang.cinema.debug.test/androidx.test.runner.AndroidJUnitRunner'
$case = 'cn.liuguang.cinema.PictureDeviceTest'
adb -s $serial shell am instrument -w -r -e picture 1 -e decoder soft -e calibrate 1 -e class "$case#referenceSwatches" $runner
adb -s $serial shell am instrument -w -r -e picture 1 -e decoder hardware -e requireSmooth 1 -e class "$case#uhdDirect" $runner
```

- 无 HDR 输出的设备上，用 PixelCopy 比较 BT.709 参考片与 PQ、HLG 还原后的 8 个灰阶和 8 个彩色块。校准默认 AV1，可指定 `-e chartCodec VP9` 或 `-e chartCodec 8`。后者只核对 8 位传递函数。播放中切换用 `#hdr10` 与 `#hybridLogGamma`，默认 HEVC Main10。用其他解码器时明确加 `-e signalCodec AV1`、`VP9` 或 `8`，单独记下解码器、实测路径、输出帧与误差。
- `#ijkMotion` 用含连续 B 帧的 60 fps 测试片检查 IJK。加 `-e decoder hardware` 或 `-e decoder soft` 分别测量，需要用 4K 样本时加 `-e ijkUhd 1`。两张 PixelCopy 取样需有变化。开启 `-e requireSmooth 1` 时，14 次 IJK 帧率读数的中位数需达到 57 fps 且无再缓冲。记录实际内核和解码器。IJK 的瞬时帧率不能替代 EXO 的累计丢帧计数。
- `#sdrEnhancement` 在同一静态图卡上比较直出、零强度 GPU 和增强输出。单独检查像素原点偏差、局部峰值、边缘能量、平坦区域和亮边。零强度对照还需满足零位移和同位置边缘对比提升。4K60 用例取约 7 秒窗口，严格判据为每秒输出至少 57 帧、丢帧率不超过 3%、无再缓冲。记录解码器与实测结果，包括未通过的窗口。模拟器的图案和能力判断均不能证明真机长播、杜比视界或 HDR 屏幕实际输出。真机应分原生屏、外接 HDR 屏和 SDR 屏实测，切换时检查音画与灰阶。
- 配置验证输入应仅通过管道写到调试包的 `cache/qa-configs.txt`，每行一个已获准测试的地址，至多 12 个。默认仅在专用 SDK 模拟器上用 `run-as`。经用户授权可用独立无账号 `cn.liuguang.cinema.qa.debug` 加 `-e physicalQa 1` 在真机复验。组件回放还校验原仓来源和 `-e componentSha` 摘要。测试后清除临时配置和组件。不得把地址放入命令参数、仓库或报告。用例消费后删除输入，使用临时加密存储，不加载目录组件。逐站搜索与解码要另外验证。

## 断网后回到点播

- 先启动本地目录服务，在模拟器中导入测试仓库。关闭应用，在模拟器上断开唯一的网络，再冷启动。首次读取应出现「网络已断开，恢复连接后自动重试」。重新连接，确认目录请求只增加一次，仓库、搜索、详情与播放计数不变。
- 仅当直连站点读取首页或新分类遇到连接错误，且系统没有默认网络时，才登记本次失败。HTTP 403、503、证书、内容格式、授权错误以及追加分页保留手动重试。Android 3.0 的正式包在断网冷启动后仍需手动重试。
- 只有点播页在前台时才监听[默认网络变化](https://developer.android.com/develop/connectivity/network-ops/reading-network-state)。安卓 8 起用链路属性回调确认地址可用，等待 650 毫秒避开瞬时抖动。局域网目录可以在没有公网验证的网络上恢复。回调里不调用同步网络查询。网络恢复、手动刷新、切源和退出前台均撤销监听。
- 恢复前核对当前页面、仓库版本、站点实例和授权。断开时先切到「我的」，恢复连接不应在后台取片单。回到点播页才补一次。再次断开并换站后只应出现新站结果。等待时更改共享设置，提示应立即切换为手动重载，恢复后不发旧请求。页面重新测量也不能自动续读第二页。用户向上滑动到列表末段后才继续翻页，电视用方向键向下浏览列表或向右浏览片架。对照「失效目录」返回的 HTTP 503，不应进入自动重试。

## 覆盖升级与检查更新

- 公开前用 `Test-ReleaseApk.ps1 -Signed -UpgradeFrom` 核对[包名、签名与版本](https://developer.android.com/google/play/app-updates)。3.2.3 的基线是上个正式版 3.2.2，版本码应从 `30202` 升到 `30203`。不能用调试包验证升级。
- 在固定的手机、电视只读测试实例中，安装上个正式版并记录 UID、首次安装时间。导入测试仓，收藏一部影片，播放非首集，暂停后记下线路、集号和进度。另测一项非默认设置。联动复验使用独立电脑配置，配对后先停止同步，避免重建数据。
- 用 `adb -s $serial install -r $apk` 在同一 Android 用户下覆盖安装已校验的草稿 APK。不要卸载、清数据、恢复备份或重新导入。核对 UID、首次安装时间、版本码和本地数据，恢复网络后检查目录、续播和自动重连。仅保留脱敏结果。
- 公开后从保留旧版的独立实例打开「我的 → 关于流光影院 → 检查更新」，核对目标版本、发布页、下载与系统安装器。新版再次检查不应提示升级。域名解析受限时核对备用 DNS。另用 `ExternalMediaDeviceTest` 检查文件名、超时、删除与取消后的旧结果。

## 发布正式版

运行 `./scripts/Test-ReleaseDocs.ps1` 核对版本记录、签名示例、原生源码链接及相对路径。主分支与标签在编译前也会运行该检查。

Linux 构建复用 Gradle 依赖缓存。CI 限制为两个工作线程，Gradle 堆上限 5 GiB，Kotlin 编译在同一进程运行。打包失败时检查 `--stacktrace` 输出。单凭 `IncrementalSplitterRunnable` 的任务名不能断定原因。本机继续使用工作区已有的增量构建配置。

1. 核实远端分支与标签，更新 `versionName`、`versionCode`、版本说明、原生依赖表及摘要。主分支的[构建工作流](.github/workflows/release.yml)需通过。确认新标签尚不存在后建立同名正式版草稿，保留空附件。
2. 为已验证的提交推送新标签。标签构建会核对草稿、重新构建并校验 APK。下载当前提交的 `Android-verified-<SHA>` 归档，逐项比对 `commit.txt`、未签名 APK 与 SHA-256。签名密钥不进入 CI。
3. 在维护者的 Windows 账户下用 PowerShell 7.4 运行下方脚本。首发创建全新身份时才传 `-Initialize`。同一应用后续升级必须保留原签名。密钥存放在用户目录的 `.android/Liuguang-Cinema-Android-release`，密码由 Windows 当前账户的 DPAPI 保护。该密文依赖原用户配置，单独复制到另一台设备不能保证可恢复。由密钥所有者另行制作、验证受保护的离线备份。
4. 用 `Test-ReleaseApk.ps1 -Signed` 核对新旧系统的证书一致。用 `-UpgradeFrom` 传入已核验的上一个正式 APK。构建工具 37 的指纹行前缀按签名方案变化。只匹配证书摘要，不能用公钥摘要代替。验证官方包时传入首页公布的签名指纹 `-ExpectedCertificate`。若缺少本地指纹文件，先从已确认的原始签名包和保管的签名证书核对身份，勿重新初始化密钥。
5. 上传经过签名验证的 APK、原生组件源码包及每个文件的 SHA-256。重新下载草稿附件，确认文件大小和摘要。核对签名证书，在手机与电视测试启动和媒体播放。验证完成后才能公开，复查标签、下载链接和应用内更新检查。失败时保留草稿与日志，不覆盖已推送的标签。

```powershell
./scripts/Sign-ReleaseApk.ps1 -Tag v3.2.3 -Apk ./build/verified/app-release-unsigned.apk -Output ./build/Liuguang-Cinema-Android-3.2.3.apk
./scripts/Test-ReleaseApk.ps1 -Tag v3.2.3 -Signed -Apk ./build/Liuguang-Cinema-Android-3.2.3.apk `
    -UpgradeFrom ./build/Liuguang-Cinema-Android-3.2.2.apk `
    -ExpectedCertificate ec4cfb37ef3e86e0470b4790c6e044832dd37929c41bf2c9a5d625aa7695e429
./scripts/New-NativeSourceArchive.ps1 -Destination ./build/Liuguang-Cinema-Android-3.2.3-native-sources.zip
```
