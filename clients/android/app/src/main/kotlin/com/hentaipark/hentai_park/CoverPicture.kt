package com.hentaipark.hentai_park

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.os.Build
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

@Composable
internal fun CoverPicture(bitmap: Bitmap, title: String, blurRadius: Dp) {
    if (blurRadius == 0.dp || Build.VERSION.SDK_INT >= 31) {
        val image = remember(bitmap) { bitmap.asImageBitmap() }
        val frame = Modifier.fillMaxSize()
        Image(image, title, if (blurRadius == 0.dp) frame else frame.blur(blurRadius), contentScale = ContentScale.Fit)
        return
    }
    var size by remember { mutableStateOf(IntSize.Zero) }
    val radius = with(LocalDensity.current) { blurRadius.toPx() }
    Box(Modifier.fillMaxSize().onSizeChanged { size = it }) {
        if (size.width == 0 || size.height == 0) return@Box
        key(bitmap, size, radius) {
            val cover by produceState<Bitmap?>(null) {
                value = withContext(Dispatchers.Default) { blurCover(bitmap, size, radius) }
            }
            cover?.let { Image(it.asImageBitmap(), title, Modifier.fillMaxSize(), contentScale = ContentScale.FillBounds) }
        }
    }
}

// 保留整张封面的比例，在显示区内用小图滤波，仅把模糊后的像素交给界面。
private fun blurCover(source: Bitmap, size: IntSize, radius: Float): Bitmap {
    val scale = minOf(1f, 4f / radius, 400f / maxOf(size.width, size.height))
    val width = (size.width * scale).roundToInt().coerceAtLeast(1)
    val height = (size.height * scale).roundToInt().coerceAtLeast(1)
    val output = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    val fit = minOf(width.toFloat() / source.width, height.toFloat() / source.height)
    val dx = (width - source.width * fit) / 2
    val dy = (height - source.height * fit) / 2
    Canvas(output).drawBitmap(source, null, RectF(dx, dy, width - dx, height - dy), Paint(Paint.FILTER_BITMAP_FLAG))
    val pixels = IntArray(width * height)
    val scratch = IntArray(pixels.size)
    output.getPixels(pixels, 0, width, 0, 0, width, height)
    val reach = (scale * radius).roundToInt().coerceAtLeast(1)
    fun pass(input: IntArray, result: IntArray, across: Int, lines: Int, transpose: Boolean) {
        val divisor = reach * 2 + 1
        for (line in 0 until lines) {
            for (offset in 0 until across) {
                var a = 0; var r = 0; var g = 0; var b = 0
                for (delta in -reach..reach) {
                    val i = (offset + delta).coerceIn(0, across - 1)
                    val color = input[if (transpose) i * width + line else line * width + i]
                    a += color ushr 24
                    r += (color ushr 16) and 255
                    g += (color ushr 8) and 255
                    b += color and 255
                }
                result[if (transpose) offset * width + line else line * width + offset] =
                    ((a / divisor) shl 24) or ((r / divisor) shl 16) or ((g / divisor) shl 8) or (b / divisor)
            }
        }
    }
    repeat(3) {
        pass(pixels, scratch, width, height, false)
        pass(scratch, pixels, height, width, true)
    }
    output.setPixels(pixels, 0, width, 0, 0, width, height)
    return output
}
