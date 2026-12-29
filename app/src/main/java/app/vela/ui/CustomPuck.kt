package app.vela.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.ImageDecoder
import android.graphics.Paint
import android.graphics.RectF
import android.net.Uri
import android.os.Build
import android.util.AtomicFile
import androidx.compose.runtime.mutableStateOf
import java.io.File
import java.io.IOException
import kotlin.math.roundToInt

/** A private, bounded-size copy of a user-selected navigation image. Never sent to a server. */
internal object CustomPuck {
    private const val MAX_EDGE = 512
    private const val FILE_NAME = "custom_puck.png"
    private const val ROTATION_KEY = "custom_puck_rotation"
    private const val SIZE_KEY = "custom_puck_size_percent"
    const val MIN_SIZE_PERCENT = 100
    const val MAX_SIZE_PERCENT = 300
    const val DEFAULT_SIZE_PERCENT = 200

    val image = mutableStateOf<Bitmap?>(null)
    val rotation = mutableStateOf(0)
    val revision = mutableStateOf(0)
    val sizePercent = mutableStateOf(DEFAULT_SIZE_PERCENT)

    private fun file(context: Context) = AtomicFile(File(context.filesDir, FILE_NAME))
    private fun prefs(context: Context) = context.getSharedPreferences("vela_settings", Context.MODE_PRIVATE)

    fun init(context: Context) {
        image.value = runCatching { file(context).openRead().use { BitmapFactory.decodeStream(it) } }.getOrNull()
        rotation.value = Math.floorMod(prefs(context).getInt(ROTATION_KEY, 0), 360)
        sizePercent.value = prefs(context).getInt(SIZE_KEY, DEFAULT_SIZE_PERCENT).coerceIn(MIN_SIZE_PERCENT, MAX_SIZE_PERCENT)
    }

    /** Called on a worker thread. A successful import replaces the old file atomically. */
    fun readAndSave(context: Context, uri: Uri): Bitmap {
        val resolver = context.contentResolver
        val decoded = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            ImageDecoder.decodeBitmap(ImageDecoder.createSource(resolver, uri)) { decoder, info, _ ->
                require(info.mimeType == "image/png" || info.mimeType == "image/jpeg")
                val w = info.size.width
                val h = info.size.height
                require(w > 0 && h > 0)
                val factor = minOf(1f, MAX_EDGE.toFloat() / maxOf(w, h))
                decoder.setTargetSize((w * factor).roundToInt().coerceAtLeast(1), (h * factor).roundToInt().coerceAtLeast(1))
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            }
        } else {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
            require(bounds.outMimeType == "image/png" || bounds.outMimeType == "image/jpeg")
            require(bounds.outWidth > 0 && bounds.outHeight > 0)
            var sample = 1
            while (maxOf(bounds.outWidth, bounds.outHeight) / sample > MAX_EDGE * 2) sample *= 2
            val options = BitmapFactory.Options().apply { inSampleSize = sample; inPreferredConfig = Bitmap.Config.ARGB_8888 }
            resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, options) }
                ?: throw IOException("Cannot decode image")
        }
        val factor = minOf(1f, MAX_EDGE.toFloat() / maxOf(decoded.width, decoded.height))
        val bounded = if (factor < 1f) Bitmap.createScaledBitmap(
            decoded, (decoded.width * factor).roundToInt().coerceAtLeast(1),
            (decoded.height * factor).roundToInt().coerceAtLeast(1), true,
        ) else decoded
        val pixels = bounded.copy(Bitmap.Config.ARGB_8888, false) ?: throw IOException("Cannot copy image")
        val target = file(context)
        val out = target.startWrite()
        try {
            if (!pixels.compress(Bitmap.CompressFormat.PNG, 100, out)) throw IOException("Cannot save image")
            target.finishWrite(out)
        } catch (e: Exception) {
            target.failWrite(out)
            throw e
        }
        return pixels
    }

    /** Publish the new image and select it on the UI thread after a successful import. */
    fun select(context: Context, bitmap: Bitmap) {
        image.value = bitmap
        rotation.value = 0
        revision.value += 1
        prefs(context).edit().putInt(ROTATION_KEY, 0).apply()
        PuckStyle.setShape(context, PuckStyle.SHAPE_CUSTOM)
    }

    fun rotate(context: Context) {
        rotation.value = (rotation.value + 90) % 360
        prefs(context).edit().putInt(ROTATION_KEY, rotation.value).apply()
    }

    /** Extra magnification over the existing navigation icon size. Only applies to custom images. */
    fun setSizePercent(context: Context, percent: Int) {
        val next = percent.coerceIn(MIN_SIZE_PERCENT, MAX_SIZE_PERCENT)
        if (sizePercent.value == next) return
        sizePercent.value = next
        prefs(context).edit().putInt(SIZE_KEY, next).apply()
    }

    /** A transparent square, centered and aspect-preserving. MapLibre and the phone overlay
     *  rotate this north-facing bitmap with the actual driving heading, just as for the arrow. */
    fun render(sizePx: Int): Bitmap? {
        val source = image.value ?: return null
        val size = sizePx.coerceAtLeast(1)
        val result = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(result)
        val mid = size / 2f
        val scale = size * 0.88f / maxOf(source.width, source.height)
        val halfW = source.width * scale / 2f
        val halfH = source.height * scale / 2f
        canvas.rotate(rotation.value.toFloat(), mid, mid)
        canvas.drawBitmap(source, null, RectF(mid - halfW, mid - halfH, mid + halfW, mid + halfH),
            Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG))
        return result
    }
}
