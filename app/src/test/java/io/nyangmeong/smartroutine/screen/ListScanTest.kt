package io.nyangmeong.smartroutine.screen

import io.nyangmeong.smartroutine.recipe.ScreenView
import io.nyangmeong.smartroutine.recipe.Sig
import io.nyangmeong.smartroutine.recipe.SigFeatures
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ListScanTest {
    private fun n(parent: Int, cls: String = "android.widget.FrameLayout", id: String = "", scroll: Boolean = false) = ListScan.Node(parent, cls, id, scroll)

    @Test
    fun recyclerViewDescendantsAreInList() {
        val nodes = listOf(
            n(-1),                                                  // 0 root
            n(0, "android.widget.TextView", "app:id/title"),        // 1 제목: 목록 밖
            n(0, "androidx.recyclerview.widget.RecyclerView", scroll = true), // 2 목록
            n(2, "android.widget.LinearLayout", "app:id/row"),     // 3 칸
            n(3, "android.widget.TextView", "app:id/song"),         // 4 칸 안 글자
            n(2, "android.widget.LinearLayout", "app:id/row"),     // 5
        )
        assertEquals(setOf(3, 4, 5), ListScan.inside(nodes))
    }

    @Test
    fun repeatingChildrenMakeAList() {
        // 클래스 이름이 일반 View인 목록(Compose 등): 같은 모양 자식 셋 이상이면 목록
        val rows = (1..3).map { n(1, "android.view.View", "") }
        val nodes = listOf(n(-1), n(0, "android.view.View", scroll = true)) + rows
        assertEquals(setOf(2, 3, 4), ListScan.inside(nodes))
    }

    @Test
    fun pageScrollViewIsNotAList() {
        // 화면 전체를 넘기는 ScrollView: 자식 모양이 제각각
        val nodes = listOf(
            n(-1),
            n(0, "android.widget.ScrollView", scroll = true),
            n(1, "android.widget.TextView", "app:id/a"),
            n(1, "android.widget.Button", "app:id/b"),
            n(1, "android.widget.ImageView", "app:id/c"),
        )
        assertTrue(ListScan.inside(nodes).isEmpty())
    }

    @Test
    fun frameFeaturesSkipListTextButKeepSlotIds() {
        val v = ScreenView(
            "app", ".Player", false, "재생 목록", emptyList(), listOf(
                ScreenView.Item("셔플", "", "app:id/shuffle", "Button", true, 0),
                ScreenView.Item("노래 하나", "", "app:id/song", "TextView", true, 100, inList = true),
                ScreenView.Item("가수 이름", "", "app:id/artist", "TextView", false, 120, inList = true),
            )
        )
        val all = SigFeatures.of(v, "s")
        val frame = SigFeatures.frame(v, "s")
        assertTrue("t:노래 하나" in all)
        assertFalse("t:노래 하나" in frame)
        assertFalse(frame.any { it.startsWith("h:") })
        assertTrue("id:song" in frame && "id:artist" in frame && "t:셔플" in frame && "t:재생 목록" in frame)
    }

    @Test
    fun observeCountsAllButAddsOnlyFrame() {
        val s = Sig.first(listOf("t:a", "t:old")).observe(present = listOf("t:a", "t:old", "t:song"), add = listOf("t:a"))
        assertEquals(2 to 2, s.f["t:old"]) // 예전에 넣은 특징은 그대로 셈
        assertFalse("t:song" in s.f)      // 내용은 새로 넣지 않음
    }
}
