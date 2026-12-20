package cn.liuguang.cinema.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import cn.liuguang.cinema.*
import cn.liuguang.cinema.data.Provider
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.layout.LayoutCoordinates

@Composable internal fun DriveTypes(choices: List<Provider>, origin: ((LayoutCoordinates?) -> Unit)? = null, add: (Provider) -> Unit) {
    Panel {
        choices.forEachIndexed { index, provider ->
            if (index > 0) HorizontalDivider(Modifier.padding(start = 62.dp,end = 14.dp),color = palette.outlineVariant.copy(.65f))
            val (icon,caption) = when (provider) {
                Provider.DAV -> Icons.Outlined.FolderOpen to "通过 WebDAV 地址浏览目录"
                Provider.JELLY -> Icons.Outlined.LiveTv to "连接 Jellyfin 影音库"
                Provider.EMBY -> Icons.Outlined.VideoLibrary to "登录 Emby 服务器"
                Provider.ALI -> Icons.Outlined.Cloud to "应用授权、扫码或开放平台令牌"
                Provider.QUARK -> Icons.Outlined.CloudQueue to "用夸克授权或扫码"
                Provider.BAIDU -> Icons.Outlined.CloudDone to "用百度网盘授权或扫码"
                Provider.UC -> Icons.Outlined.CloudCircle to "用 UC 浏览器授权或扫码"
            }
            val source = remember(provider) { arrayOfNulls<LayoutCoordinates>(1) }
            Box(Modifier.onPlaced { source[0] = it }) {
                Entry(provider.label,caption,icon) { origin?.invoke(source[0]); add(provider) }
            }
        }
    }
}

@Composable internal fun CloudLanding(
    model: CinemaModel,
    server: Boolean,
    choices: List<Provider>,
    footer: (@Composable () -> Unit)? = null,
    origin: ((LayoutCoordinates?) -> Unit)? = null,
    add: (Provider) -> Unit
) {
    val layout = LocalLayout.current
    val local = { model.go(Screen.Local) }
    val title = if (server) "系统挂载的目录" else "打开网盘分享"
    val action: () -> Unit = if (server) local else ({ model.shareInput = "" })
    val light = LocalDaylight.current
    val wide = layout.width >= 380.dp && LocalDensity.current.fontScale <= 1.22f
    FeedList(Modifier.fillMaxSize(),enabled=model.screen == (if (server) Screen.Server else Screen.Cloud),
        contentPadding = PaddingValues(top = 8.dp,bottom = 32.dp),verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item {
            Row(Modifier.fillMaxWidth().focusRing(largeRadius).clip(largeRadius)
                .background(Brush.linearGradient(listOf(ink,Color(0xff122c42),ink)))
                .clickable(role = Role.Button,onClick = action).padding(19.dp),verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f),verticalArrangement = Arrangement.spacedBy(7.dp)) {
                    Text(title, color = pearl,style = typography.titleLarge,fontWeight = FontWeight.Bold)
                    Text(if (server) "从文件选择器授权 NAS 目录" else "粘贴分享链接，选择想看的文件",color = pearl.copy(.86f),
                        style = typography.bodyMedium)
                    Row(Modifier.padding(top = 5.dp).glass(glassPill,Optic.Cinema,light.action).padding(horizontal = 16.dp,vertical = 9.dp),
                        horizontalArrangement = Arrangement.spacedBy(7.dp),verticalAlignment = Alignment.CenterVertically) {
                        Icon(if (server) Icons.Outlined.FolderOpen else Icons.Outlined.Link,null,tint = light.onAction,modifier = Modifier.size(18.dp))
                        Text(if (server) "管理文件" else "输入链接",color = light.onAction,style = typography.labelLarge)
                    }
                }
                if (wide) Box(Modifier.width(121.dp).height(104.dp),contentAlignment = Alignment.Center) {
                    Box(Modifier.size(104.dp).background(Brush.radialGradient(listOf(light.tint.copy(.41f),Color.Transparent))))
                    listOf(-14f,2f,17f).forEachIndexed { i,angle ->
                        Box(Modifier.offset(x = ((i-1)*13).dp,y = (i*4-4).dp).rotate(angle)
                            .size(69.dp,88.dp).clip(radius).background(ink)) {
                            // Only the front cover is visible at this scale. The edges
                            // underneath use the palette, without decoding two full scenes.
                            if (i == 2) Backdrop(light.landing,Modifier.matchParentSize(), Alignment.CenterEnd)
                            else Box(Modifier.matchParentSize().background(Brush.linearGradient(
                                listOf(light.tint.copy(if (i == 0) .45f else .76f),ink))))
                            Box(Modifier.matchParentSize().border(1.dp,pearl.copy(.46f),radius))
                            if (i == 2) Icon(if (server) Icons.Outlined.Storage else Icons.Outlined.CloudQueue,null,
                                Modifier.align(Alignment.Center).size(38.dp).glass(glassPill,Optic.Cinema,ink.copy(.61f)).padding(7.dp),tint = pearl)
                        }
                    }
                }
            }
        }
        item { Section(if (server) "连接媒体服务器" else "连接个人网盘") }
        item { DriveTypes(choices,origin,add) }
        if (footer != null) item { footer() }
        item { Hint(if (server) "请使用完整地址，建议优先使用 HTTPS。" else "登录后可浏览目录、搜索与播放个人媒体；本机网盘站点也会自动复用已登录的网盘凭据。凭据仅在本机加密保存，不参与双端同步。") }
    }
}
