package io.github.realtvop.pixelcardemulator

import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
import android.util.Base64
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import kotlin.math.roundToInt

private const val CoverMaxEdge = 640
private const val CoverMaxBytes = 48 * 1024
internal const val CardAspectRatio = 1.586f

/** Store a bounded copy so saved cards remain independent of the photo provider. */
internal fun importCardCover(context: Context, uri: Uri): String? = readCover {
    val source = ImageDecoder.createSource(context.contentResolver, uri)
    ByteArrayOutputStream().use { output ->
        for (maxEdge in listOf(CoverMaxEdge, CoverMaxEdge / 2)) {
            val bitmap = decodeCover(source, maxEdge)
            for (quality in listOf(82, 60, 40)) {
                output.reset()
                if (bitmap.compress(Bitmap.CompressFormat.WEBP_LOSSY, quality, output) &&
                    output.size() <= CoverMaxBytes
                ) {
                    return@readCover Base64.encodeToString(output.toByteArray(), Base64.NO_WRAP)
                }
            }
        }
        null
    }
}

private fun <T> readCover(block: () -> T?): T? = try {
    block()
} catch (_: IOException) {
    null
} catch (_: IllegalArgumentException) {
    null
} catch (_: SecurityException) {
    null
}

private fun decodeCover(source: ImageDecoder.Source, maxEdge: Int): Bitmap =
    ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
        decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        val (width, height) = info.size.run { width to height }
        val scale = (maxEdge.toFloat() / maxOf(width, height)).coerceAtMost(1f)
        decoder.setTargetSize(
            (width * scale).roundToInt().coerceAtLeast(1),
            (height * scale).roundToInt().coerceAtLeast(1),
        )
    }

internal fun loadCardCover(cover: String?, maxEdge: Int = CoverMaxEdge): Bitmap? {
    if (cover == null || cover.length > CoverMaxBytes * 4 / 3) return null
    return readCover {
        val source = ImageDecoder.createSource(ByteBuffer.wrap(Base64.decode(cover, Base64.NO_WRAP)))
        decodeCover(source, maxEdge)
    }
}

@Composable
internal fun CardArtwork(
    cover: String?,
    modifier: Modifier = Modifier,
    thumbnail: Boolean = false,
) {
    val bitmap by produceState<Bitmap?>(null, cover, thumbnail) {
        value = null
        value = withContext(Dispatchers.IO) {
            loadCardCover(cover, if (thumbnail) 192 else CoverMaxEdge)
        }
    }

    val colors = MaterialTheme.colorScheme
    Box(
        modifier = modifier
            .aspectRatio(CardAspectRatio)
            .clip(RoundedCornerShape(if (thumbnail) 8.dp else 22.dp))
            .background(Brush.linearGradient(listOf(colors.primaryContainer, colors.tertiaryContainer))),
    ) {
        bitmap?.let {
            Image(it.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        }
    }
}
