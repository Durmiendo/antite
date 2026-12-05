package dev.antite.browser.ui

import android.util.LruCache
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.antite.browser.R
import dev.antite.browser.data.MediaVault
import dev.antite.browser.data.VaultFileId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private val vaultThumbs = LruCache<VaultFileId, ImageBitmap>(48)

@Composable
internal fun VaultTileContent(vault: MediaVault, i: MediaVault.Item, on: Boolean) {
    val p = LocalPalette.current
    Box(
        Modifier.fillMaxWidth().aspectRatio(1f).clip(RoundedCornerShape(12.dp)).background(p.pill)
            .then(if (on) Modifier.border(3.dp, p.accent, RoundedCornerShape(12.dp)) else Modifier),
        contentAlignment = Alignment.Center,
    ) {
        VaultThumb(vault, i, Modifier.fillMaxSize())
        if (on) Ico(R.drawable.ic_check_circle, p.accent, 26, Modifier.align(Alignment.TopEnd).padding(6.dp))
    }
    Text(i.name, color = p.text, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.MiddleEllipsis,
        modifier = Modifier.padding(start = 4.dp, top = 6.dp, end = 4.dp))
}

@Composable
internal fun VaultThumb(vault: MediaVault, i: MediaVault.Item, modifier: Modifier) {
    val waiting = i.id in vault.pending
    // Held per file: a tile handed another file (the next one slides in when a file moves away) must not keep the
    // old picture, which produceState would. Asked again once a file from before the encryption has been encrypted.
    var thumb by remember(i.id) { mutableStateOf(vaultThumbs.get(i.id)) }
    LaunchedEffect(i.id, waiting) {
        if (thumb == null && viewable(i)) thumb = withContext(Dispatchers.IO) { thumbnail(vault, i) }?.also { vaultThumbs.put(i.id, it) }
    }
    val bmp = thumb
    if (bmp != null) {
        Image(bmp, null, contentScale = ContentScale.Crop, modifier = modifier)
    } else {
        Box(modifier, contentAlignment = Alignment.Center) {
            Ico(when {
                i.mime.startsWith("video/") -> R.drawable.ic_videocam
                i.mime.startsWith("image/") -> R.drawable.ic_image
                else -> R.drawable.ic_description
            }, size = 40)
        }
    }
}
