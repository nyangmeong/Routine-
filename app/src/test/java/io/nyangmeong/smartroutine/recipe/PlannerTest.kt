package io.nyangmeong.smartroutine.recipe

import io.nyangmeong.smartroutine.recipe.Planner.Next
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 길 고르기 (명세 4.4): 이정표 순서, 이동만 하는 길 먼저, 실패한 전이 빼기, 팝업은 아래 화면을 가림 */
class PlannerTest {
    private fun run(n: Next): Pair<List<String>, Boolean> {
        assertTrue(n.toString(), n is Next.Run)
        n as Next.Run
        return n.path.map { it.id } to n.milestone
    }

    @Test fun `갤스 예 - 이정표는 출석체크와 출석체크하기, 탭 바꾸기와 앱 실행은 이동만`() {
        val p = Planner(MachineJson.parse(Examples.galaxyV3, "test"))
        assertEquals(listOf("t4", "t7"), p.milestones.map { it.id })
        assertEquals(listOf("t1", "t3") to false, run(p.next(Machine.START, 0)))
        assertEquals(listOf("t3") to false, run(p.next("스토어", 0)))
        assertEquals(listOf("t4") to true, run(p.next("스토어/혜택", 0)))
        // 평일: 출석 전이 바로 보임
        assertEquals(listOf("t7") to true, run(p.next("출석 페이지/출석 전", 1)))
        // 월요일: 참여 전 → '이벤트 참여하기'(효과 있는 갈래)밖에 길이 없어 그것
        assertEquals(listOf("t5") to false, run(p.next("출석 페이지/참여 전", 1)))
        assertEquals(listOf("t6") to false, run(p.next("출석 페이지/동의", 1)))
        // 이정표를 다 지나면 끝 상태가 목표. 여기서 더 갈 전이가 없으면 길 없음(→ AI)
        assertTrue(p.next("출석 페이지/출석 전", 2) is Next.NoPath)
        assertTrue(p.next("완료", 2) is Next.Finished)
    }

    @Test fun `팝업이 떠 있으면 아래 화면의 전이(탭 누르기)는 못 쓴다 - 업데이트 안내`() {
        val p = Planner(MachineJson.parse(Examples.galaxyV3, "test"))
        // 업데이트 누르기 → 처음부터(@start) → 실행 → 혜택 탭
        assertEquals(listOf("t2", "t1", "t3") to false, run(p.next("스토어/업데이트 안내", 0)))
    }

    @Test fun `가끔 뜨는 자식 화면의 이정표 - 들어오는 전이가 없으면 부모까지는 간다`() {
        val p = Planner(MachineJson.parse(
            """{ "format": 3, "id": "o", "app": "p",
                "states": { "A": { "seen": ["A"], "states": { "안내": { "seen": ["안내"] } } }, "B": { "seen": ["B"] }, "끝": { "final": "success", "seen": ["끝"] } },
                "transitions": [
                  { "id": "t1", "route": 1, "from": "@start", "launch": "p", "to": "A" },
                  { "id": "t2", "route": 2, "from": "A/안내", "tap": "확인", "to": "A", "effect": "needed" },
                  { "id": "t3", "route": 3, "from": "A", "tap": "다음", "to": "B" },
                  { "id": "t4", "route": 4, "from": "B", "tap": "실행", "to": "끝" }
                ] }""", "o"))
        assertEquals(listOf("t2", "t3", "t4"), p.milestones.map { it.id })
        // 시작에서: 안내로 가는 길은 없지만 부모 A까지는 간다 (예전엔 길 없음 → 앱도 안 켜고 AI)
        assertEquals(listOf("t1") to false, run(p.next(Machine.START, 0)))
        // 부모에 와서도 안내가 없으면 길 없음 → 실행기가 넘겨 찾기·건너뛰기
        assertTrue(p.next("A", 0) is Next.NoPath)
        assertEquals(listOf("t2") to true, run(p.next("A/안내", 0)))
    }

    @Test fun `이정표가 실패하면 길 없음`() {
        val p = Planner(MachineJson.parse(Examples.galaxyV3, "test"))
        assertTrue(p.next("출석 페이지/출석 전", 1, exclude = setOf("t7")) is Next.NoPath)
        assertTrue(p.next("스토어", 0, exclude = setOf("t4")) is Next.NoPath)
        assertTrue(p.next("스토어/혜택", 0, failedAt = setOf("t4" to "스토어/혜택")) is Next.NoPath)
    }

    private val graph = MachineJson.parse(
        """{ "format": 3, "id": "g", "app": "p",
            "states": { "A": { "seen": ["A"], "states": { "메뉴": { "popup": true } } }, "B": { "seen": ["B"] }, "D": { "seen": ["D"] }, "E": { "seen": ["E"] },
                        "끝": { "final": "success", "seen": ["끝"] } },
            "transitions": [
              { "id": "t1", "route": 1, "from": "@start", "launch": "p", "to": "A" },
              { "id": "t2", "route": 2, "from": "A", "tap": "카드", "to": "B" },
              { "id": "t3", "route": 3, "from": "B", "tap": "실행", "to": "끝" },
              { "id": "t4", "from": "A", "tap": "AI가 고른 것", "to": "B", "by": "ai" },
              { "id": "t5", "from": "D", "back": true, "to": "A" },
              { "id": "t6", "from": "D", "tap": "딴 버튼", "to": "B" },
              { "id": "t7", "from": "D", "tap": "AI가 찾은 것", "to": "B", "by": "ai" },
              { "id": "t9", "from": "E", "tap": "모르는 곳" },
              { "id": "t10", "from": "A/메뉴", "tap": "닫기", "to": "A" }
            ] }""",
        "graph",
    )

    @Test fun `효과 - 뒤로는 이동만, 사람이 쓴 갈래는 해야 함, AI는 모름, 팝업 닫기는 이동만`() {
        val p = Planner(graph)
        val e = graph.transitions.associate { it.id to p.effect(it) }
        assertEquals(Effect.NONE, e["t5"])
        assertEquals(Effect.NEEDED, e["t6"])
        assertEquals(Effect.UNKNOWN, e["t7"])
        assertEquals(Effect.NONE, e["t10"])
        assertEquals(listOf("t2", "t3"), p.milestones.map { it.id })
    }

    @Test fun `이동만 하는 길을 먼저, 효과 있는 갈래는 모르는 것보다 먼저, 실패한 전이는 빼고`() {
        val p = Planner(graph)
        // 목표 A(이정표 t2의 출발): 뒤로
        assertEquals(listOf("t5") to false, run(p.next("D", 0)))
        // 목표 B(이정표 t3의 출발): 이정표 t2는 지났으니 다시 쓰지 않음. 효과 모름(t7, t5→t4)보다 해야 함 갈래(t6)
        assertEquals(listOf("t6") to false, run(p.next("D", 1)))
        // t6이 실패하면 모르는 것 중 짧은 길
        assertEquals(listOf("t7") to false, run(p.next("D", 1, failedAt = setOf("t6" to "D"))))
        // 사용자가 t6을 이동만이라고 적으면 그 길
        val g2 = graph.copy(transitions = graph.transitions.map { if (it.id == "t6") it.copy(effect = Effect.NONE) else it })
        assertEquals(listOf("t6") to false, run(Planner(g2).next("D", 1)))
    }

    @Test fun `도착을 모르는 전이는 갈 길이 없을 때만, 팝업에서는 팝업 전이부터`() {
        val p = Planner(graph)
        assertEquals(listOf("t9") to false, run(p.next("E", 0)))
        assertEquals(listOf("t10") to false, run(p.next("A/메뉴", 0)))
        assertEquals(listOf("t2") to true, run(p.next("A", 0)))
    }

    @Test fun `녹화 YouTube - 공지 팝업 화면에서도 탭 누르기가 먼저, 실패하면 AI가 찾은 갈래`() {
        val m = MachineJson.parse(Examples.ytV3, "yt")
        val p = Planner(m)
        val tab = m.transitions.first { (it.action as? Action.Tap)?.target?.textAny == listOf("내 페이지") }.id
        val ai = m.transitions.first { it.by == By.AI }.id
        val notice = "YouTube/홈/'확인' 보임"
        assertEquals(listOf(tab) to false, run(p.next(notice, 0)))
        // 팝업에 가려 탭을 못 찾음 → 이 상태에서만 빼서 AI 갈래로 공지를 닫고, 닫은 뒤(홈)에서는 다시 탭
        assertEquals(listOf(ai, tab) to false, run(p.next(notice, 0, failedAt = setOf(tab to notice))))
        assertEquals(listOf(tab) to false, run(p.next("YouTube/홈", 0, failedAt = setOf(tab to notice))))
        // 반복 제한을 넘은 전이는 어디서든 안 씀
        assertTrue(p.next(notice, 0, exclude = setOf(tab)) is Next.NoPath)
    }
}
