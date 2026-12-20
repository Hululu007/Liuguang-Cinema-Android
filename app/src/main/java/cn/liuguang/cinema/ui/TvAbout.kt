package cn.liuguang.cinema.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.OpenInNew
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import cn.liuguang.cinema.BuildConfig
import cn.liuguang.cinema.CinemaModel
import cn.liuguang.cinema.Screen

/** A single directional column to the right. Moving through it leaves the key guide visible. */
@Composable internal fun TvAbout(
    model: CinemaModel,
    releases: @Composable () -> Unit,
    documents: @Composable () -> Unit,
    source: () -> Unit
) {
    val layout = LocalLayout.current
    Column(Modifier.fillMaxSize()) {
        Head(Screen.About.title,{ model.back() }) { TvClock() }
        Row(Modifier.weight(1f).padding(horizontal=layout.edge).padding(bottom=12.dp),
            horizontalArrangement=Arrangement.spacedBy(22.dp)) {
            Box(Modifier.weight(1f).fillMaxHeight().clip(largeRadius).background(ink)) {
                Backdrop("projector",Modifier.matchParentSize(),Alignment.CenterEnd)
                Box(Modifier.matchParentSize().background(Brush.verticalGradient(
                    0f to ink.copy(.3f),.28f to ink.copy(.44f),.72f to ink.copy(.91f),1f to ink)))
                BoxWithConstraints(Modifier.align(Alignment.BottomStart).fillMaxWidth().padding(22.dp)) {
                    val scale = LocalDensity.current.fontScale
                    val room = maxHeight/scale
                    val roomWidth = maxWidth/scale
                    val long = roomWidth >= 304.dp
                    Column(verticalArrangement=Arrangement.spacedBy(if(room>320.dp) 15.dp else 8.dp)) {
                        Text("流光影院", style=typography.headlineLarge, fontWeight=FontWeight.Bold,color=pearl)
                        Text("Android ${BuildConfig.VERSION_NAME}  ·  ${BuildConfig.VERSION_CODE}",
                            style=typography.titleMedium,color=LocalDaylight.current.lightTrack)
                        if (room>=207.dp && roomWidth>=193.dp) {
                            Spacer(Modifier.height(if(room>=340.dp) 24.dp else 4.dp))
                            RemoteShortcut("下键",if (long) "点播选集，直播换台" else "点播选集")
                            RemoteShortcut("菜单键",if (long) "清晰度、倍速和解码" else "播放选项")
                            if (room>=245.dp) RemoteShortcut("长按确认",if (long) "仓库上刷新，播放键上调设置" else "刷新仓库")
                            if (room>=320.dp) RemoteShortcut("进度条",if (long) "左右预览，确定后跳转" else "左右预览")
                        }
                    }
                }
            }
            FeedColumn(Modifier.weight(1.18f),inside=Modifier.padding(5.dp),viewport=Modifier.testTag("tv-about-list"),
                enabled=model.screen == Screen.About,
                verticalArrangement=Arrangement.spacedBy(14.dp)) {
                releases()
                Text("点播时，焦点在播放键上，按左到字幕，再按右到弹幕。要调进度，从播放键按上到进度条，左右预览，长按加速。松开后上下微调，确定跳转，返回取消。",
                    style=typography.bodyMedium,color=palette.onSurfaceVariant)
                Text("向下浏览列表或向右浏览片架时自动续页。按返回先关闭弹层，再回到列表开头。主页键由系统处理。",
                    style=typography.bodyMedium,color=palette.onSurfaceVariant)
                Text("应用不提供片源。仅导入你有权使用的媒体与可信组件。账号与配对信息保存在本机。",style=typography.bodyMedium,
                    color=palette.onSurfaceVariant)
                Panel { Entry("查看源码","GitHub",Icons.Outlined.Code,source) }
                documents()
            }
        }
    }
}

@Composable private fun RemoteShortcut(key:String, use:String) {
    Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(11.dp)) {
        Box(Modifier.widthIn(min=78.dp).clip(controlRadius).background(pearl.copy(.16f))
            .padding(horizontal=8.dp,vertical=6.dp),contentAlignment=Alignment.Center) {
            Text(key,style=typography.labelLarge,color=pearl)
        }
        Text(use,Modifier.weight(1f),style=typography.bodyMedium,color=pearl)
    }
}

@Composable internal fun ReleaseCode(url:String, dismiss:()->Unit, open:()->Unit) {
    val initial = remember { FocusRequester() }
    CinemaSheet("在手机上查看发行版",dismiss) {
        val qr = @Composable { modifier:Modifier ->
            QrImage(url,"流光影院安卓版官方发布页二维码",modifier)
        }
        val actions = @Composable {
            Column(verticalArrangement=Arrangement.spacedBy(14.dp)) {
                Text("用手机扫码，查看版本说明、安装包和校验值。")
                Action("用电视浏览器打开",Icons.AutoMirrored.Outlined.OpenInNew,
                    modifier=Modifier.focusRequester(initial)) { dismiss(); open() }
            }
        }
        if (LocalLayout.current.rail) {
            Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically,
                horizontalArrangement=Arrangement.spacedBy(22.dp)) {
                qr(Modifier.size((LocalLayout.current.height-180.dp).coerceIn(148.dp,238.dp)))
                Box(Modifier.weight(1f)) { actions() }
            }
        } else FeedColumn(Modifier.fillMaxWidth(),tvBack=false) {
            qr(Modifier.align(Alignment.CenterHorizontally))
            actions()
        }
        LaunchedEffect(initial) { withFrameNanos { }; initial.requestFocus() }
    }
}
