package com.hentaipark.hentai_park

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlin.math.roundToInt

private fun scrollSegments(text: String): List<Int> = buildList {
    add(0)
    while (last() + 1500 < text.length) {
        val limit = text.safeOffset(last() + 1500)
        // 每段只在自己的候选范围内回查，无空行的长章也无需反复扫描到章首。
        val earliest = last() + 500
        var paragraph = limit - 2
        while (paragraph >= earliest && (text[paragraph] != '\n' || text[paragraph + 1] != '\n')) paragraph--
        add(if (paragraph >= earliest) paragraph + 2 else limit)
    }
}

@Composable
internal fun NovelScrollContent(
    text: String, anchor: Int, command: Int, state: LazyListState, style: TextStyle,
    width: Int, indent: Boolean, gap: Float, auto: Boolean, speed: Float,
    stopAuto: () -> Unit, moved: (Int) -> Unit, select: (IntRange?) -> Unit, modifier: Modifier
) {
    val starts = remember(text) { scrollSegments(text) }
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    val onMoved by rememberUpdatedState(moved)
    val onStop by rememberUpdatedState(stopAuto)
    val onSelect by rememberUpdatedState(select)
    val latestAnchor by rememberUpdatedState(anchor)
    var ready by remember(text,command,style,width,indent,gap) { mutableStateOf(false) }
    fun content(index: Int) = novelPage(text, starts[index], starts.getOrNull(index + 1) ?: text.length, indent, gap)
    fun layout(index: Int) = measurer.measure(content(index),style,constraints=Constraints(maxWidth=width))
    fun visibleOffset(): Int {
        val index = state.firstVisibleItemIndex.coerceIn(starts.indices)
        val lines = layout(index)
        val line = lines.getLineForVerticalPosition(state.firstVisibleItemScrollOffset.toFloat())
        return starts[index] + lines.getLineStart(line)
    }
    LaunchedEffect(text,command,style,width,indent,gap) {
        val position = latestAnchor.coerceIn(0,text.length)
        val match = starts.binarySearch(position)
        val index = if (match >= 0) match else (-match - 2).coerceAtLeast(0)
        val lines = layout(index)
        val line = lines.getLineForOffset(position - starts[index])
        state.scrollToItem(index,lines.getLineTop(line).roundToInt())
        ready = true
    }
    LaunchedEffect(ready,state) {
        if (!ready) return@LaunchedEffect
        var scrolled = false
        snapshotFlow { state.isScrollInProgress }.distinctUntilChanged().collect { active ->
            if (active) scrolled = true
            else if (scrolled) {
                scrolled = false
                onMoved(visibleOffset())
            }
        }
    }
    LaunchedEffect(ready,auto,speed,state,density) {
        if (!ready || !auto) return@LaunchedEffect
        val pixelsPerSecond = with(density) { speed.dp.toPx() }
        var previous = withFrameNanos { it }
        var lastSaved = previous
        try {
            state.scroll {
                while (state.canScrollForward) {
                    val now = withFrameNanos { it }
                    val elapsed = (now - previous).coerceIn(0L,100_000_000L)
                    previous = now
                    scrollBy(pixelsPerSecond * (elapsed / 1_000_000_000f))
                    if (now - lastSaved >= 900_000_000L) {
                        onMoved(visibleOffset())
                        lastSaved = now
                    }
                }
            }
        } finally {
            onStop()
        }
    }
    LazyColumn(state=state, modifier=modifier.pointerInput(Unit) {
        awaitEachGesture {
            awaitFirstDown(requireUnconsumed=false,pass=PointerEventPass.Initial)
            onStop()
        }
    }) {
        items(starts.size,key={ starts[it] }) { index ->
            val start = starts[index]
            val piece = remember(text,index,indent,gap) { content(index) }
            var field by remember(piece) { mutableStateOf(TextFieldValue(piece)) }
            BasicTextField(field, onValueChange={ next ->
                field = next
                val selected = next.selection
                onSelect(if (selected.collapsed) null else start + selected.min until start + selected.max)
            },modifier=Modifier.fillMaxWidth(), readOnly=true, textStyle=style)
        }
    }
}
