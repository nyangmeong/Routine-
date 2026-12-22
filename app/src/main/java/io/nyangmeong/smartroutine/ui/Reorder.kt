package io.nyangmeong.smartroutine.ui

import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex

/**
 * 꾹 눌러 끌어서 순서를 바꾸는 세로 목록 (항목이 수십 개 이하라 LazyColumn 없이).
 * 끌면 바로 옆 항목의 절반을 넘을 때마다 [onMove]로 한 칸씩 옮긴다.
 *
 * [content]의 `wasDragged()`: 끌기가 막 끝난 항목이면 true (끌기 뒤 손 뗌이 클릭으로 들어오면 무시하라는 뜻)
 */
@Composable
fun <T> ReorderColumn(
    items: List<T>,
    key: (T) -> Any,
    onMove: (from: Int, to: Int) -> Unit,
    modifier: Modifier = Modifier,
    spacing: Dp = 8.dp,
    enabled: Boolean = true,
    onDragEnd: () -> Unit = {},
    content: @Composable (item: T, index: Int, dragging: Boolean, wasDragged: () -> Boolean) -> Unit,
) {
    val heights = remember { mutableStateMapOf<Any, Int>() }
    var draggingKey by remember { mutableStateOf<Any?>(null) }
    var offset by remember { mutableFloatStateOf(0f) }
    // 끌기가 끝난 항목과 시각: 끌기 뒤 손 뗌이 클릭으로 들어오면 무시하려고 (state가 아니어도 됨)
    val lastDrag = remember { arrayOf<Any?>(null, 0L) }
    val spacingPx = with(LocalDensity.current) { spacing.toPx() }
    val haptic = LocalHapticFeedback.current
    val currentItems by rememberUpdatedState(items)
    val currentMove by rememberUpdatedState(onMove)
    val currentEnd by rememberUpdatedState(onDragEnd)

    Column(modifier, verticalArrangement = Arrangement.spacedBy(spacing)) {
        items.forEachIndexed { index, item ->
            val k = key(item)
            key(k) {
                val dragging = draggingKey == k
                val m = Modifier
                    .onSizeChanged { heights[k] = it.height }
                    .zIndex(if (dragging) 1f else 0f)
                    .graphicsLayer { translationY = if (dragging) offset else 0f }
                    .then(if (dragging) Modifier.shadow(8.dp) else Modifier)
                    .then(
                        if (!enabled) Modifier else Modifier.pointerInput(k) {
                            detectDragGesturesAfterLongPress(
                                onDragStart = {
                                    draggingKey = k
                                    offset = 0f
                                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                },
                                onDrag = { change, amount ->
                                    change.consume()
                                    offset += amount.y
                                    val list = currentItems
                                    val i = list.indexOfFirst { key(it) == k }
                                    if (i < 0) return@detectDragGesturesAfterLongPress
                                    if (offset > 0 && i < list.size - 1) {
                                        val h = (heights[key(list[i + 1])] ?: 0) + spacingPx
                                        if (offset > h / 2) {
                                            currentMove(i, i + 1)
                                            offset -= h
                                        }
                                    } else if (offset < 0 && i > 0) {
                                        val h = (heights[key(list[i - 1])] ?: 0) + spacingPx
                                        if (-offset > h / 2) {
                                            currentMove(i, i - 1)
                                            offset += h
                                        }
                                    }
                                },
                                onDragEnd = { lastDrag[0] = k; lastDrag[1] = System.currentTimeMillis(); draggingKey = null; offset = 0f; currentEnd() },
                                onDragCancel = { lastDrag[0] = k; lastDrag[1] = System.currentTimeMillis(); draggingKey = null; offset = 0f; currentEnd() },
                            )
                        },
                    )
                androidx.compose.foundation.layout.Box(m) {
                    content(item, index, dragging) {
                        lastDrag[0] == k && System.currentTimeMillis() - (lastDrag[1] as Long) < 500
                    }
                }
            }
        }
    }
}
