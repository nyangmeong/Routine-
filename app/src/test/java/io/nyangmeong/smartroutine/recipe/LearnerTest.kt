package io.nyangmeong.smartroutine.recipe

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 배우기: 고리 지우기, 새 상태, 새 갈래, 이정표 글자 바뀜, 사용 기록, 특징 세기 */
class LearnerTest {
    private val app = "yt"
    private val act = "yt.Main"

    /** 재생목록 앱 모양 (이름은 지어낸 것) */
    private val m = MachineJson.parse(
        """{ "format": 3, "id": "L", "app": "$app",
            "states": { "Main": { "activity": ".Main", "states": {
                          "홈": { "selected": ["홈"] }, "내 페이지": { "selected": ["내 페이지"] }, "팝업": { "popup": true } } },
                        "완료": { "final": "success" } },
            "transitions": [
              { "id": "t1", "route": 1, "from": "@start", "launch": "$app", "to": "Main/홈" },
              { "id": "t2", "route": 2, "from": "Main/홈", "tap": "내 페이지", "to": "Main/내 페이지" },
              { "id": "t3", "route": 3, "from": "Main/내 페이지", "tap": "재생목록 하나", "to": "Main/내 페이지" },
              { "id": "t4", "route": 4, "from": "Main/팝업", "tap": "셔플", "to": "완료", "assume": true } ] }""",
        "L",
    )

    private fun v(vararg labels: String, selected: List<String> = listOf("내 페이지"), popup: Boolean = false, clickable: Boolean = true) =
        ScreenView(app, act, popup, null, selected, labels.mapIndexed { i, l -> ScreenView.Item(l, "", "", "TextView", clickable, i * 100) })

    private fun known(path: String, view: ScreenView = v("x")) = SeenScreen(path, view, path)
    private fun unknown(name: String, view: ScreenView) = SeenScreen(null, view, name)

    @Test fun `고리 지우기 - 다른 재생목록 들렀다 나온 길은 버리고, 새 화면은 상태로, 길은 AI 갈래로`() {
        val other = unknown("YouTube [내 페이지]", v("다른 목록 제목", "다른 영상 하나", "다른 영상 둘", clickable = false))
        val target = unknown("YouTube [내 페이지]", v("노래 모음 제목", "곡 하나", "곡 둘", "옵션 더보기"))
        val trace = listOf(
            TraceStep(known("Main/내 페이지"), "다른 목록", other),
            TraceStep(other, Learner.BACK, known("Main/내 페이지")),
            TraceStep(known("Main/내 페이지"), "노래 모음", target),
            TraceStep(target, "옵션 더보기", known("Main/팝업", v("셔플", popup = true, selected = emptyList()))),
        )
        val r = Learner.learnPath(m, trace, "L")
        val mm = r.machine
        val newState = mm.allStates.single { it.path !in m.allStates.map { s -> s.path } }
        assertEquals("Main/내 페이지/YouTube [내 페이지]", newState.path)
        // 구조로는 부모와 같아서 그 화면에서 누른 요소를 조건으로, 특징은 처음부터
        assertEquals(listOf(Selector(textAny = listOf("옵션 더보기"))), newState.conds.seen)
        assertNotNull(newState.sig)
        val added = mm.transitions.drop(m.transitions.size)
        assertEquals(2, added.size)
        assertTrue(added.none { (it.action as? Action.Tap)?.target?.textAny == listOf("다른 목록") })
        val card = added[0]
        assertEquals(listOf("Main/내 페이지"), card.from)
        assertEquals(listOf(newState.path), card.to)
        assertEquals(By.AI, card.by)
        assertEquals(Effect.UNKNOWN, card.effect)
        assertNull(card.route)
        // 메뉴 열기는 이동만
        assertEquals(Effect.NONE, added[1].effect)
        // 저장했다 다시 읽어도 같음
        val text = MachineJson.write(mm)
        assertEquals(text, MachineJson.write(MachineJson.parse(text, "again")))
    }

    @Test fun `상태로 인식돼도 그 상태에 없는 제목이 있으면 새 화면 (재생목록 화면 = 내 페이지 탭 그대로)`() {
        val list = ScreenView(app, act, false, "노래 모음", listOf("내 페이지"), listOf(ScreenView.Item("모두 재생", "", "", "Button", true, 0)))
        val r = Learner.learnPath(m, listOf(TraceStep(known("Main/내 페이지"), "노래 모음", SeenScreen("Main/내 페이지", list, "YouTube: 노래 모음"))), "L")
        val st = r.machine.state("Main/내 페이지/YouTube: 노래 모음")
        assertNotNull(r.changes.joinToString(), st)
        assertEquals("노래 모음", st!!.conds.heading)
        assertEquals(listOf(st.path), r.machine.transitions.last().to)
    }

    @Test fun `이정표 글자가 바뀌었으면 새 전이 대신 그 이정표에 글자를 더한다`() {
        val t3 = m.transitions.single { it.id == "t3" }
        val r = Learner.learnPath(m, listOf(TraceStep(known("Main/내 페이지"), "새 재생목록 이름", known("Main/내 페이지"))), "L", relabel = t3)
        // 출발 = 도착(같은 상태)이면 고리라서 배울 것 없음
        assertEquals(m, r.machine)
        val m2 = m.copy(transitions = m.transitions.map { if (it.id == "t2") it.copy(route = 2) else it })
        val t2 = m2.transitions.single { it.id == "t2" }
        val r2 = Learner.learnPath(m2, listOf(TraceStep(known("Main/홈"), "My Page", known("Main/내 페이지"))), "L", relabel = t2)
        assertEquals(m2.transitions.size, r2.machine.transitions.size)
        assertEquals(listOf("My Page", "내 페이지"), (r2.machine.transitions.single { it.id == "t2" }.action as Action.Tap).target.textAny)
    }

    @Test fun `숫자가 든 글자는 다음에 못 찾으니 안 배우고, 넘겨서 찾은 것은 scrollToFind`() {
        val r = Learner.learnPath(m, listOf(TraceStep(known("Main/홈"), "동영상 552개", known("Main/내 페이지"))), "L")
        assertEquals(m.transitions, r.machine.transitions)
        assertTrue(r.changes.joinToString(), r.changes.any { "숫자" in it })
        val r2 = Learner.learnPath(
            m,
            listOf(
                TraceStep(known("Main/홈"), Learner.SCROLL, known("Main/홈")),
                TraceStep(known("Main/홈"), "보관함", known("Main/내 페이지")),
            ),
            "L",
        )
        val t = r2.machine.transitions.last()
        assertEquals(listOf("Main/홈"), t.from)
        assertTrue(t.scrollToFind)
    }

    @Test fun `구분할 게 하나도 없는 화면은 상태로 만들지 않고 그 화면을 지나는 길도 안 배운다`() {
        val blank = unknown("빈 화면", ScreenView(app, act, false, null, listOf("내 페이지"), emptyList()))
        val r = Learner.learnPath(
            m,
            listOf(TraceStep(known("Main/홈"), "내 페이지", blank), TraceStep(blank, Learner.BACK, known("Main/홈"))),
            "L",
        )
        assertEquals(m, r.machine)
        val r2 = Learner.learnPath(m, listOf(TraceStep(known("Main/내 페이지"), "빈 곳", blank)), "L")
        assertEquals(m, r2.machine)
        assertTrue(r2.changes.joinToString(), r2.changes.any { "구분할 수 없어" in it })
    }

    @Test fun `사용 기록과 특징 세기`() {
        val m2 = Learner.stats(m, mapOf("t2" to 3), mapOf("t2" to 1), "2026-12-23")
        assertEquals(TStats(uses = 2, fails = 1, last = "2026-12-23"), m2.transitions.single { it.id == "t2" }.stats)
        assertNull(m2.transitions.single { it.id == "t3" }.stats)
        val withSig = m.copy(states = m.states.map { s -> s.copy(children = s.children.map { if (it.name == "홈") it.copy(sig = Sig.first(listOf("t:a", "t:b"))) else it }) })
        val m3 = Learner.sigs(withSig, mapOf("Main/홈" to listOf(listOf("t:a"), listOf("t:a")), "Main/내 페이지" to listOf(listOf("t:z"))))
        assertEquals(Sig(3, mapOf("t:a" to (3 to 3), "t:b" to (1 to 3))).f["t:a"], m3.state("Main/홈")!!.sig!!.f["t:a"])
        assertNull(m3.state("Main/홈")!!.sig!!.f["t:b"]) // 1/3 → 버림
        assertNull(m3.state("Main/내 페이지")!!.sig) // 사람이 쓴 상태에는 특징을 만들지 않음
    }

    @Test fun `같은 상태로 인식된 화면을 가린 광고를 AI가 닫으면 가린 화면을 자식 상태로, 닫기를 전이로 배운다 (갤스 광고)`() {
        val g = MachineJson.parse(Examples.galaxyV3, "g")
        val store = Examples.STORE
        val actv = "$store.SamsungAppsMainActivity"
        fun item(l: String, id: String = "", c: Boolean = true, top: Int = 0) = ScreenView.Item(l, "", id, "TextView", c, top)
        // 광고만 읽히는 화면 (하단 탭이 트리에서 빠짐)
        val ad = ScreenView(store, actv, false, null, emptyList(), listOf(
            item("EXCLUSIVE, 이벤트 배너", "$store:id/webview_window", top = 1553),
            item("오늘 다시 보지 않기", "$store:id/do_not_show_again_area_text", false, 2126),
            item("닫기", "$store:id/dismiss_text", false, 2126),
        ))
        val main = ScreenView(store, actv, false, null, listOf("게임"), listOf(
            item("게임", top = 2138), item("앱", top = 2138), item("혜택", top = 2138), item("검색", top = 100), item("인기 게임", top = 600),
        ))
        val ben = ScreenView(store, actv, false, null, listOf("혜택"), listOf(item("출석체크", top = 589), item("혜택", top = 2138)))
        // 둘 다 '스토어'로 인식된 채 AI가 '닫기' → '혜택'
        val trace = listOf(
            TraceStep(SeenScreen("스토어", ad, "SamsungAppsMain"), "닫기", SeenScreen("스토어", main, "스토어 [게임]")),
            TraceStep(SeenScreen("스토어", main, "스토어 [게임]"), "혜택", SeenScreen("스토어/혜택", ben, "스토어 [혜택]")),
        )
        val r = Learner.learnPath(g, trace, "g")
        val kid = r.machine.state("스토어")!!.children.single { it.conds.seen == listOf(Selector(textAny = listOf("닫기"))) }
        val t = r.machine.transitions.single { it.by == By.AI }
        assertEquals(listOf(kid.path), t.from)
        assertEquals(listOf("스토어"), t.to)
        assertEquals(Action.Tap(Selector(textAny = listOf("닫기"))), t.action)
        // 다음 실행: 광고 화면은 그 자식으로 인식되고, 보통 스토어 화면은 그대로 '스토어'
        assertEquals(kid.path, (Recognizer(r.machine, "g").recognize(ad, listOf("스토어")) as Recognizer.Result.Known).state.path)
        assertEquals("스토어", (Recognizer(r.machine, "g").recognize(main, listOf("스토어")) as Recognizer.Result.Known).state.path)
    }

    @Test fun `모르는 화면(진행 상태) 배우기 - 구조 조건과 처음 특징, 조건 없는 끝은 특징만`() {
        val base = MachineEdit.skeleton("n", "새", app, "앱", "시작")
        val (m1, _) = MachineEdit.insertBefore(base, "t2", Action.Tap(Selector(textAny = listOf("메뉴"))))
        val view = ScreenView(app, act, false, "설정", listOf("홈"), listOf(ScreenView.Item("시작", "", "", "Button", true, 0)))
        val m2 = Learner.learnProgress(m1, "새 화면", view, "n")
        val s = m2.state("새 화면")!!
        assertEquals(act, s.conds.activity)
        assertEquals("설정", s.conds.heading)
        assertEquals(listOf("홈"), s.conds.selected)
        assertNull("앱은 레시피 앱과 같으면 안 적음", s.conds.app)
        assertNotNull(s.sig)
        assertTrue(!s.isProgress)
        // 이미 조건이 있으면 그대로
        assertEquals(m2, Learner.learnProgress(m2, "새 화면", v("다른 것"), "n"))
        // 조건 없는 끝 상태: 조건은 그대로 비우고 끝 화면 특징만
        val m3 = Learner.learnProgress(m2, "완료", view, "n")
        val end = m3.state("완료")!!
        assertTrue(end.conds.isEmpty())
        assertNotNull(end.sig)
        assertTrue(end.isBareFinal)
        // 파일로 쓰고 다시 읽힘
        MachineJson.parse(MachineJson.write(m3), "n")
        // 부모와 구조가 같은 자식 진행 상태(같은 화면 안의 중간 단계)는 배우지 않음: 배우면 앞 단계를 건너뜀
        val withChild = m2.copy(states = m2.states.map { if (it.path == "새 화면") it.copy(children = listOf(MState("눌러 둠", "새 화면/눌러 둠", StateConds()))) else it })
        assertEquals(withChild, Learner.learnProgress(withChild, "새 화면/눌러 둠", view, "n"))
    }
}
