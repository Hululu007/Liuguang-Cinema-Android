package cn.liuguang.cinema.ui

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.*
import androidx.compose.ui.platform.*
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import cn.liuguang.cinema.*
import cn.liuguang.cinema.data.*

fun LazyGridScope.full(name: String, content: @Composable () -> Unit) =
    item(key = name, span = { GridItemSpan(maxLineSpan) }) { content() }

@Composable fun Home(model: CinemaModel) {
    val layout = LocalLayout.current
    when {
        layout.tv -> TelevisionHome(model)
        layout.compactCatalog -> CompactHome(model)
        layout.tablet -> TabletHome(model)
        else -> PhoneHome(model)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable fun SourcePicker(model: CinemaModel) {
    if (LocalLayout.current.rail) LargeSourcePicker(model) else PhonePicker(model)
}
