# B 站发现、播放与媒体库验证

## 可见范围和用户选择

从媒体库的在线服务进入哔哩哔哩。访客可浏览热门、全站排行和动画、音乐、游戏、知识、科技、生活分区榜。输入标题后可切换综合或仅视频，选择排序和时长。输入 BV、av、ss、ep 编号会按编号请求作品。番剧单集只取指定正片，预告、其他单集、标识不符都不能充当成功。遇到官方站点验证时，由用户自行在官方页面完成。无痕浏览不用已登录会话。

发现、收藏、追番、追剧和观看记录都在用户滑动时预加载。手机向下浏览后可点悬浮按钮回到顶部。电视列表获得焦点后，第一次返回先回到顶部，已经在顶部时再退出。授权页、确认框和管理模式优先处理返回。

登录后打开媒体库历史、收藏或 B 站观看记录时，按页读取当前账号内容。历史按观看时间排序，收藏按收藏时间排序。同一条目优先保留本机资料。对普通视频，只有官方同时返回 BV 和 aid 时才合并 av 别名。番剧的 `history.oid` 表示底层视频，不能作为季编号。只采纳明确的季编号、官方播放页或指定单集编号。云端进度仅在时间较新且能唯一核对作品和对应分集时用于续播。同名分集或标识变化保留本机进度。没有可用数据时界面保留本机内容，并提供重试。

云端列表仅存在当前账号会话内。播放或主动收藏产生的本机记录仍按本机媒体库规则管理。云端独有条目不能批量移除。删除本机内容不会请求 B 站删除。本机账号退出、切换、关闭读取或开启无痕模式时，撤下云端内容、取消在途读取和待发送任务，阻止旧回调覆盖当前列表。无痕模式暂停同步。跨端进度、导入备份和云端合并都不触发 B 站写入。

### 写入由用户单独选择

1. 登录后打开右上角「媒体库同步」。默认只读。旧登录或手动会话缺少官方写入所需的防伪令牌时，只提供读取，重新扫码后再确认可用项。
2. 按需打开「写入新增收藏」，必须选择当前账号拥有的收藏夹。打开「写入观看进度」可上报此后在本机实际播放的 B 站普通视频进度。启用写入或更换目标需要二次确认。两个选项独立，均可关闭。
3. 写入仅涉及内置 B 站普通视频的编号、目标收藏夹或该分集的实际进度。仓库条目、番剧、投屏、离线、音频、联动导入均不触发上报。不补传旧记录，不自动重试失败的写入。服务未确认时保留本机结果并显示状态。已经到达服务端的请求不能通过撤权撤回。
4. 写入令牌只来自本机官方扫码会话，按当前账号和会话绑定保存在加密 Vault。不会进入组件偏好、播放器请求头、导出备份和设备联动。重新扫码后需要重新选择写入权限。

### 复验

在 Android 仓库运行局部单测。

```powershell
.\gradlew.bat :app:testDebugUnitTest --tests 'cn.liuguang.cinema.BiliLibraryProtocolTest' --tests 'cn.liuguang.cinema.BiliWebPageTest' --tests 'cn.liuguang.cinema.BiliAccessTest'
```

在同一轮构建的调试包和测试 APK 上，按[组件账号验证](组件账号验证.md)的账号隔离和日志规则运行下列入口。类名前缀为 `cn.liuguang.cinema`。

| 场景 | 入口与参数 | 判据 |
| --- | --- | --- |
| 隔离授权 | `BiliLibraryDeviceTest#localConsentLifecycle` | 只使用独立加密临时目录，不联网。验证重启读取、撤权、过期设置回调、账号切换和无痕隔离 |
| 显式只读 | 账号 QA 包，`BiliLibraryDeviceTest#accountReadOnly`，`-e biliLibraryRead 1` | 真实账号已登录、允许读取且无痕关闭。只复用会话和必要身份，无写入令牌，独立临时 Vault。记录收藏夹数量、第一页收藏与历史的云端条数、本机条数、合并数、重叠数和冲突数。零条记录只证明空列表读取。复核原有媒体库没有来自合并的写入，隐私切换清空临时列表 |
| 访客界面 | 无账号的 inventory、sitelinkqa 或 transportqa 调试包，`BiliGuestPageDeviceTest#discoverRankSearchAndHistory`，`-e biliGuestUi 1` | 本机已同意协议。收到 `foreground-request` 后由宿主启动同包主界面。分别核对热门、上滑回顶、排行、搜索、本机记录和播放偏好。触发官方验证则标记搜索未验证 |
| 播放和权限 | `LoginFlowDeviceTest#authorizedBiliSources` 与 `catalog.ControlledAccountDeviceTest#controlledOriginalPlayback` | 按[组件账号验证](组件账号验证.md)检查实际分集、解析、视频帧、音频缓冲和进度。上述列表与授权测试均不能代替此项 |

真账号写入需要用户另行确认具体测试账号、收藏夹、作品和允许改变的观看记录。未获单独授权时不执行写入验收，不能把本机设置成功、读取成功或 HTTP 状态码记为云端写入成功。不要收集账号、昵称、片名、个人目录、票据、媒体地址或界面截图。

### 接口范围

应用只向官方 HTTPS 服务发起读取或用户授权的写入。分区榜参考 [B 站排行](https://www.bilibili.com/v/popular/rank/all) 与[分区榜字段说明](https://github.com/pskdje/bilibili-API-collect/blob/main/docs/video_ranking/ranking.md)。历史游标和分集标识依据[历史响应结构](https://github.com/pskdje/bilibili-API-collect/blob/main/docs/historytoview/history.md)。写入字段对照[收藏相关说明](https://www.bilibili.com/read/cv12357091/)和[进度上报说明](https://git.xfe.studio/XFEstudio/bilibili-API-collect/Blob?branch=master&path=docs%2Fvideo%2Freport.md)。字段说明来自社区整理，不代表官方稳定性承诺，不能替代当次设备验收。
