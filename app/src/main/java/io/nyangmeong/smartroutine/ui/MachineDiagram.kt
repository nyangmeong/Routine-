package io.nyangmeong.smartroutine.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.nyangmeong.smartroutine.recipe.Effect
import io.nyangmeong.smartroutine.recipe.Machine
import io.nyangmeong.smartroutine.recipe.Transition
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * v3 상태 머신 그림. 상자 = 전이에 나오는 상태(`@start` 포함), 화살표 = 전이.
 * 줄 = `@start`에서 몇 번 만에 오는지. 상자를 누르면 [onState], 화살표 이름을 누르면 [onTransition].
 * 화살표: 이동 = 실선, 할 일 = 점선, 미확인 = 흐린 점선. 기본 경로는 굵게
 */
@Composable
fun MachineDiagram(m: Machine, onState: (String) -> Unit, onTransition: (Transition) -> Unit, modifier: Modifier = Modifier) {
    val nodes = remember(m) { nodesOf(m) }
    val layers = remember(m) { layersOf(m, nodes) }
    val rows = (layers.values.maxOrNull() ?: 0) + 1
    val measurer = rememberTextMeasurer()
    val cs = MaterialTheme.colorScheme
    val rowH = 150.dp
    // 그린 자리 (누르기 판정용). 그릴 때마다 새로 채운다
    val hits = remember(m) { HitMap() }
    Canvas(
        modifier.fillMaxWidth().height(rowH * rows).pointerInput(m) {
            detectTapGestures { p ->
                hits.labels.lastOrNull { it.first.inflate(8f).contains(p) }?.let { onTransition(it.second); return@detectTapGestures }
                hits.boxes.lastOrNull { it.first.contains(p) }?.second?.takeIf { it != Machine.START }?.let(onState)
            }
        },
    ) {
        hits.boxes.clear()
        hits.labels.clear()
        val rowPx = rowH.toPx()
        val pad = 8.dp.toPx()
        val nodeStyle = TextStyle(fontSize = 12.sp, color = cs.onSurface, textAlign = TextAlign.Center, lineHeight = 15.sp)
        val labelStyle = TextStyle(fontSize = 11.sp, color = cs.onSurface)

        class Box(val c: Offset, val w: Float, val h: Float, val text: androidx.compose.ui.text.TextLayoutResult) {
            fun rect() = Rect(c.x - w / 2, c.y - h / 2, c.x + w / 2, c.y + h / 2)
        }
        val boxes = HashMap<String, Box>()
        layers.entries.groupBy({ it.value }, { it.key }).forEach { (row, ids) ->
            val ordered = nodes.filter { it in ids }
            val slot = size.width / ordered.size
            val maxW = min(slot - 10.dp.toPx(), 180.dp.toPx())
            ordered.forEachIndexed { i, id ->
                val label = if (id == Machine.START) "시작" else shortName(m, id)
                val t = measurer.measure(
                    AnnotatedString(label), nodeStyle, overflow = TextOverflow.Ellipsis, maxLines = 3,
                    constraints = Constraints(maxWidth = max(1, (maxW - pad * 2).toInt())),
                )
                val stagger = if (ordered.size > 2) (if (i % 2 == 0) -0.22f else 0.22f) * rowPx else 0f
                boxes[id] = Box(Offset(slot * (i + 0.5f), rowPx * (row + 0.5f) + stagger), t.size.width + pad * 2, t.size.height + pad * 2, t)
            }
        }

        class Curve(val start: Offset, val ctrl: Offset, val end: Offset, val t: Transition)
        val curves = mutableListOf<Curve>()
        for (t in m.transitions) {
            val effect = m.effectOf(t)
            for (f in t.from) for (to in t.to.orEmpty()) {
                val a = boxes[f] ?: continue
                val b = boxes[to] ?: continue
                val color = when (effect) {
                    Effect.NONE -> cs.primary
                    Effect.NEEDED -> cs.tertiary
                    Effect.UNKNOWN -> cs.outline
                }
                val width = (if (t.route != null) 2.5f else 1.5f).dp.toPx()
                val dash = if (effect == Effect.NONE) null else PathEffect.dashPathEffect(floatArrayOf(14f, 10f))
                if (f == to) {
                    // 같은 상태로 돌아오는 전이: 상자 오른쪽 고리
                    val r = a.rect()
                    val s = Offset(r.right, a.c.y - a.h / 4)
                    val e = Offset(r.right, a.c.y + a.h / 4)
                    val ctrl = Offset(r.right + 46.dp.toPx(), a.c.y)
                    drawPath(Path().apply { moveTo(s.x, s.y); quadraticTo(ctrl.x, ctrl.y, e.x, e.y) }, color, style = Stroke(width, pathEffect = dash))
                    curves += Curve(s, ctrl, e, t)
                    continue
                }
                val d = b.c - a.c
                val len = hypot(d.x, d.y).coerceAtLeast(1f)
                val n = Offset(-d.y / len, d.x / len)
                val bend = (len * 0.2f).coerceIn(24.dp.toPx(), 60.dp.toPx())
                val ctrl = (a.c + b.c) / 2f + n * bend
                val start = clip(a.c, ctrl, a.w / 2, a.h / 2)
                val end = clip(b.c, ctrl, b.w / 2, b.h / 2)
                drawPath(Path().apply { moveTo(start.x, start.y); quadraticTo(ctrl.x, ctrl.y, end.x, end.y) }, color.copy(alpha = 0.85f), style = Stroke(width, pathEffect = dash))
                val u = (end - ctrl).let { v -> v / hypot(v.x, v.y).coerceAtLeast(1f) }
                val perp = Offset(-u.y, u.x)
                val head = 10.dp.toPx()
                val l = end - u * head + perp * head * 0.5f
                val rr = end - u * head - perp * head * 0.5f
                drawPath(Path().apply { moveTo(end.x, end.y); lineTo(l.x, l.y); lineTo(rr.x, rr.y); close() }, color)
                curves += Curve(start, ctrl, end, t)
            }
        }

        boxes.forEach { (id, b) ->
            val tl = Offset(b.c.x - b.w / 2, b.c.y - b.h / 2)
            val final = m.state(id)?.final != null
            val strong = id == Machine.START || final
            drawRoundRect(cs.surfaceContainerHighest, tl, Size(b.w, b.h), CornerRadius(10.dp.toPx()))
            drawRoundRect(
                if (strong) cs.primary else cs.outline, tl, Size(b.w, b.h), CornerRadius(10.dp.toPx()),
                style = Stroke((if (strong) 2.5f else 1f).dp.toPx()),
            )
            drawText(b.text, topLeft = Offset(b.c.x - b.text.size.width / 2f, tl.y + pad))
            hits.boxes += b.rect() to id
        }

        val taken = boxes.values.map { it.rect() }.toMutableList()
        curves.forEach { c ->
            val name = (c.t.route?.let { "$it. " } ?: "") + actionShort(c.t)
            val t = measurer.measure(
                AnnotatedString(name), labelStyle, maxLines = 1, overflow = TextOverflow.Ellipsis,
                constraints = Constraints(maxWidth = 110.dp.toPx().toInt()),
            )
            val w = t.size.width + 8.dp.toPx()
            val h = t.size.height + 4.dp.toPx()
            fun at(k: Float): Rect {
                val p = c.start * ((1 - k) * (1 - k)) + c.ctrl * (2 * k * (1 - k)) + c.end * (k * k)
                return Rect(p.x - w / 2, p.y - h / 2, p.x + w / 2, p.y + h / 2)
            }
            val rect = listOf(0.5f, 0.38f, 0.62f, 0.28f, 0.72f, 0.2f, 0.8f).map(::at).firstOrNull { r -> taken.none { it.overlaps(r) } } ?: at(0.5f)
            taken += rect
            drawRoundRect(cs.surface, rect.topLeft, rect.size, CornerRadius(6.dp.toPx()))
            drawRoundRect(cs.outlineVariant, rect.topLeft, rect.size, CornerRadius(6.dp.toPx()), style = Stroke(1.dp.toPx()))
            drawText(t, topLeft = Offset(rect.left + 4.dp.toPx(), rect.top + 2.dp.toPx()))
            hits.labels += rect to c.t
        }
    }
}

/** 그림에 필요한 너비(dp): 상자가 가장 많은 줄 × 상자 하나 자리 */
fun machineDiagramWidth(m: Machine): Int {
    val nodes = nodesOf(m)
    val most = layersOf(m, nodes).values.groupingBy { it }.eachCount().values.maxOrNull() ?: 1
    return most * 130
}

private class HitMap {
    val boxes = mutableListOf<Pair<Rect, String>>()
    val labels = mutableListOf<Pair<Rect, Transition>>()
}

/** 전이에 나오는 상태들 (파일 순서, @start 먼저) */
private fun nodesOf(m: Machine): List<String> {
    val out = LinkedHashSet<String>()
    if (m.transitions.any { Machine.START in it.from }) out += Machine.START
    for (t in m.transitions) {
        t.from.filter { it != Machine.ANY }.forEach { out += it }
        t.to.orEmpty().filter { it != Machine.START }.forEach { out += it }
    }
    return out.filter { it == Machine.START || m.state(it) != null }
}

/** @start에서 전이 몇 번 만에 오는지. 못 오는 상태는 맨 아래 줄 */
private fun layersOf(m: Machine, nodes: List<String>): Map<String, Int> {
    val d = HashMap<String, Int>()
    val q = ArrayDeque<String>()
    val roots = if (Machine.START in nodes) listOf(Machine.START) else nodes.take(1)
    roots.forEach { d[it] = 0; q += it }
    while (q.isNotEmpty()) {
        val cur = q.removeFirst()
        for (t in m.transitions) {
            if (cur !in t.from) continue
            for (to in t.to.orEmpty()) if (to in nodes && to !in d) { d[to] = d.getValue(cur) + 1; q += to }
        }
        // 부모 상태에 오면 그 자식(팝업·조건 화면)에도 있을 수 있다
        nodes.filter { it !in d && it.startsWith("$cur/") }.forEach { d[it] = d.getValue(cur) + 1; q += it }
    }
    val last = (d.values.maxOrNull() ?: 0) + 1
    return nodes.associateWith { d[it] ?: last }
}

/** 상자 글자: 마지막 두 단계 이름 (부모/자식) */
private fun shortName(m: Machine, path: String): String {
    val parts = path.split('/')
    val name = parts.takeLast(2).joinToString("\n")
    val s = m.state(path)
    return if (s?.final != null) "$name\n(끝)" else name
}

fun actionShort(t: Transition): String = when (val a = t.action) {
    is io.nyangmeong.smartroutine.recipe.Action.Tap -> a.target.textAny.firstOrNull() ?: a.target.textContains.firstOrNull()
        ?: a.target.resourceId?.substringAfter(":id/") ?: a.target.className ?: "누르기"
    is io.nyangmeong.smartroutine.recipe.Action.Launch -> "앱 실행"
    is io.nyangmeong.smartroutine.recipe.Action.Open -> "링크 열기"
    io.nyangmeong.smartroutine.recipe.Action.Back -> "뒤로"
    io.nyangmeong.smartroutine.recipe.Action.Home -> "홈"
    is io.nyangmeong.smartroutine.recipe.Action.Scroll -> "넘기기"
    is io.nyangmeong.smartroutine.recipe.Action.Wait -> "기다리기"
    is io.nyangmeong.smartroutine.recipe.Action.Input -> "글자 넣기"
    is io.nyangmeong.smartroutine.recipe.Action.LongPress -> (a.target.textAny.firstOrNull() ?: a.target.textContains.firstOrNull() ?: "요소") + " 길게"
    is io.nyangmeong.smartroutine.recipe.Action.Drag -> "끌기"
}

private fun clip(c: Offset, toward: Offset, hw: Float, hh: Float): Offset {
    val d = toward - c
    if (d.x == 0f && d.y == 0f) return c
    val sx = if (d.x != 0f) hw / kotlin.math.abs(d.x) else Float.MAX_VALUE
    val sy = if (d.y != 0f) hh / kotlin.math.abs(d.y) else Float.MAX_VALUE
    return c + d * min(1f, min(sx, sy))
}
