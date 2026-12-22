package cn.liuguang.cinema.ui

import androidx.compose.animation.*
import androidx.compose.animation.core.updateTransition
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.*
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import cn.liuguang.cinema.*
import cn.liuguang.cinema.data.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ensureActive

/** Folder drill-down keeps its own listing and focus. The shell owns the first
 * push/pop, while deeper directories use the same single moving surface. */
@Composable internal fun FolderPage(model: CinemaModel) {
    val active = model.showing(Screen.Folder)
    val level = pageContent(active,model.folder) ?: return
    val reduced = LocalLayout.current.reduce
    val transition = updateTransition(level,label="目录层级")
    transition.AnimatedContent(Modifier.fillMaxSize(),transitionSpec = {
        (EnterTransition.None togetherWith if (reduced) ExitTransition.None else ExitTransition.KeepUntilTransitionsFinished)
            .apply { targetContentZIndex = targetState.depth.toFloat() }.using(null)
    }) { branch ->
        val target = transition.targetState
        val motion = when {
            reduced || target === transition.currentState -> ShellMotion.None
            target.depth > transition.currentState.depth -> ShellMotion.Forward
            else -> ShellMotion.Backward
        }
        val foreground = branch === target
        val travel = if (motion.moves(foreground) && (foreground || branch === transition.currentState))
            Modifier.pageTravel(this,motion,1,null,Screen.Folder,Screen.Folder) else Modifier
        Box(Modifier.fillMaxSize().then(travel).background(LocalCanvas.current).pageInput(active && foreground)) {
            FolderListing(model,branch,active && foreground)
        }
    }
}

@Composable private fun FolderListing(model: CinemaModel, folder: DirectoryFolder, active: Boolean) {
    val generation by model.catalog.generation.collectAsState()
    val drives by model.store.driveRevision.collectAsState()
    val bili by model.store.biliRevision.collectAsState()
    val version = DirectoryFolder.Revision(generation,drives,bili)
    val layout = LocalLayout.current
    val site = folder.site
    val restored = remember(folder,version) { folder.saved?.takeIf { it.version == version }?.page }
    var page by remember(folder,version) { mutableStateOf(restored) }
    var error by remember(folder,version) { mutableStateOf("") }
    var reload by remember(folder,version) { mutableIntStateOf(0) }
    var failedPage by remember(folder,version) { mutableIntStateOf(1) }
    var next by remember(folder,version) { mutableIntStateOf(if (restored == null) 1 else 0) }
    val loading = next > 0
    val grid = remember(folder,version) {
        if (restored == null) LazyGridState() else LazyGridState(folder.index,folder.offset)
    }
    val feed = rememberFeed(grid)
    DisposableEffect(folder,grid) {
        onDispose {
            folder.index = grid.firstVisibleItemIndex
            folder.offset = grid.firstVisibleItemScrollOffset
        }
    }
    LaunchedEffect(active,version,next,reload) {
        if (!active || !loading) return@LaunchedEffect
        val number = next
        failedPage = number
        error = ""
        try {
            if (model.catalog.find(site.hash)?.hash != site.hash) throw UserProblem("片源已变化，请返回重新选择")
            val response = if (folder.returnDrive != null) {
                if (model.driveSettings(folder.returnDrive)?.hash != site.hash) throw UserProblem("片源已变化，请返回重新选择")
                folder.settingsRows(model.catalog.query(site,CatalogRequest("home"),reload = reload > 0))
            } else model.catalog.query(site,CatalogRequest("category",folder.id,number,folder.filters),reload = reload > 0 && number == 1)
            ensureActive()
            if (model.folder !== folder) return@LaunchedEffect
            if (model.catalog.find(site.hash)?.hash != site.hash) throw UserProblem("片源已变化，请返回重新选择")
            val previous = if (number > 1) page?.films.orEmpty() else emptyList()
            val rows = (previous + response.films).distinctBy { it.identity }
            val updated = response.copy(films=rows,page=number,
                pages=if (rows.size == previous.size) number else response.pages)
            page = updated
            // Do not retain unlimited paginated collections in the path.
            folder.saved = if (rows.size <= 250) DirectoryFolder.Listing(version,updated) else null
        } catch (e: CancellationException) { throw e }
        catch (e: SiteCatalogInteractionException) {
            error = "请在弹窗完成站点操作后再试"
            model.openSpiderAction(site,folder.name,e.payload,initialResponse=true)
        } catch (e: Exception) { error = e.forUser() }
        next = 0
    }
    val films = page?.films.orEmpty()
    val directories = remember(films,site) { site.toolPage(films) }
    val focus = remember(folder) { FocusRequester() }
    val focusIndex = remember(films,grid,active) {
        films.indexOfFirst { it.identity == folder.focus }.takeIf { it >= 0 } ?: grid.firstVisibleItemIndex.coerceAtMost(films.lastIndex)
    }
    // Restore on entry or first data only. Appending a page must not take
    // focus from the toolbar or the currently focused row.
    LaunchedEffect(active,layout.tv,grid,films.isEmpty()) {
        if (active && layout.tv && focusIndex >= 0) {
            if (grid.layoutInfo.visibleItemsInfo.none { it.index == focusIndex }) grid.scrollToItem(focusIndex)
            withFrameNanos { }
            if (model.folder === folder && grid.layoutInfo.visibleItemsInfo.any { it.index == focusIndex }) {
                focus.requestFocus()
            }
        }
    }
    Column(Modifier.fillMaxSize().testTag("folder-page")) {
        Head(folder.name,{ model.back() }) {
            Tool(Icons.Outlined.Refresh,"刷新目录") { if (!loading) { reload++; next=1 } }
        }
        if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())
        Box(Modifier.fillMaxSize()) {
            LazyVerticalGrid(GridCells.Adaptive(if (directories) 236.dp else layout.minPoster),state=grid,
                modifier=Modifier.fillMaxSize().testTag("folder-grid").then(feed.input),
                contentPadding=PaddingValues(start=layout.edge,end=layout.edge,top=12.dp,bottom=feed.bottomInset(12.dp)),
                horizontalArrangement=Arrangement.spacedBy(layout.gap),verticalArrangement=Arrangement.spacedBy(layout.gap)) {
                itemsIndexed(films,key={ _,row -> row.identity }) { index, film ->
                    val item = (if (index == focusIndex) Modifier.focusRequester(focus) else Modifier)
                        .onFocusChanged { if (it.hasFocus) folder.focus = film.identity }
                    val open = {
                        folder.focus = film.identity
                        model.open(cn.liuguang.cinema.data.DetailIdentity.selectFile(site,folder.entry,film))
                    }
                    val target = film.target(site)
                    if (target == CatalogTarget.Folder || target == CatalogTarget.Action) {
                        Box(item.clip(radius).glass(radius,Optic.Card)) {
                            Entry(film.name,film.remark,if(film.isCatalogFolder) Icons.Outlined.Folder else Icons.Outlined.Tune) { open() }
                        }
                    } else Poster(film,item) { open() }
                }
                if (!loading && (error.isNotEmpty() || films.isEmpty())) full("footer") {
                    if (error.isNotEmpty()) Hint(error,"重试") { reload++; next=failedPage }
                    else Hint("这个目录暂时没有内容","刷新") { reload++; next=1 }
                }
            }
            val continuation = page?.takeIf { it.pages > it.page && error.isEmpty() }?.page?.plus(1)
            FeedNavigation(feed,continuation,loading,active && model.screen == Screen.Folder) {
                if (model.folder === folder && model.screen == Screen.Folder && next == 0 && continuation != null)
                    next = continuation
            }
        }
    }
}
