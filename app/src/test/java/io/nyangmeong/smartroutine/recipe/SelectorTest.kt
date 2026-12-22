package io.nyangmeong.smartroutine.recipe

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** AI가 누른 글자로 다음에도 찾을 조건 만들기 (QA.md T) */
class SelectorTest {
    @Test
    fun stableFor() {
        assertEquals(Selector(textAny = listOf("내 페이지")), Selector.stableFor("내 페이지"))
        assertEquals(
            Selector(textContains = listOf("보컬로이드, 우타이테")),
            Selector.stableFor("재생목록 - 보컬로이드, 우타이테 - 공개 - 동영상 553개 - 오늘 업데이트됨"),
        )
        assertNull("숫자만 바뀌는 글자는 다시 못 찾음", Selector.stableFor("동영상 553개"))
        assertNull(Selector.stableFor("  "))
    }
}
