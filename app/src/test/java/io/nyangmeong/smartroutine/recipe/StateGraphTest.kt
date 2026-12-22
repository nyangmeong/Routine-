package io.nyangmeong.smartroutine.recipe

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class StateGraphTest {
    private val act = "com.sec.android.app.samsungapps.SamsungAppsMainActivity"
    private fun scr(vararg tabs: String) = ScreenHint("스토어 [${tabs.joinToString("·")}]", act, null, tabs.toList())
    private val web = ScreenHint("프로모션", "x.GmpWebViewActivity", "위클리 출석체크", emptyList())
    private fun tap(t: String, optional: Boolean = false) = Step.Tap(Selector(textAny = listOf(t)), optional, false, 15000, 1500)
    private val launch = Step.Launch("com.sec.android.app.samsungapps", 15000)
    private val verify = Step.Verify(Selector(textContains = listOf("완료")), 5000)

    private val S1 = scr("메뉴, 새 콘텐츠 사용 가능") // 배지 문구가 붙은 날
    private val S2 = scr("발견")
    private val S3 = scr("갤럭시 스토어", "혜택")
    private val S4 = scr("앱", "추천")
    private val S5 = scr("게임", "추천")

    /** 단계와 화면 목록으로 기록하고, 단계 이름(누른 글자)으로 결과를 돌려준다 */
    private fun names(g: StateGraph<String>, steps: List<Step>, r: StateGraph.Result<String>) = r.items.map {
        when (it) {
            is StateGraph.Item.Keep -> (steps[it.index] as? Step.Tap)?.target?.textAny?.first() ?: steps[it.index]::class.simpleName!!
            is StateGraph.Item.FromGraph -> it.edge.step
        }
    }

    private fun run(seq: List<Pair<String, ScreenHint?>>): Pair<List<Step>, List<ScreenHint?>> =
        (listOf<Step>(launch) + seq.map { tap(it.first) } + verify) to (listOf<ScreenHint?>(null) + seq.map { it.second } + null)

    private fun record(g: StateGraph<String>, steps: List<Step>, pre: List<ScreenHint?>, now: Long = 1000) =
        g.record(steps, pre, steps.map { (it as? Step.Tap)?.target?.textAny?.first() }, now)

    @Test
    fun storeWanderingRunBecomesShort() {
        // S25 실행 로그(2026-12-22 15:25)의 실제 순서
        val (steps, pre) = run(listOf(
            "발견" to S1, "혜택" to S2, "앱" to S3, "메뉴" to S4, "게임" to S1, "발견" to S5, "앱" to S2, "혜택" to S4,
            "메뉴" to S3, "앱" to S1, "게임" to S4, "발견" to S5, "앱" to S2, "혜택" to S4, "메뉴" to S3, "혜택" to scr("메뉴"),
            "출석체크" to S3, "출석체크하기" to web,
        ))
        val g = StateGraph<String>()
        record(g, steps, pre)
        val r = g.optimize(steps, pre)
        assertEquals(listOf("Launch", "혜택", "출석체크", "출석체크하기", "Verify"), names(g, steps, r))
        assertEquals(15, r.removed)
        assertTrue("배지 문구가 달라도 같은 노드", g.nodes.count { it.hint.selected.any { s -> s.startsWith("메뉴") } } == 1)
    }

    @Test
    fun shortcutFromAnotherRun() {
        // 1번 실행: 발견 → 앱 → 혜택 탭을 거쳐 출석체크. 2번 실행: 발견 화면에서 바로 혜택
        val (steps, pre) = run(listOf("앱" to S2, "혜택" to S4, "출석체크" to S3, "출석체크하기" to web))
        val g = StateGraph<String>()
        record(g, steps, pre)
        assertEquals(0, g.optimize(steps, pre).changes.size)
        val (steps2, pre2) = run(listOf("혜택" to S2, "출석체크" to S3, "출석체크하기" to web))
        record(g, steps2, pre2, 2000)
        val r = g.optimize(steps, pre)
        assertEquals(listOf("Launch", "혜택", "출석체크", "출석체크하기", "Verify"), names(g, steps, r))
    }

    @Test
    fun tapThatKeepsScreenIsABarrier() {
        // S1 → S2 → (S2에서 동의 체크: 화면 그대로) → S1 → 혜택: 동의가 낀 구간은 남긴다
        val (steps, pre) = run(listOf("설정" to S1, "동의" to S2, "뒤로" to S2, "혜택" to S1, "출석체크" to S3))
        val g = StateGraph<String>()
        record(g, steps, pre)
        val r = g.optimize(steps, pre)
        assertTrue(names(g, steps, r).containsAll(listOf("설정", "동의")))
    }

    @Test
    fun aiStepIsABarrierAndNotRecorded() {
        // 화면 모름(null) = AI 복구로 넘어간 단계: 간선도 안 생기고 그 너머로는 안 줄인다
        val (steps, pre) = run(listOf("발견" to S1, "엉뚱" to null, "게임" to S1, "혜택" to S5, "출석체크" to S3))
        val g = StateGraph<String>()
        record(g, steps, pre)
        assertTrue(g.edges.none { it.step == "엉뚱" })
        assertTrue(names(g, steps, g.optimize(steps, pre)).contains("엉뚱"))
    }

    @Test
    fun actionInsideLoopIsKept() {
        // 메뉴 → (탭) 혜택 → '쿠폰 받기'(버튼, 쿠폰함 화면으로 감) → ←뒤로 → 혜택 화면 → 출석체크.
        // 받기는 화면이 바뀌었지만 무언가를 했을 수 있어 남긴다. 뒤로는 이동이지만 앞이 받기라 그대로
        val coupon = ScreenHint("쿠폰함", "x.CouponActivity", "쿠폰함", emptyList())
        val (steps, pre) = run(listOf("혜택" to S1, "쿠폰 받기" to S3, "뒤로" to coupon, "출석체크" to S3, "출석체크하기" to web))
        val g = StateGraph<String>()
        record(g, steps, pre)
        assertEquals(0, g.optimize(steps, pre).changes.size)
        // 다른 실행에서 혜택 → 쿠폰함 → 뒤로를 거쳐도, 쿠폰함 길은 지름길로 쓰지 않는다
        assertTrue(!g.isNav(g.edges.first { it.step == "쿠폰 받기" }))
        assertTrue(g.isNav(g.edges.first { it.step == "뒤로" }))
    }

    @Test
    fun noShortcutThroughActionEdge() {
        // 1번: 메뉴 → 앱 탭 → 게임 탭 → 혜택 탭 (이동 3개). 2번: 메뉴에서 '이벤트 배너'(버튼)로 혜택 화면에 감
        val (steps, pre) = run(listOf("앱" to S1, "게임" to S4, "혜택" to S5, "출석체크" to S3, "출석체크하기" to web))
        val g = StateGraph<String>()
        record(g, steps, pre)
        val (s2, p2) = run(listOf("이벤트 배너" to S1, "출석체크" to S3, "출석체크하기" to web))
        record(g, s2, p2, 2000)
        // 배너 길(1단계)은 버튼이라 안 쓰고, 탭만으로 된 길은 원래와 같아 바꿀 게 없다
        assertEquals(0, g.optimize(steps, pre).changes.size)
    }

    @Test
    fun countsAndPrune() {
        val (steps, pre) = run(listOf("혜택" to S2, "출석체크" to S3, "출석체크하기" to web))
        val g = StateGraph<String>()
        record(g, steps, pre, 1000)
        record(g, steps, pre, 2000)
        assertEquals(2, g.edges.size)
        assertTrue(g.edges.all { it.count == 2 })
        g.prune(2000 + StateGraph.MAX_AGE_MS + 1)
        assertEquals(0, g.edges.size)
        assertEquals(0, g.nodes.size)
    }

    @Test
    fun mergeDuplicateNodes() {
        // 예전 규칙으로 갈라진 노드(액티비티 모름)가 정리 때 합쳐진다
        val g = StateGraph<String>(
            mutableListOf(StateGraph.Node("n1", S1), StateGraph.Node("n2", S3), StateGraph.Node("n3", S1.copy(activity = null))),
            mutableListOf(StateGraph.Edge("n1", "n2", "혜택", "혜택", 2, 100), StateGraph.Edge("n3", "n2", "혜택", "혜택", 1, 200)),
        )
        g.prune(300)
        assertEquals(listOf("n1", "n2"), g.nodes.map { it.id })
        assertEquals(1, g.edges.size)
        assertEquals(3, g.edges[0].count)
        assertEquals(200L, g.edges[0].last)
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
}
