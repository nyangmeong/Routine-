package io.nyangmeong.smartroutine.ui

import androidx.compose.foundation.Canvas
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
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.nyangmeong.smartroutine.recipe.StateGraph
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * 상태 머신 그림: 화면은 상자, 누르기는 화살표(실선 = 이동, 점선 = 동작, 굵을수록 여러 번 확인).
 *
 * 배치: 첫 화면(처음 기록된 노드)에서 몇 번 눌러 가는지로 줄을 나눈다(위 → 아래).
 * 화살표는 살짝 휘게 그려서 A→B와 B→A가 겹치지 않는다.
 */
@Composable
fun <T> GraphDiagram(g: StateGraph<T>, modifier: Modifier = Modifier) {
    val layers = remember(g) { layers(g) }
    val rows = (layers.values.maxOrNull() ?: 0) + 1
    val crowded = layers.values.groupingBy { it }.eachCount().values.any { it > 2 }
    val measurer = rememberTextMeasurer()
    val cs = MaterialTheme.colorScheme
    val rowH = if (crowded) 190.dp else 150.dp
    val labels = remember(g) { g.nodes.associate { it.id to shortName(g, it.hint) } }
    Canvas(modifier.fillMaxWidth().height(rowH * rows)) {
        val rowPx = rowH.toPx()
        val pad = 8.dp.toPx()
        val nodeStyle = TextStyle(fontSize = 12.sp, color = cs.onSurface, textAlign = TextAlign.Center, lineHeight = 15.sp)
        val labelStyle = TextStyle(fontSize = 11.sp, color = cs.onSurface)

        // 상자 위치·크기. 한 줄에 셋 이상이면 위아래로 엇갈려 놓아 옆 상자끼리의 화살표가 비스듬히 보이게
        data class Box(val c: Offset, val w: Float, val h: Float, val text: androidx.compose.ui.text.TextLayoutResult) {
            fun rect() = Rect(c.x - w / 2, c.y - h / 2, c.x + w / 2, c.y + h / 2)
        }
        val boxes = HashMap<String, Box>()
        layers.entries.groupBy({ it.value }, { it.key }).forEach { (row, ids) ->
            val ordered = g.nodes.map { it.id }.filter { it in ids }
            val slot = size.width / ordered.size
            val maxW = min(slot - 10.dp.toPx(), 180.dp.toPx())
            ordered.forEachIndexed { i, id ->
                val t = measurer.measure(
                    AnnotatedString(labels[id].orEmpty()), nodeStyle, overflow = TextOverflow.Ellipsis, maxLines = 3,
                    constraints = Constraints(maxWidth = max(1, (maxW - pad * 2).toInt())),
                )
                val stagger = if (ordered.size > 2) (if (i % 2 == 0) -0.22f else 0.22f) * rowPx else 0f
                boxes[id] = Box(Offset(slot * (i + 0.5f), rowPx * (row + 0.5f) + stagger), t.size.width + pad * 2, t.size.height + pad * 2, t)
            }
        }

        // 화살표
        data class Curve(val start: Offset, val ctrl: Offset, val end: Offset, val text: String)
        val curves = mutableListOf<Curve>()
        for (e in g.edges) {
            val a = boxes[e.from] ?: continue
            val b = boxes[e.to] ?: continue
            val nav = g.isNav(e)
            val d = b.c - a.c
            val len = hypot(d.x, d.y).coerceAtLeast(1f)
            val n = Offset(-d.y / len, d.x / len)
            val bend = (len * 0.2f).coerceIn(24.dp.toPx(), 60.dp.toPx())
            val ctrl = (a.c + b.c) / 2f + n * bend
            val start = clip(a.c, ctrl, a.w / 2, a.h / 2)
            val end = clip(b.c, ctrl, b.w / 2, b.h / 2)
            val color = if (nav) cs.primary else cs.tertiary
            val width = (1.5f + min(e.count, 5) * 0.5f).dp.toPx()
            drawPath(
                Path().apply { moveTo(start.x, start.y); quadraticTo(ctrl.x, ctrl.y, end.x, end.y) },
                color.copy(alpha = 0.85f),
                style = Stroke(width, pathEffect = if (nav) null else PathEffect.dashPathEffect(floatArrayOf(14f, 10f))),
            )
            // 화살촉
            val u = (end - ctrl).let { v -> v / hypot(v.x, v.y).coerceAtLeast(1f) }
            val perp = Offset(-u.y, u.x)
            val head = 10.dp.toPx()
            val l = end - u * head + perp * head * 0.5f
            val r = end - u * head - perp * head * 0.5f
            drawPath(Path().apply { moveTo(end.x, end.y); lineTo(l.x, l.y); lineTo(r.x, r.y); close() }, color)
            curves += Curve(start, ctrl, end, e.sig.substringBefore(',') + if (e.count > 1) " ×${e.count}" else "")
        }

        // 상자 (첫 화면은 굵은 테두리)
        val first = g.nodes.firstOrNull()?.id
        boxes.forEach { (id, b) ->
            val tl = Offset(b.c.x - b.w / 2, b.c.y - b.h / 2)
            drawRoundRect(cs.surfaceContainerHighest, tl, Size(b.w, b.h), CornerRadius(10.dp.toPx()))
            drawRoundRect(
                if (id == first) cs.primary else cs.outline, tl, Size(b.w, b.h), CornerRadius(10.dp.toPx()),
                style = Stroke((if (id == first) 2.5f else 1f).dp.toPx()),
            )
            drawText(b.text, topLeft = Offset(b.c.x - b.text.size.width / 2f, tl.y + pad))
        }

        // 화살표 이름: 상자나 다른 이름과 겹치면 화살표를 따라 옮겨 본다
        val taken = boxes.values.map { it.rect() }.toMutableList()
        curves.forEach { c ->
            val t = measurer.measure(
                AnnotatedString(c.text), labelStyle, maxLines = 1, overflow = TextOverflow.Ellipsis,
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
            drawText(t, topLeft = Offset(rect.left + 4.dp.toPx(), rect.top + 2.dp.toPx()))
        }
    }
}

/**
 * 상자 안 글자: 한 레시피 안에서는 앱 이름이 거의 같으므로 빼고 제목·선택된 탭만.
 * 다른 앱 화면(첫 화면과 패키지가 다름)이거나 둘 다 없으면 전체 이름
 */
private fun <T> shortName(g: StateGraph<T>, h: io.nyangmeong.smartroutine.recipe.ScreenHint): String {
    val mainPkg = g.nodes.firstOrNull()?.hint?.activity?.let { act -> act.split('.').take(4).joinToString(".") }
    val samePkg = mainPkg == null || h.activity == null || h.activity.startsWith(mainPkg)
    val parts = listOfNotNull(h.heading?.takeIf { it.isNotBlank() }, h.selected.takeIf { it.isNotEmpty() }?.joinToString("·"))
    return if (samePkg && parts.isNotEmpty()) parts.joinToString("\n") else h.name
}

/** 첫 노드에서의 거리(줄). 닿지 않는 노드는 아래 줄에 차례로 */
private fun <T> layers(g: StateGraph<T>): Map<String, Int> {
    val layer = LinkedHashMap<String, Int>()
    var base = 0
    for (root in g.nodes) {
        if (root.id in layer) continue
        val q = ArrayDeque(listOf(root.id))
        layer[root.id] = base
        while (q.isNotEmpty()) {
            val n = q.removeFirst()
            for (e in g.edges) if (e.from == n && e.to !in layer) {
                layer[e.to] = layer[n]!! + 1
                q += e.to
            }
        }
        base = (layer.values.maxOrNull() ?: 0) + 1
    }
    return layer
}

/** 상자 가운데 [c]에서 [toward] 쪽으로 나가는 선이 상자 테두리와 만나는 점 */
private fun clip(c: Offset, toward: Offset, hw: Float, hh: Float): Offset {
    val d = toward - c
    if (abs(d.x) < 0.01f && abs(d.y) < 0.01f) return c
    val t = min(if (abs(d.x) > 0.01f) hw / abs(d.x) else Float.MAX_VALUE, if (abs(d.y) > 0.01f) hh / abs(d.y) else Float.MAX_VALUE)
    return c + d * min(t, 1f)
}
