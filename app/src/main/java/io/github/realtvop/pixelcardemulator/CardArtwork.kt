package io.github.realtvop.pixelcardemulator

import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.graphics.Rect
import android.net.Uri
import android.util.Base64
import android.util.Log
import android.util.LruCache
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
import androidx.compose.runtime.key
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.util.UUID
import kotlin.math.roundToInt

internal const val CoverMasterWidth = 1536
internal const val CoverMasterHeight = 969
internal const val CardAspectRatio = 1.586f
private const val CoverPreviewWidth = 1080
private const val CoverThumbnailWidth = 200

private val coverFileName = Regex("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}\\.webp")
private val coverCache = object : LruCache<Pair<String, Int>, Bitmap>(16 * 1024 * 1024) {
    override fun sizeOf(key: Pair<String, Int>, value: Bitmap): Int = value.allocationByteCount
}

internal fun isCoverFile(value: String) = coverFileName.matches(value)

internal fun coverDirectory(context: Context) = File(context.filesDir, "covers")

internal fun deleteCardCover(context: Context, name: String) {
    if (!isCoverFile(name)) return
    coverCache.snapshot().keys.filter { it.first == name }.forEach(coverCache::remove)
    val file = File(coverDirectory(context), name)
    if (file.exists() && !file.delete()) Log.w("CardArtwork", "Could not delete cover file")
}

internal fun importCardCover(context: Context, uri: Uri): String? = readCover {
    saveCover(context, ImageDecoder.createSource(context.contentResolver, uri))
}

internal fun migrateCardCover(context: Context, cover: String): String? = readCover {
    saveCover(context, legacySource(cover))
}

private fun saveCover(context: Context, source: ImageDecoder.Source): String {
    val bitmap = ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
        decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        val width = info.size.width
        val height = info.size.height
        val cropWidth = minOf(width.toFloat(), height * CardAspectRatio)
        val cropHeight = minOf(height.toFloat(), width / CardAspectRatio)
        val scale = minOf(1f, CoverMasterWidth / cropWidth, CoverMasterHeight / cropHeight)
        val scaledWidth = (width * scale).roundToInt().coerceAtLeast(1)
        val scaledHeight = (height * scale).roundToInt().coerceAtLeast(1)
        val targetWidth = (cropWidth * scale).roundToInt().coerceIn(1, minOf(scaledWidth, CoverMasterWidth))
        val targetHeight = (cropHeight * scale).roundToInt().coerceIn(1, minOf(scaledHeight, CoverMasterHeight))
        val left = (scaledWidth - targetWidth) / 2
        val top = (scaledHeight - targetHeight) / 2
        decoder.setTargetSize(scaledWidth, scaledHeight)
        decoder.crop = Rect(left, top, left + targetWidth, top + targetHeight)
    }
    val directory = coverDirectory(context)
    val file = File(directory, "${UUID.randomUUID()}.webp")
    try {
        if (!directory.mkdirs() && !directory.isDirectory) throw IOException("Could not create cover directory")
        file.outputStream().use { output ->
            if (!bitmap.compress(Bitmap.CompressFormat.WEBP_LOSSY, 88, output)) {
                throw IOException("Could not encode cover")
            }
        }
        return file.name
    } catch (error: Exception) {
        file.delete()
        throw error
    } finally {
        bitmap.recycle()
    }
}

private fun <T> readCover(block: () -> T): T? = try {
    block()
} catch (error: IOException) {
    Log.w("CardArtwork", "Could not read or write card cover", error)
    null
} catch (error: IllegalArgumentException) {
    Log.w("CardArtwork", "Invalid card cover format", error)
    null
} catch (error: SecurityException) {
    Log.w("CardArtwork", "Unable to access card cover", error)
    null
}

private fun legacySource(cover: String): ImageDecoder.Source =
    ImageDecoder.createSource(ByteBuffer.wrap(Base64.decode(cover, Base64.NO_WRAP)))

/** Cached covers are shared across renderers and must never be recycled by callers. */
internal fun loadCardCover(context: Context, cover: String?, targetWidth: Int = CoverMasterWidth): Bitmap? {
    if (cover == null) return null
    val stored = isCoverFile(cover)
    val key = cover to targetWidth
    if (stored) coverCache.get(key)?.let { return it }
    val bitmap = readCover {
        val source = if (stored) ImageDecoder.createSource(File(coverDirectory(context), cover)) else legacySource(cover)
        ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            val width = info.size.width.coerceAtMost(targetWidth)
            val height = (info.size.height.toFloat() * width / info.size.width).roundToInt().coerceAtLeast(1)
            decoder.setTargetSize(width, height)
        }
    }
    if (stored && bitmap != null) coverCache.put(key, bitmap)
    return bitmap
}

@Composable
internal fun CardArtwork(
    cover: String?,
    modifier: Modifier = Modifier,
    thumbnail: Boolean = false,
) {
    val context = LocalContext.current
    val width = if (thumbnail) CoverThumbnailWidth else CoverPreviewWidth
    val bitmap = key(cover, width) {
        val cached = cover?.takeIf(::isCoverFile)?.let { coverCache.get(it to width) }
        val loaded by produceState(cached) {
            if (cached == null) value = withContext(Dispatchers.IO) { loadCardCover(context, cover, width) }
        }
        loaded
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
