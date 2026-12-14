package com.hentaipark.hentai_park

import android.animation.ValueAnimator
import android.graphics.Bitmap
import android.os.Build
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.lerp
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.round
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONObject
import kotlin.math.roundToInt

private val LocalCoverMotion = compositionLocalOf<CoverMotion?> { null }
internal fun motionAllowed() = Build.VERSION.SDK_INT < 26 || ValueAnimator.areAnimatorsEnabled()

internal data class CoverKey(val source: String, val id: String, val url: String)
private data class Departure(val key: CoverKey, val detail: Boolean, val bitmap: Bitmap, val bounds: Rect)

// 列表和详情不同时驻留。只转交当前点击的一张封面，另一端未出现时及时释放。
internal class CoverMotion(private val scope: CoroutineScope) {
    private var pending: Departure? = null
    private var visibleDetail: CoverOrigin? = null
    private var expiry: Job? = null
    private var animation: Job? = null
    private var current by mutableStateOf<CoverFlight?>(null)
    var flight: CoverFlight?
        get() = current
        private set(value) {
            current?.target?.inFlight = false
            current = value
            value?.target?.inFlight = true
        }

    fun returningTo(key: CoverKey) = pending?.let { it.detail && it.key == key } == true

    suspend fun awaitArrival(origin: CoverOrigin) {
        // 请求和存储与动画并行。仅当预览已经起飞时，让正文避开动画关键帧。
        if (flight?.target === origin) animation?.join()
    }

    fun depart(origin: CoverOrigin) {
        if (visibleDetail === origin) visibleDetail = null
        expiry?.cancel()
        // 预览标题替换成完整详情时，同一落点会短暂离开布局。保留仍在进行的过渡。
        if (!origin.detail || flight?.target !== origin) {
            animation?.cancel()
            flight = null
        }
        pending = null
        val bitmap = origin.bitmap ?: return
        val bounds = origin.bounds ?: return
        if (!motionAllowed() || bitmap.isRecycled) return
        pending = Departure(origin.key, origin.detail, bitmap, bounds)
        expiry = scope.launch {
            delay(if (origin.detail) 450L else 1500L)
            pending = null
        }
    }

    fun seed(key: CoverKey, detail: Boolean): Bitmap? {
        // 返回时列表可能先组合，随后详情才被移除。两种顺序都复用同地址的可见封面。
        if (!detail) visibleDetail?.takeIf { it.key == key && it.bounds != null }?.bitmap?.let { return it }
        return pending?.takeIf { it.key == key && it.detail != detail }?.bitmap
    }

    fun arrive(origin: CoverOrigin) {
        if (origin.detail) visibleDetail = origin
        val start = pending ?: return
        if (start.key != origin.key || !start.detail && !origin.detail) return
        expiry?.cancel()
        pending = null
        if (start.detail && origin.detail) return
        animation?.cancel()
        flight = null
        if (!motionAllowed() || origin.bounds == null) return
        val next = CoverFlight(start.bitmap, start.bounds, origin)
        flight = next
        animation = scope.launch {
            try {
                next.fraction.animateTo(1f, tween(250))
            } finally {
                if (flight === next) flight = null
            }
        }
    }

    fun detach(origin: CoverOrigin) {
        if (flight?.target === origin) {
            animation?.cancel()
            flight = null
        }
    }
}

internal class CoverFlight(val image: Bitmap, val from: Rect, val target: CoverOrigin) {
    val fraction = Animatable(0f)
    val texture = image.asImageBitmap()
    val clip = Path()
}

internal class CoverOrigin(val key: CoverKey, val detail: Boolean, private val motion: CoverMotion?, val row: JSONObject? = null) {
    var bitmap: Bitmap? = motion?.seed(key, detail)
    var bounds by mutableStateOf<Rect?>(null)

    var inFlight by mutableStateOf(false)
    private var position: LayoutCoordinates? = null

    private fun visibleBounds(node: LayoutCoordinates): Rect? {
        if (!node.isAttached) return null
        val size = node.size
        return node.boundsInWindow().takeIf { !it.isEmpty && it.width >= size.width - 1 && it.height >= size.height - 1 }
    }

    fun transfer() = if (detail) bitmap else motion?.seed(key, false)
    fun capture() {
        if (!detail) bounds = position?.let(::visibleBounds)
        motion?.depart(this)
    }
    suspend fun awaitArrival() = motion?.awaitArrival(this)

    @Composable
    fun attach(image: Bitmap?): Modifier {
        val host = motion ?: return Modifier
        SideEffect { bitmap = image }
        DisposableEffect(this) {
            onDispose {
                if (detail) host.depart(this@CoverOrigin) else host.detach(this@CoverOrigin)
                // 详情从预览切换到正式内容时会重建图片节点，保留同一张已解码的封面。
                if (!detail) bitmap = null
                position = null
                bounds = null
            }
        }
        return Modifier.onGloballyPositioned {
            // 滚动时只记下坐标节点。点击、详情布局和实际返回目标才需逐级核对裁切。
            position = it
            if (detail || inFlight || host.returningTo(key)) {
                bounds = visibleBounds(it)
                host.arrive(this)
            }
        }.drawWithContent {
            if (!inFlight || bounds == null) drawContent()
        }
    }
}

@Composable
internal fun rememberCoverOrigin(source: String, row: JSONObject): CoverOrigin {
    val host = LocalCoverMotion.current
    val key = CoverKey(source, row.optString("id"), row.optString("cover"))
    return remember(host, key, row) { CoverOrigin(key, false, host, row) }
}

@Composable
internal fun rememberDetailCover(source: String, id: String, preview: JSONObject?): CoverOrigin? {
    val host = LocalCoverMotion.current ?: return null
    val key = CoverKey(source, id, preview?.optString("cover").orEmpty())
    return remember(host, key) {
        if (host.seed(key, true) == null) null else CoverOrigin(key, true, host)
    }
}

@Composable
internal fun CoverMotionHost(enabled: Boolean, content: @Composable () -> Unit) {
    val scope = rememberCoroutineScope()
    val prefs = LocalParkPreferences.current
    val motion = remember(enabled, prefs.incognito, prefs.proxy) { if (enabled) CoverMotion(scope) else null }
    val covers = remember(motion, prefs.dataSavingMode) {
        if (motion == null || prefs.incognito) null else DecodedCovers()
    }
    DisposableEffect(covers) { onDispose { covers?.clear() } }
    CompositionLocalProvider(LocalCoverMotion provides motion, LocalDecodedCovers provides covers) {
        var offset by remember { mutableStateOf(Offset.Zero) }
        Box(Modifier.fillMaxSize().onGloballyPositioned { offset = it.positionInWindow() }) {
            content()
            Canvas(Modifier.matchParentSize().graphicsLayer()) {
                val flight = motion?.flight ?: return@Canvas
                val target = flight.target.bounds ?: return@Canvas
                val rect = lerp(flight.from, target, flight.fraction.value).translate(-offset)
                val radius = CornerRadius(ParkRadii.small.toPx())
                val image = flight.image
                val fit = minOf(rect.width / image.width, rect.height / image.height)
                val width = (image.width * fit).roundToInt().coerceAtLeast(1)
                val height = (image.height * fit).roundToInt().coerceAtLeast(1)
                clipPath(flight.clip.apply { reset(); addRoundRect(RoundRect(rect, radius)) }) {
                    drawImage(flight.texture,
                        dstOffset = (rect.center - Offset(width / 2f, height / 2f)).round(),
                        dstSize = IntSize(width, height))
                }
            }
        }
    }
}
