package io.nyangmeong.smartroutine.recipe

import kotlin.math.abs
import kotlin.math.ceil

/**
 * 그림으로 화면 틀 비교. 표본 사진과 지금 화면을 작은 칸(밝기 평균)으로 나눠 **틀 영역** 칸만 비교한다.
 * - 틀 영역: 표본 트리에서 목록 밖 요소(글자·id가 있는 것)의 자리. 트리가 비면(게임) 화면 전체.
 * - 상태 표시줄(시각·알림)은 뺀다.
 * - 표본이 둘 이상이면 표본끼리 많이 다른 칸(매번 바뀌는 그림·광고)을 뺀다.
 * 안드로이드 객체 없이 밝기 배열로 계산한다(사진 → 밝기는 [ScreenSamples]).
 */
object FrameMatch {
    /** 칸 한 변(사진 픽셀). 사진 가로 270이면 27칸 */
    const val CELL = 10

    /** 이 정도 밝기 차이(0~255)까지는 같은 칸 */
    private const val SAME = 16

    /** 표본끼리 이만큼 다르면 바뀌는 칸 */
    private const val VARIES = 24

    /** 화면 위 이 비율은 상태 표시줄로 보고 뺀다 */
    private const val STATUS_BAR = 0.04f

    /** 화면 대부분을 덮는 요소(배경·바깥 틀)는 영역으로 안 씀 */
    private const val BIG = 0.6f

    /** 밝기 사진: 가로 [w] 세로 [h], [px]는 0~255 */
    class Lum(val w: Int, val h: Int, val px: IntArray)

    /** 칸마다 밝기 평균 */
    class Grid(val cols: Int, val rows: Int, val cells: FloatArray)

    fun grid(l: Lum, cols: Int = l.w / CELL, rows: Int = l.h / CELL): Grid {
        val out = FloatArray(cols * rows)
        val cw = l.w.toFloat() / cols
        val ch = l.h.toFloat() / rows
        for (r in 0 until rows) for (c in 0 until cols) {
            val x0 = (c * cw).toInt(); val x1 = ((c + 1) * cw).toInt().coerceAtMost(l.w)
            val y0 = (r * ch).toInt(); val y1 = ((r + 1) * ch).toInt().coerceAtMost(l.h)
            var sum = 0L
            var n = 0
            for (y in y0 until y1) for (x in x0 until x1) { sum += l.px[y * l.w + x]; n++ }
            out[r * cols + c] = if (n == 0) 0f else sum.toFloat() / n
        }
        return Grid(cols, rows, out)
    }

    /** 표본 하나: 칸 밝기 + 그 표본 트리 + 찍을 때 화면 크기 */
    class Sample(val grid: Grid, val nodes: List<ScreenSamples.Node>, val screenW: Int, val screenH: Int)

    /** 틀 영역 칸 (true = 비교함) */
    fun mask(samples: List<Sample>): BooleanArray {
        val g = samples.first().grid
        val m = BooleanArray(g.cols * g.rows)
        val skipRows = (g.rows * STATUS_BAR).toInt().coerceAtLeast(1)
        for (s in samples) {
            val sx = g.cols.toFloat() / s.screenW
            val sy = g.rows.toFloat() / s.screenH
            for (n in s.nodes) {
                if (n.inList || (n.feature.isEmpty() && n.id.isEmpty())) continue
                val area = (n.r - n.l).toFloat() * (n.b - n.t) / (s.screenW.toFloat() * s.screenH)
                if (area <= 0f || area > BIG) continue
                // 끝 칸은 요소가 실제로 걸친 칸까지 (오른쪽·아래 경계가 칸 경계면 다음 칸은 안 넣음)
                val c0 = (n.l * sx).toInt().coerceIn(0, g.cols - 1); val c1 = (ceil(n.r * sx).toInt() - 1).coerceIn(c0, g.cols - 1)
                val r0 = (n.t * sy).toInt().coerceIn(0, g.rows - 1); val r1 = (ceil(n.b * sy).toInt() - 1).coerceIn(r0, g.rows - 1)
                for (r in r0..r1) for (c in c0..c1) m[r * g.cols + c] = true
            }
        }
        if (m.none { it }) m.fill(true)
        for (r in 0 until skipRows) for (c in 0 until g.cols) m[r * g.cols + c] = false
        if (samples.size >= 2) {
            for (i in m.indices) {
                if (!m[i]) continue
                val vals = samples.map { it.grid.cells.getOrElse(i) { 0f } }
                if (vals.max() - vals.min() > VARIES) m[i] = false
            }
        }
        return m
    }

    /** 지금 화면 [cur]가 표본들과 틀 영역에서 얼마나 같은지(0~1): 표본마다 같은 칸의 비율 중 가장 큰 것. 비교할 칸이 없으면 null */
    fun similarity(cur: Grid, samples: List<Sample>, skip: BooleanArray? = null): Float? {
        val usable = samples.filter { it.grid.cols == cur.cols && it.grid.rows == cur.rows }
        if (usable.isEmpty()) return null
        val m = mask(usable)
        if (skip != null && skip.size == m.size) for (i in m.indices) if (skip[i]) m[i] = false
        val n = m.count { it }
        if (n == 0) return null
        return usable.maxOf { s ->
            var same = 0
            for (i in m.indices) if (m[i] && abs(cur.cells[i] - s.grid.cells[i]) <= SAME) same++
            same.toFloat() / n
        }
    }

    /** 후보끼리 가를 칸이 이보다 적으면 같은 칸을 빼지 않고 비교한다 */
    private const val MIN_CELLS = 8

    /**
     * 후보 상태마다 점수. 후보들의 표본이 서로 같은 칸(형제 화면이 같이 가진 머리·하단 탭)은 후보를 가르지 못하므로 빼고,
     * 서로 다른 칸에서만 비교한다 (인식에서 형제와 같이 가진 특징의 무게가 0인 것과 같은 뜻).
     * 발견·혜택 탭 사진은 그대로 비교하면 0.81로 비슷했다 (2026-12-31). 비교할 칸이 없는 후보는 빠짐
     */
    fun scores(cur: Grid, byState: Map<String, List<Sample>>): Map<String, Float> {
        val firsts = byState.values.mapNotNull { l -> l.firstOrNull { it.grid.cols == cur.cols && it.grid.rows == cur.rows } }
        val shared = if (firsts.size >= 2) BooleanArray(cur.cols * cur.rows) { i ->
            val v = firsts.map { it.grid.cells[i] }
            v.max() - v.min() <= SAME
        } else null
        return byState.mapNotNull { (k, list) ->
            val usable = list.filter { it.grid.cols == cur.cols && it.grid.rows == cur.rows }
            if (usable.isEmpty()) return@mapNotNull null
            val m = mask(usable)
            val left = shared?.let { sh -> m.indices.count { m[it] && !sh[it] } } ?: 0
            val skip = shared?.takeIf { left >= MIN_CELLS }
            similarity(cur, usable, skip)?.let { k to it }
        }.toMap()
    }

    /** 고를 때 기준: 가장 높은 것이 이 이상이고 둘째와 [MARGIN] 넘게 차이 나야 고른다 */
    const val PICK = 0.8f
    const val MARGIN = 0.1f

    /** 후보마다 점수 → 고른 것 (못 고르면 null) */
    fun pick(scores: Map<String, Float>): String? {
        val sorted = scores.entries.sortedByDescending { it.value }
        val top = sorted.firstOrNull() ?: return null
        if (top.value < PICK) return null
        val second = sorted.getOrNull(1)?.value ?: 0f
        return top.key.takeIf { top.value - second > MARGIN }
    }
}
