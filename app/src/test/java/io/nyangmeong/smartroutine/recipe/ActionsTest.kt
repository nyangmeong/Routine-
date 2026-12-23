package io.nyangmeong.smartroutine.recipe

import io.nyangmeong.smartroutine.recipe.RecognizerTest.Companion.view
import io.nyangmeong.smartroutine.recipe.RecordToV3.Act
import io.nyangmeong.smartroutine.recipe.RecordToV3.Screen
import io.nyangmeong.smartroutine.recipe.RecordToV3.Step
import io.nyangmeong.smartroutine.screen.NearMatch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 새 동작(넘기기 방향·글자 넣기·길게 누르기·끌기), 같은 글자 버튼 고르기(near), 가끔 나오는 이정표 기록(skips),
 * 조건 없는 끝 상태의 화면 비교, AI의 옆으로 넘기기 배우기
 */
class ActionsTest {
    private val json = """{ "format": 3, "id": "a", "app": "p",
        "states": { "Main": { "activity": ".Main" }, "끝": { "final": "success", "seen": ["완료"] } },
        "transitions": [
          { "id": "t1", "route": 1, "from": "@start", "launch": "p", "to": "Main" },
          { "id": "t2", "route": 2, "from": "Main", "input": { "text": "날씨", "into": { "resourceId": "search" }, "enter": true }, "to": "Main" },
          { "id": "t3", "from": "Main", "input": "짧게", "to": "Main" },
          { "id": "t4", "from": "Main", "longPress": "사진", "to": "Main" },
          { "id": "t5", "from": "Main", "drag": { "from": "가", "to": "나" }, "to": "Main" },
          { "id": "t6", "from": "Main", "scroll": "next", "to": "Main" },
          { "id": "t7", "from": "Main", "scroll": { "dir": "prev", "in": "배너" }, "to": "Main" },
          { "id": "t8", "route": 3, "from": "Main", "tap": { "textAny": ["받기"], "near": "출석" }, "swipeToFind": true, "to": "끝",
            "stats": { "uses": 2, "skips": 1 } } ] }"""

    @Test fun `새 동작 읽기와 다시 쓰기`() {
        val m = MachineJson.parse(json, "t")
        assertEquals(Action.Input("날씨", Selector(resourceId = "search"), true), m.transitions[1].action)
        assertEquals(Action.Input("짧게"), m.transitions[2].action)
        assertEquals(Action.LongPress(Selector(textAny = listOf("사진"))), m.transitions[3].action)
        assertEquals(Action.Drag(Selector(textAny = listOf("가")), Selector(textAny = listOf("나"))), m.transitions[4].action)
        assertEquals(Action.Scroll(Action.Scroll.Dir.NEXT), m.transitions[5].action)
        assertEquals(Action.Scroll(Action.Scroll.Dir.PREV, Selector(textAny = listOf("배너"))), m.transitions[6].action)
        val t8 = m.transitions[7]
        assertEquals(Selector(textAny = listOf("받기"), near = Selector(textAny = listOf("출석"))), (t8.action as Action.Tap).target)
        assertTrue(t8.swipeToFind)
        assertEquals(1, t8.stats!!.skips)
        // 다시 쓰고 읽으면 같다
        val again = MachineJson.parse(MachineJson.write(m), "t")
        assertEquals(m.transitions, again.transitions)
    }

    @Test fun `글자 넣기·길게 누르기·끌기는 할 일, 넘기기는 이동`() {
        val m = MachineJson.parse(json, "t")
        assertEquals(Effect.NEEDED, m.effectOf(m.transitions[1]))
        assertEquals(Effect.NEEDED, m.effectOf(m.transitions[3]))
        assertEquals(Effect.NEEDED, m.effectOf(m.transitions[4]))
        assertEquals(Effect.NONE, m.effectOf(m.transitions[5]))
        // 글자 넣기가 기본 경로에 있으면 이정표
        assertTrue(Planner(m).milestones.any { it.id == "t2" })
    }

    @Test fun `near - 기준 글자와 같은 카드 안의 것만, 작은 카드부터`() {
        // 0 화면 ─ 1 카드A(2 '출석', 3 '받기') ─ 4 카드B(5 '퀴즈', 6 '받기')
        val parent = intArrayOf(-1, 0, 1, 1, 0, 4, 4)
        val p = { i: Int -> parent[i] }
        assertEquals(listOf(3), NearMatch.filter(listOf(3, 6), listOf(2), p))
        assertEquals(listOf(6), NearMatch.filter(listOf(3, 6), listOf(5), p))
        // 기준 글자가 화면에 없으면 아무것도 아님 (다른 카드의 것을 누르지 않게)
        assertEquals(emptyList<Int>(), NearMatch.filter(listOf(3, 6), emptyList(), p))
        // 기준 글자가 카드 밖(화면 전체가 공통 부모)이면 두 후보 다 같은 거리라 고를 수 없음
        assertEquals(emptyList<Int>(), NearMatch.filter(listOf(3, 6), listOf(0), p))
    }

    @Test fun `건너뛴 이정표는 사용 기록에 skips`() {
        val m = MachineJson.parse(json, "t")
        val m2 = Learner.stats(m, mapOf("t1" to 1), emptyMap(), "2026-12-23", listOf("t2"))
        assertEquals(1, m2.transitions[1].stats!!.skips)
        assertEquals(0, m2.transitions[1].stats!!.uses)
    }

    @Test fun `조건 없는 끝 상태는 녹화 끝 화면의 특징을 가져 화면 비교로 알아본다`() {
        val list = Screen(view("재생목록", "작업 메뉴", "구독", "보관함", "설정", selected = listOf("내 페이지")), "YouTube [내 페이지]")
        val menu = Screen(view("셔플", "삭제", popup = true), "팝업 창")
        val m = RecordToV3.build(
            "rec_p", "p", "g",
            listOf(
                Step(Act.Launch("p", true), null),
                Step(Act.Tap(Selector(textAny = listOf("작업 메뉴")), false, null), list),
                Step(Act.Tap(Selector(textAny = listOf("셔플")), false, null), menu),
            ),
            end = list, verify = null,
        ).machine
        val fin = m.state(m.transitions.last().to!!.single())!!
        assertTrue(fin.isBareFinal)
        assertNotNull(fin.sig)
        val r = Recognizer(m)
        // 이정표를 다 지난 뒤: 끝 화면과 같으면 끝
        assertEquals(fin.path, (r.recognize(list.view, finals = true) as? Recognizer.Result.Known)?.state?.path)
        // 전혀 다른 화면이면 끝이 아님
        val other = view("검색", "알림", "홈", "쇼츠", "만들기", selected = listOf("홈"))
        assertTrue((r.recognize(other, finals = true) as? Recognizer.Result.Known)?.state?.isBareFinal != true)
        // 화면 비교뿐이라 이정표 전(bareFinals = false)에는 보지 않는다
        assertTrue((r.recognize(list.view, finals = true, bareFinals = false) as? Recognizer.Result.Known)?.state?.isBareFinal != true)
        // 끝 상태의 특징이 지나온 화면과 같아도 그 화면의 인식을 흐리지 않는다
        assertEquals(m.transitions[1].from.single(), (r.recognize(list.view, finals = false) as? Recognizer.Result.Known)?.state?.path)
    }

    @Test fun `AI가 옆으로 넘겨 같은 화면에서 찾으면 다음 누르기에 swipeToFind, 다른 상태로 가면 넘기기 전이`() {
        val m = MachineJson.parse(
            """{ "format": 3, "id": "s", "app": "p",
                "states": { "Main": { "activity": ".Main", "states": { "추천": { "selected": ["추천"] }, "인기": { "selected": ["인기"] } } },
                            "상세": { "activity": ".Detail" }, "끝": { "final": "success", "seen": ["완료"] } },
                "transitions": [ { "id": "t1", "route": 1, "from": "@start", "launch": "p", "to": "Main/추천" } ] }""",
            "s",
        )
        fun v(tab: String) = view("게임 하나", "게임 둘", activity = "p.Main", selected = listOf(tab))
        fun k(path: String, vv: ScreenView) = SeenScreen(path, vv, path)
        val r = Learner.learnPath(
            m,
            listOf(
                TraceStep(k("Main/추천", v("추천")), Learner.SWIPE, k("Main/추천", v("추천"))),
                TraceStep(k("Main/추천", v("추천")), Learner.SWIPE, k("Main/인기", v("인기"))),
                TraceStep(k("Main/인기", v("인기")), "게임 셋", k("상세", view("받기", activity = "p.Detail"))),
            ),
            "s",
        )
        val ts = r.machine.transitions.drop(1)
        assertEquals(r.changes.joinToString(), 2, ts.size)
        assertEquals(Action.Scroll(Action.Scroll.Dir.NEXT), ts[0].action)
        assertEquals(listOf("Main/추천"), ts[0].from)
        assertEquals(listOf("Main/인기"), ts[0].to)
        assertEquals(Effect.NONE, r.machine.effectOf(ts[0]))
        assertTrue(ts[0].swipeToFind.not())
        assertEquals(Action.Tap(Selector(textAny = listOf("게임 셋"))), ts[1].action)
        // 같은 상태에서 넘긴 것은 그 상태의 다음 누르기(여기서는 넘기기 전이라 해당 없음)에만
        assertNull(r.machine.transitions.firstOrNull { it.swipeToFind && it.from == listOf("Main/인기") })
        val r2 = Learner.learnPath(
            m,
            listOf(
                TraceStep(k("Main/추천", v("추천")), Learner.SWIPE, k("Main/추천", v("추천"))),
                TraceStep(k("Main/추천", v("추천")), "게임 셋", k("상세", view("받기", activity = "p.Detail"))),
            ),
            "s",
        )
        assertTrue(r2.machine.transitions.last().swipeToFind)
    }
}
