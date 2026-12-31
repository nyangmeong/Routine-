package io.nyangmeong.smartroutine.recipe

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FrameMatchTest {
    private val w = 100
    private val h = 200

    /** 바탕 [bg], 위쪽 띠(틀: 머리 버튼 자리)는 [head], 아래 목록 자리는 [list] */
    private fun lum(bg: Int, head: Int, list: Int) = FrameMatch.Lum(w, h, IntArray(w * h) { i ->
        val y = i / w
        when {
            y in 20..49 -> head
            y in 100..189 -> list
            else -> bg
        }
    })

    private val nodes = listOf(
        ScreenSamples.Node("Button", "head", "t:셔플", true, false, 0, 200, 1000, 500),       // 화면 1000×2000 기준
        ScreenSamples.Node("TextView", "song", "h:x", false, true, 0, 1000, 1000, 1900),      // 목록 안: 영역 아님
    )

    private fun sample(l: FrameMatch.Lum) = FrameMatch.Sample(FrameMatch.grid(l), nodes, 1000, 2000)

    @Test
    fun listContentDoesNotMatterButFrameDoes() {
        val player = listOf(sample(lum(30, 200, 90)), sample(lum(30, 200, 160)))
        // 목록 내용이 달라도(셔플) 틀이 같으면 같은 화면
        assertEquals(1f, FrameMatch.similarity(FrameMatch.grid(lum(30, 200, 10)), player)!!, 0.001f)
        // 틀(머리 띠)이 다르면 다른 화면
        assertTrue(FrameMatch.similarity(FrameMatch.grid(lum(30, 60, 90)), player)!! < 0.2f)
    }

    @Test
    fun variesBetweenSamplesIsMasked() {
        // 두 표본에서 머리 띠가 서로 다르면(바뀌는 배너) 그 칸은 비교에서 빠지고, 남는 칸이 없으면 null
        val s = listOf(sample(lum(30, 200, 90)), sample(lum(30, 20, 90)))
        val m = FrameMatch.mask(s)
        assertTrue(m.none { it })
        assertNull(FrameMatch.similarity(FrameMatch.grid(lum(30, 200, 90)), s))
    }

    @Test
    fun siblingsSharedCellsAreIgnored() {
        // 형제 탭: 머리 띠 대부분은 같고(200) 왼쪽 일부(선택된 탭 표시)만 다름. 그대로 비교하면 서로 비슷하게 나온다
        fun tab(mark: Int) = FrameMatch.Lum(w, h, IntArray(w * h) { i ->
            val x = i % w; val y = i / w
            when {
                y in 20..49 && x < 30 -> mark
                y in 20..49 -> 200
                else -> 30
            }
        })
        val a = sample(tab(250))
        val b = sample(tab(100))
        val cur = FrameMatch.grid(tab(250))
        val plain = FrameMatch.similarity(cur, listOf(b))!!
        assertTrue(plain >= 0.69f)
        val s = FrameMatch.scores(cur, mapOf("a" to listOf(a), "b" to listOf(b)))
        assertEquals(1f, s.getValue("a"), 0.001f)
        assertTrue(s.getValue("b") < 0.1f)
        assertEquals("a", FrameMatch.pick(s))
    }

    @Test
    fun pickNeedsLevelAndMargin() {
        assertEquals("a", FrameMatch.pick(mapOf("a" to 0.95f, "b" to 0.6f)))
        assertNull(FrameMatch.pick(mapOf("a" to 0.95f, "b" to 0.9f)))
        assertNull(FrameMatch.pick(mapOf("a" to 0.7f, "b" to 0.1f)))
    }
}
