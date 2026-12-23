package io.nyangmeong.smartroutine.screen

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 화면 지문 비교와 루프 찾기. 값은 S25 갤스 덤프에서 가져왔다 (QA.md I1) */
class ScreenPrintTest {
    private val store = "com.sec.android.app.samsungapps"
    private val main = "com.sec.android.app.samsungapps.SamsungAppsMainActivity"
    private val web = "com.sec.android.app.samsungapps.promotion.gmp.GmpWebViewActivity"

    private fun print(
        activity: String? = main, selected: List<String> = emptyList(), heading: String? = null,
        ids: Set<String> = emptySet(), texts: Set<String> = emptySet(), pkg: String = store, title: String = "스토어",
    ) = ScreenPrint(pkg, activity, title, heading, selected, ids, texts)

    private val common = setOf("main_tablayout", "icon", "title", "option_menu_search", "option_menu_coupons")

    @Test fun `같은 탭은 내용이 바뀌어도 같은 화면 (불러오는 중, 스크롤)`() {
        val a = print(selected = listOf("갤럭시 스토어", "혜택"), ids = common + "top_event_layout", texts = setOf("발견", "게임", "출석체크", "첫 결제 할인"))
        val b = print(selected = listOf("갤럭시 스토어", "혜택"), ids = common, texts = setOf("발견", "게임"))
        assertTrue(a.sameScreen(b))
    }

    @Test fun `화면 이름은 길어지지 않는다 (Chrome 창 제목·주소가 카드를 화면 밖으로 밀던 문제)`() {
        val url = "google.com/search?q=" + "x".repeat(800)
        val p = print(pkg = "com.android.chrome", activity = null, title = "Chrome: 오픈소스 라이선스 인기 - Google 검색 " + url, selected = listOf(url, "전체"))
        assertTrue(p.name, p.name.length <= 40 + 4 + 20 + 1 + 20)
    }

    @Test fun `아이콘 버튼의 선택은 탭이 아니다 (YouTube 자막 토글)`() {
        assertFalse(ScreenPrint.isTabSelection("android.widget.ImageView"))
        assertFalse(ScreenPrint.isTabSelection("android.widget.ImageButton"))
        assertFalse(ScreenPrint.isTabSelection("androidx.appcompat.widget.AppCompatImageView"))
        assertTrue(ScreenPrint.isTabSelection("android.widget.LinearLayout")) // 시계·갤스 하단 탭
        assertTrue(ScreenPrint.isTabSelection("android.widget.TextView")) // HoYoLAB 필터, 갤스 위 탭
        assertTrue(ScreenPrint.isTabSelection("android.widget.Button")) // YouTube '내 페이지'
    }

    @Test fun `구조가 비슷해도 선택된 탭이 다르면 다른 화면 (앱 탭 vs 게임 탭)`() {
        val app = print(selected = listOf("앱", "추천"), ids = common, texts = setOf("발견", "게임", "앱"))
        val game = print(selected = listOf("게임", "추천"), ids = common, texts = setOf("발견", "게임", "앱"))
        assertFalse(app.sameScreen(game))
    }

    @Test fun `액티비티가 다르면 다른 화면, 같은 WebView라도 제목이 다르면 다른 화면`() {
        val benefit = print(selected = listOf("혜택"))
        val attend = print(activity = web, title = "프로모션 상세정보", heading = "위클리 출석체크")
        val other = print(activity = web, title = "프로모션 상세정보", heading = "연말 감사제")
        assertFalse(benefit.sameScreen(attend))
        assertFalse(attend.sameScreen(other))
        assertTrue(attend.sameScreen(attend.copy(texts = setOf("출석체크하기"))))
    }

    @Test fun `탭도 제목도 없으면 내용으로 가른다`() {
        val a = print(activity = null, ids = setOf("a", "b", "c"), texts = setOf("제품명", "모델명", "상태"))
        val same = a.copy(texts = setOf("제품명", "모델명", "상태", "법률 정보"))
        val diff = a.copy(texts = setOf("네트워크 추가", "Wi-Fi"))
        assertTrue(a.sameScreen(same))
        assertFalse(a.sameScreen(diff))
    }

    @Test fun `우리가 스크롤해서 내용이 통째로 바뀌면 같은 화면, 스크롤 없이 바뀌면 새 화면`() {
        val top = print(activity = "Homepage", title = "설정", ids = setOf("title", "icon"), texts = setOf("연결", "디스플레이"))
        val bottom = top.copy(ids = setOf("title", "summary"), texts = setOf("디지털 웰빙", "휴대전화 정보"))
        val t = ScreenTracker()
        t.observe(top)
        assertNull(t.observe(bottom, scrolled = true))
        assertEquals(1, t.current?.no)
        assertNotNull(ScreenTracker().apply { observe(top) }.observe(bottom))
    }

    @Test fun `다른 앱은 다른 화면`() {
        assertEquals(0f, print().similarity(print(pkg = "com.android.settings")), 0f)
    }

    @Test fun `열쇠 비교는 저장된 조건만 따진다`() {
        val saved = ScreenPrint.Key(store, main, null, listOf("혜택"))
        assertTrue(saved.matches(print(selected = listOf("갤럭시 스토어", "혜택")).key))
        assertFalse(saved.matches(print(selected = listOf("게임", "추천")).key))
        assertFalse(saved.matches(print(activity = web).key))
    }

    @Test fun `앞으로만 가면 루프 아님, A-B를 3번 오가면 루프`() {
        val a = print(selected = listOf("혜택"))
        val b = print(activity = web, heading = "출석")
        val c = print(selected = listOf("게임"))
        val t = ScreenTracker()
        listOf(c, a, b).forEach { t.observe(it) }
        assertNull(t.loop())
        assertNull(t.observe(b)) // 같은 화면은 이력에 안 쌓임
        listOf(a, b, a, b).forEach { t.observe(it) }
        val loop = t.loop()
        assertNotNull(loop)
        assertEquals(listOf(2, 3), loop!!.map { it.no })
        assertEquals("S1 → S2 → S3 → S2 → S3 → S2 → S3", t.summary().lineSequence().first())
    }

    @Test fun `세 화면 순환도 루프`() {
        val (a, b, c) = listOf("a", "b", "c").map { print(selected = listOf(it)) }
        val t = ScreenTracker()
        repeat(3) { listOf(a, b, c).forEach { t.observe(it) } }
        assertEquals(3, t.loop()?.size)
    }
}
