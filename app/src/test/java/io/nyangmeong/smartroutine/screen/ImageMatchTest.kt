package io.nyangmeong.smartroutine.screen

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class ImageMatchTest {
    /** 잔잔한 무늬 배경 (실제 화면처럼 완전히 고르지 않게) */
    private fun background(w: Int, h: Int, seed: Int) = Random(seed).let { r ->
        ImageMatch.Gray(w, h, FloatArray(w * h) { i -> 200f + ((i % w) / 7 % 3) * 4f + r.nextFloat() * 3f })
    }

    /** 아이콘 같은 무늬: 원과 가로줄 */
    private fun icon(s: Int) = ImageMatch.Gray(s, s, FloatArray(s * s) { i ->
        val x = i % s - s / 2
        val y = i / s - s / 2
        when {
            x * x + y * y < (s / 3) * (s / 3) -> 40f
            y == s / 4 || y == s / 4 + 1 -> 120f
            else -> 230f
        }
    })

    private fun paste(img: ImageMatch.Gray, t: ImageMatch.Gray, ox: Int, oy: Int, gain: Float = 1f, bias: Float = 0f) {
        for (y in 0 until t.h) for (x in 0 until t.w) img.px[(oy + y) * img.w + ox + x] = t[x, y] * gain + bias
    }

    @Test
    fun `붙여 둔 그림의 자리를 찾는다`() {
        val img = background(270, 585, 1)
        val t = icon(40)
        paste(img, t, 123, 401)
        val hit = ImageMatch.find(img, t)
        assertNotNull(hit)
        assertEquals(123, hit!!.x)
        assertEquals(401, hit.y)
        assertTrue("점수 ${hit.score}", hit.score > 0.95)
    }

    @Test
    fun `밝기와 대비가 달라도 찾는다 (어두운 모드 아님, 화면 밝기 차이 정도)`() {
        val img = background(200, 300, 2)
        val t = icon(30)
        paste(img, t, 50, 211, gain = 0.8f, bias = 20f)
        val hit = ImageMatch.find(img, t)!!
        assertEquals(50, hit.x)
        assertEquals(211, hit.y)
        assertTrue(hit.score > 0.9)
    }

    @Test
    fun `없는 그림은 점수가 낮다`() {
        val img = background(200, 300, 3)
        val hit = ImageMatch.find(img, icon(30))
        assertTrue("점수 ${hit?.score}", hit == null || hit.score < 0.5)
    }

    @Test
    fun `한 색 그림은 밋밋하다고 본다`() {
        assertTrue(ImageMatch.isFlat(ImageMatch.Gray(10, 10, FloatArray(100) { 128f })))
        assertTrue(!ImageMatch.isFlat(icon(20)))
    }

    @Test
    fun `같은 아이콘이 둘이면 둘레까지 넓혀 자른다`() {
        val img = ImageMatch.Gray(200, 120, FloatArray(200 * 120) { 200f })
        val ic = icon(20)
        paste(img, ic, 20, 20)
        paste(img, ic, 140, 20)
        // 첫 아이콘 아래에만 있는 표시
        paste(img, ImageMatch.Gray(10, 10, FloatArray(100) { 60f }), 25, 50)
        val b = ImageMatch.pickCrop(img, 30, 30, first = ImageMatch.Box(20, 20, 20, 20))
        assertNotNull(b)
        assertTrue("아이콘 테두리만으론 모호: $b", b!!.w > 20)
        assertTrue("표시를 품음: $b", b.t + b.h >= 60)
        // 자른 그림으로 찾으면 첫 아이콘 자리
        val hit = ImageMatch.find(img, ImageMatch.crop(img, b.l, b.t, b.w, b.h))!!
        assertEquals(b.l, hit.x)
        assertEquals(b.t, hit.y)
    }

    @Test
    fun `밋밋한 곳만 있으면 자르지 않는다`() {
        val img = ImageMatch.Gray(100, 100, FloatArray(100 * 100) { 128f })
        assertEquals(null, ImageMatch.pickCrop(img, 50, 50))
    }

    @Test
    fun `자를 범위 밖(상태 표시줄)과 피할 곳(녹화 팝업)은 넣지 않는다`() {
        val img = background(200, 200, 3)
        paste(img, icon(20), 10, 12)
        val b = ImageMatch.pickCrop(img, 20, 22, area = ImageMatch.Box(0, 10, 200, 180))!!
        assertTrue("위 10줄 빼고: $b", b.t >= 10)
        val avoid = ImageMatch.Box(0, 0, 60, 60)
        assertEquals(null, ImageMatch.pickCrop(img, 20, 22, sides = listOf(30), avoid = avoid))
    }

    @Test
    fun `피할 곳(실행 팝업)에 있는 닮은 그림은 찾지 않는다`() {
        val img = background(200, 200, 5)
        val ic = icon(20)
        paste(img, ic, 150, 150)
        assertEquals(150, ImageMatch.find(img, ic)!!.x)
        val hit = ImageMatch.find(img, ic, avoid = ImageMatch.Box(140, 140, 60, 60))
        assertTrue("팝업 자리 밖: $hit", hit == null || hit.score < 0.8 || hit.x + 20 <= 140 || hit.y + 20 <= 140)
    }
}
