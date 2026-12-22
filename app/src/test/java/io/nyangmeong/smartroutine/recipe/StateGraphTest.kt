package io.nyangmeong.smartroutine.recipe

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StateGraphTest {
    private val act = "com.sec.android.app.samsungapps.SamsungAppsMainActivity"
    private fun scr(vararg tabs: String) = ScreenHint("스토어 [${tabs.joinToString("·")}]", act, null, tabs.toList())
    private val web = ScreenHint("프로모션", "x.GmpWebViewActivity", "위클리 출석체크", emptyList())
    private fun tap(t: String, at: ScreenHint? = null) = Step.Tap(Selector(textAny = listOf(t)), false, false, 15000, 1500, at)
    private val launch = Step.Launch("com.sec.android.app.samsungapps", 15000)
    private val verify = Step.Verify(Selector(textContains = listOf("완료")), 5000)

    private val S1 = scr("메뉴, 새 콘텐츠 사용 가능") // 배지 문구가 붙은 날
    private val S2 = scr("발견")
    private val S3 = scr("갤럭시 스토어", "혜택")
    private val S4 = scr("앱", "추천")
    private val S5 = scr("게임", "추천")

    /** 최적화 결과를 단계 이름(누른 글자)으로 */
    private fun names(g: StateGraph<String>, steps: List<Step>, r: StateGraph.Result<String>) = r.items.map {
        when (it) {
            is StateGraph.Item.Keep -> (steps[it.index] as? Step.Tap)?.target?.textAny?.first() ?: steps[it.index]::class.simpleName!!
            is StateGraph.Item.FromGraph -> it.edge.step
        }
    }

    /** 누를 글자와 그 화면으로 레시피 단계를 만든다 (단계 JSON의 screen) */
    private fun run(seq: List<Pair<String, ScreenHint?>>): Pair<List<Step>, List<ScreenHint?>> {
        val steps = listOf<Step>(launch) + seq.map { tap(it.first, it.second) } + verify
        return steps to StateGraph.screens(steps)
    }

    /** 단계 위치의 누른 글자를 간선 내용으로 */
    private fun graph(steps: List<Step>) = StateGraph.fromRecipe(steps) { path ->
        var list = steps
        for (k in 0 until path.size - 1) list = (list[path[k]] as Step.IfSeen).steps
        (list[path.last()] as Step.Tap).target.textAny.first()
    }

    @Test
    fun storeWanderingRunBecomesShort() {
        // S25 실행 로그(2026-12-22 15:25)의 실제 순서
        val (steps, pre) = run(listOf(
            "발견" to S1, "혜택" to S2, "앱" to S3, "메뉴" to S4, "게임" to S1, "발견" to S5, "앱" to S2, "혜택" to S4,
            "메뉴" to S3, "앱" to S1, "게임" to S4, "발견" to S5, "앱" to S2, "혜택" to S4, "메뉴" to S3, "혜택" to scr("메뉴"),
            "출석체크" to S3, "출석체크하기" to web,
        ))
        val g = graph(steps)
        val r = g.optimize(steps, pre)
        assertEquals(listOf("Launch", "혜택", "출석체크", "출석체크하기", "Verify"), names(g, steps, r))
        assertEquals(15, r.removed)
        assertTrue("배지 문구가 달라도 같은 노드", g.nodes.count { it.hint.selected.any { s -> s.startsWith("메뉴") } } == 1)
    }

    @Test
    fun tapThatKeepsScreenIsABarrier() {
        // S1 → S2 → (S2에서 동의 체크: 화면 그대로) → S1 → 혜택: 동의가 낀 구간은 남긴다
        val (steps, pre) = run(listOf("설정" to S1, "동의" to S2, "뒤로" to S2, "혜택" to S1, "출석체크" to S3))
        val g = graph(steps)
        val r = g.optimize(steps, pre)
        assertTrue(names(g, steps, r).containsAll(listOf("설정", "동의")))
    }

    @Test
    fun aiStepIsABarrierAndNotRecorded() {
        // 화면 모름(null) = AI 복구로 넘어간 단계: 간선도 안 생기고 그 너머로는 안 줄인다
        val (steps, pre) = run(listOf("발견" to S1, "엉뚱" to null, "게임" to S1, "혜택" to S5, "출석체크" to S3))
        val g = graph(steps)
        assertTrue(g.edges.none { it.step == "엉뚱" })
        assertTrue(names(g, steps, g.optimize(steps, pre)).contains("엉뚱"))
    }

    @Test
    fun actionInsideLoopIsKept() {
        // 메뉴 → (탭) 혜택 → '쿠폰 받기'(버튼, 쿠폰함 화면으로 감) → ←뒤로 → 혜택 화면 → 출석체크.
        // 받기는 화면이 바뀌었지만 무언가를 했을 수 있어 남긴다. 뒤로는 이동이지만 앞이 받기라 그대로
        val coupon = ScreenHint("쿠폰함", "x.CouponActivity", "쿠폰함", emptyList())
        val (steps, pre) = run(listOf("혜택" to S1, "쿠폰 받기" to S3, "뒤로" to coupon, "출석체크" to S3, "출석체크하기" to web))
        val g = graph(steps)
        assertEquals(0, g.optimize(steps, pre).changes.size)
        // 쿠폰함 길은 지름길로 쓰지 않는다
        assertTrue(!g.isNav(g.edges.first { it.step == "쿠폰 받기" }))
        assertTrue(g.isNav(g.edges.first { it.step == "뒤로" }))
    }

    @Test
    fun normalization() {
        assertEquals("메뉴", ScreenHint.normTab("메뉴, 새 콘텐츠 사용 가능"))
        assertEquals("구독", ScreenHint.normTab("구독: 새로운 콘텐츠 이용 가능"))
        assertEquals("알림 #개", ScreenHint.normTab("알림 3개"))
        assertTrue(scr("혜택").sameScreen(S3))
        assertTrue(!scr("추천", "혜택").sameScreen(S3))
        assertEquals("위클리 출석체크", ScreenHint.normHeading("위클리 출석체크 [명조 워더링 웨이브]"))
        assertEquals("출석 #일차", ScreenHint.normHeading(" 출석 (이벤트) 12일차 "))
        assertTrue(web.sameScreen(web.copy(heading = "위클리 출석체크 [다른 게임]")))
    }

    /** 조건 블록 안 단계도 이어 그린다. AI가 넣은 블록(화면 적힘)도 그대로. 건너뛰면 블록 첫 화면에 머무므로 없는 길은 안 만든다 */
    @Test
    fun ifSeenBlockIsBranch() {
        val consent = ScreenHint("동의", "x.GmpWebViewActivity", "이벤트 동의", emptyList())
        val done = ScreenHint("완료", "x.DoneActivity", "출석 완료", emptyList())
        val steps = listOf(
            launch,
            tap("출석체크", S3),
            Step.IfSeen(Selector(textAny = listOf("이벤트 참여하기")), 3000, false, listOf(tap("이벤트 참여하기", web), tap("동의", consent))),
            tap("출석체크하기", web),
            Step.Verify(Selector(textContains = listOf("완료")), 5000, 0, done),
        )
        val g = graph(steps)
        assertEquals(4, g.edges.size)
        assertEquals(1, g.edges.first { it.sig == "출석체크" }.count)
        assertTrue(g.edges.any { it.sig == "동의" && g.nodes.first { n -> n.id == it.to }.hint == web })
        assertTrue("확인 단계 화면이 마지막 누르기의 도착점", g.edges.any { it.sig == "출석체크하기" && g.nodes.first { n -> n.id == it.to }.hint == done })
        // 화면이 안 적힌 누르기 뒤로는 길이 끊긴다
        val g2 = graph(listOf(launch, tap("출석체크", S3), tap("모름"), tap("출석체크하기", web), verify))
        assertEquals(0, g2.edges.size)
        // S25 설정 예: 폰 정보 → [소프트웨어 정보 보이면 누르기] → 확인(소프트웨어 정보). 설정 → 소프트웨어 정보 길은 없다
        val settings = ScreenHint("설정", "x.Home", null, emptyList())
        val about = ScreenHint("폰 정보", "x.Sub", "폰 정보", emptyList())
        val sw = ScreenHint("소프트웨어 정보", "x.Sub", "소프트웨어 정보", emptyList())
        val g3 = graph(listOf(
            launch, tap("폰 정보", settings),
            Step.IfSeen(Selector(textAny = listOf("소프트웨어 정보")), 3000, false, listOf(tap("소프트웨어 정보", about))),
            Step.Verify(Selector(textContains = listOf("Android 버전")), 3000, 0, sw),
        ))
        assertEquals(listOf("폰 정보", "소프트웨어 정보"), g3.edges.map { it.sig })
        // 블록 첫 화면을 모르면 블록 뒤로 바로 잇는다
        val g4 = graph(listOf(launch, tap("폰 정보", settings), Step.IfSeen(Selector(textAny = listOf("x")), 3000, false, listOf(tap("x"))), Step.Verify(Selector(textContains = listOf("y")), 3000, 0, about)))
        assertEquals(1, g4.edges.size)
    }

    @Test
    fun sameScreenNotAnEdge() {
        val g = StateGraph<String>()
        assertFalse("화면이 그대로면 안 넣음", g.observe(web, web, "출석체크하기", "출석"))
        assertTrue(g.observe(scr("혜택"), scr("앱"), "앱", "앱"))
        assertTrue(g.isNav(g.edges.first { it.sig == "앱" }))
    }
}
