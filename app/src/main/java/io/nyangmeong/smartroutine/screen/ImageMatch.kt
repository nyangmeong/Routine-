package io.nyangmeong.smartroutine.screen

import kotlin.math.sqrt

/**
 * 그림 찾기: 화면(흑백)에서 작은 그림(흑백)이 있는 자리를 정규화 상관(NCC)으로 찾는다. 밝기·대비가 조금 달라도 맞는다.
 * 같은 기기 해상도를 가정한다(녹화한 폰에서 실행). 빠르게 하려고 작게 줄여 전체를 훑고, 큰 크기에서 그 둘레만 다듬는다.
 * 안드로이드 Bitmap에 기대지 않는 순수 계산이라 단위 테스트를 한다.
 */
object ImageMatch {
    class Gray(val w: Int, val h: Int, val px: FloatArray) {
        operator fun get(x: Int, y: Int) = px[y * w + x]
    }

    /** 찾은 자리(그림 왼쪽 위, [Gray] 좌표)와 점수(-1~1) */
    data class Hit(val x: Int, val y: Int, val score: Double)

    fun fromArgb(argb: IntArray, w: Int, h: Int): Gray {
        val out = FloatArray(w * h)
        for (i in out.indices) {
            val c = argb[i]
            out[i] = (((c shr 16) and 0xff) * 0.299f + ((c shr 8) and 0xff) * 0.587f + (c and 0xff) * 0.114f)
        }
        return Gray(w, h, out)
    }

    /** 정수 배로 줄임 (칸 평균) */
    fun shrink(g: Gray, f: Int): Gray {
        if (f <= 1) return g
        val w = g.w / f
        val h = g.h / f
        val out = FloatArray(w * h)
        for (y in 0 until h) for (x in 0 until w) {
            var s = 0f
            for (dy in 0 until f) for (dx in 0 until f) s += g[x * f + dx, y * f + dy]
            out[y * w + x] = s / (f * f)
        }
        return Gray(w, h, out)
    }

    /** 그림이 너무 밋밋하면(한 색) 어디든 맞으므로 찾지 않는다 */
    fun isFlat(t: Gray): Boolean {
        val m = t.px.average()
        val v = t.px.sumOf { (it - m) * (it - m) } / t.px.size
        return sqrt(v) < 6.0
    }

    /**
     * [img]에서 [tpl]이 가장 잘 맞는 자리. [x0]..[x1], [y0]..[y1]은 왼쪽 위가 될 수 있는 범위(포함). 맞는 곳이 없으면 null
     */
    fun best(
        img: Gray, tpl: Gray, x0: Int = 0, y0: Int = 0, x1: Int = img.w - tpl.w, y1: Int = img.h - tpl.h,
        /** 이 자리(왼쪽 위)는 건너뜀 */
        skip: ((Int, Int) -> Boolean)? = null,
    ): Hit? {
        if (tpl.w > img.w || tpl.h > img.h) return null
        val ax0 = x0.coerceIn(0, img.w - tpl.w)
        val ay0 = y0.coerceIn(0, img.h - tpl.h)
        val ax1 = x1.coerceIn(ax0, img.w - tpl.w)
        val ay1 = y1.coerceIn(ay0, img.h - tpl.h)
        val n = tpl.w * tpl.h
        val tm = tpl.px.average().toFloat()
        val t = FloatArray(n) { tpl.px[it] - tm }
        val tNorm = sqrt(t.sumOf { (it * it).toDouble() })
        if (tNorm < 1e-6) return null
        // 창마다 평균·분산을 빨리 구하려고 적분 영상
        val iw = img.w + 1
        val sum = DoubleArray(iw * (img.h + 1))
        val sq = DoubleArray(iw * (img.h + 1))
        for (y in 0 until img.h) {
            var rs = 0.0
            var rq = 0.0
            for (x in 0 until img.w) {
                val v = img[x, y].toDouble()
                rs += v
                rq += v * v
                sum[(y + 1) * iw + x + 1] = sum[y * iw + x + 1] + rs
                sq[(y + 1) * iw + x + 1] = sq[y * iw + x + 1] + rq
            }
        }
        fun box(a: DoubleArray, x: Int, y: Int) =
            a[(y + tpl.h) * iw + x + tpl.w] - a[y * iw + x + tpl.w] - a[(y + tpl.h) * iw + x] + a[y * iw + x]
        var best: Hit? = null
        for (y in ay0..ay1) for (x in ax0..ax1) {
            if (skip != null && skip(x, y)) continue
            val s = box(sum, x, y)
            val var0 = box(sq, x, y) - s * s / n
            if (var0 <= 1e-6) continue
            var dot = 0.0
            var k = 0
            for (ty in 0 until tpl.h) {
                val row = (y + ty) * img.w + x
                for (tx in 0 until tpl.w) {
                    dot += img.px[row + tx] * t[k]
                    k++
                }
            }
            // Σ(I-μI)(T-μT) = Σ I·(T-μT) (T-μT의 합이 0이므로)
            val score = dot / (sqrt(var0) * tNorm)
            if (best == null || score > best.score) best = Hit(x, y, score)
        }
        return best
    }

    /**
     * 두 단계로 찾기: [img]·[tpl]을 [coarse]배로 줄여 전체를 훑고, 원래 크기에서 그 둘레(±[coarse]+1)만 다듬는다.
     * 반환 자리는 원래 크기 좌표
     */
    fun find(img: Gray, tpl: Gray, coarse: Int = 2, avoid: Box? = null): Hit? {
        // [avoid](우리 팝업)와 겹치는 자리는 보지 않는다: 팝업의 ✕가 닫기 아이콘과 닮아 눌린 적이 있다
        fun over(x: Int, y: Int) = avoid != null && x < avoid.l + avoid.w && avoid.l < x + tpl.w && y < avoid.t + avoid.h && avoid.t < y + tpl.h
        val skip: ((Int, Int) -> Boolean)? = if (avoid == null) null else { x, y -> over(x, y) }
        val si = shrink(img, coarse)
        val st = shrink(tpl, coarse)
        if (st.w < 4 || st.h < 4) return best(img, tpl, skip = skip)
        val c = best(si, st, skip = if (avoid == null) null else { x, y -> over(x * coarse, y * coarse) }) ?: return null
        val r = coarse + 1
        return best(img, tpl, c.x * coarse - r, c.y * coarse - r, c.x * coarse + r, c.y * coarse + r, skip)
    }

    /** [g]의 (l,t)부터 w×h를 잘라 냄 (범위 안이어야 함) */
    fun crop(g: Gray, l: Int, t: Int, w: Int, h: Int): Gray {
        val out = FloatArray(w * h)
        for (y in 0 until h) System.arraycopy(g.px, (t + y) * g.w + l, out, y * w, w)
        return Gray(w, h, out)
    }

    /** 자른 자리 (왼쪽 위·크기, [Gray] 좌표) */
    data class Box(val l: Int, val t: Int, val w: Int, val h: Int)

    /**
     * 녹화 사진 [img]에서 (cx,cy)를 누른 것을 실행 때 다시 찾을 수 있게 자를 자리를 고른다.
     * [first](누른 요소의 테두리)가 있으면 먼저, 그다음 [sides] 크기의 정사각형을 차례로 해 보고,
     * 밋밋하지 않고 다른 곳에 [UNIQUE]보다 닮은 자리가 없는 첫 자리. 없으면 null.
     * [area]: 자를 수 있는 범위(상태 표시줄·내비게이션 바처럼 바뀌는 곳을 뺀 곳), [avoid]: 겹치면 안 되는 곳(녹화 팝업)
     */
    fun pickCrop(
        img: Gray, cx: Int, cy: Int, first: Box? = null, sides: List<Int> = listOf(60, 90, 130), coarse: Int = 2,
        area: Box? = null, avoid: Box? = null,
    ): Box? {
        val tries = listOfNotNull(first) + sides.map { s -> Box(cx - s / 2, cy - s / 2, s, s) }
        val al = (area?.l ?: 0).coerceIn(0, img.w - 1)
        val at = (area?.t ?: 0).coerceIn(0, img.h - 1)
        val ar = (area?.let { it.l + it.w } ?: img.w).coerceIn(al + 1, img.w)
        val ab = (area?.let { it.t + it.h } ?: img.h).coerceIn(at + 1, img.h)
        for (b0 in tries) {
            val l = b0.l.coerceIn(al, ar - 1)
            val t = b0.t.coerceIn(at, ab - 1)
            val w = minOf(b0.l + b0.w, ar) - l
            val h = minOf(b0.t + b0.h, ab) - t
            if (w < 8 || h < 8) continue
            if (avoid != null && l < avoid.l + avoid.w && avoid.l < l + w && t < avoid.t + avoid.h && avoid.t < t + h) continue
            val tpl = crop(img, l, t, w, h)
            if (isFlat(tpl)) continue
            if (rival(img, tpl, l, t, coarse) >= UNIQUE) continue
            return Box(l, t, w, h)
        }
        return null
    }

    /** 다른 곳에 이보다 닮은 자리가 있으면 그 그림은 어디를 누를지 모호하다 */
    const val UNIQUE = 0.9

    /** [tpl]이 제자리(ox,oy) 말고 가장 잘 맞는 점수 (줄여서 대강) */
    fun rival(img: Gray, tpl: Gray, ox: Int, oy: Int, coarse: Int = 2): Double {
        val si = shrink(img, coarse)
        val st = shrink(tpl, coarse)
        if (st.w < 4 || st.h < 4) return best(img, tpl) { x, y -> kotlin.math.abs(x - ox) < tpl.w / 2 && kotlin.math.abs(y - oy) < tpl.h / 2 }?.score ?: -1.0
        val hw = st.w / 2
        val hh = st.h / 2
        return best(si, st) { x, y -> kotlin.math.abs(x - ox / coarse) < hw && kotlin.math.abs(y - oy / coarse) < hh }?.score ?: -1.0
    }
}
