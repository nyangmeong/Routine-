package io.nyangmeong.smartroutine.recipe

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** v3 편집 (명세 11장) */
class MachineEditTest {
    private val g = MachineJson.parse(Examples.galaxyV3, "test")

    @Test fun `경로 보기 - 갤스는 t1 t3 t4 t7, 업데이트 안내와 월요일 동의는 그 앞 갈래`() {
        val r = MachineEdit.route(g)
        assertTrue(r.reachesEnd)
        assertEquals(listOf("t1", "t3", "t4", "t7"), r.lines.filter { !it.branch }.map { it.t.id })
        assertEquals(listOf("t4", "t7"), r.lines.filter { it.milestone }.map { it.t.id })
        val ids = r.lines.map { it.t.id }
        assertEquals(g.transitions.size, ids.size)
        assertTrue("업데이트 갈래는 '혜택' 앞", ids.indexOf("t2") < ids.indexOf("t3"))
        assertTrue("동의 갈래는 '출석체크하기' 앞", ids.indexOf("t5") < ids.indexOf("t7") && ids.indexOf("t6") < ids.indexOf("t7"))
    }

    @Test fun `효과 바꾸기, 기본 경로 전이 지우면 번호 당김`() {
        val m = MachineEdit.setEffect(g, "t3", Effect.NEEDED)
        assertEquals(Effect.NEEDED, m.effectOf(m.transitions.first { it.id == "t3" }))
        assertEquals(listOf("t3", "t4", "t7"), Planner(m).milestones.map { it.id })
        val d = MachineEdit.deleteTransition(g, "t3")
        assertEquals(listOf(1, 2, 3), d.transitions.mapNotNull { it.route }.sorted())
        assertEquals(3, d.transitions.first { it.id == "t7" }.route)
    }

    @Test fun `이름 바꾸기는 자식 경로와 전이 from·to도`() {
        val m = MachineEdit.rename(g, "출석 페이지", "출석").getOrThrow()
        assertTrue(m.state("출석/동의") != null)
        assertNull(m.state("출석 페이지"))
        assertEquals(listOf("출석"), m.transitions.first { it.id == "t4" }.to)
        assertEquals(listOf("출석/동의", "출석/출석 전"), m.transitions.first { it.id == "t5" }.to)
        assertTrue(MachineEdit.rename(g, "출석 페이지", "스토어").isFailure)
        assertTrue(MachineEdit.rename(g, "완료", "a/b").isFailure)
        MachineJson.parse(MachineJson.write(m), "다시")
    }

    @Test fun `글자 특징을 조건으로, 다시 배우기, 특징 빼고 내보내기`() {
        val m = MachineEdit.toCondition(g, "완료", "t:확인")
        val s = m.state("완료")!!
        assertTrue(s.conds.seen.contains(Selector(textAny = listOf("확인"))))
        assertFalse("t:확인" in s.sig!!.f)
        val r = MachineEdit.relearn(m, "완료")
        assertEquals(0, r.state("완료")!!.sig!!.f.size)
        val back = MachineJson.parse(MachineJson.write(r), "다시")
        assertEquals(0, back.state("완료")!!.sig!!.n)
        // 빈 sig도 방문하면 센다
        // 조건으로 올린 글자는 다시 세지 않는다 (다음 방문에 후보로 되살아나던 문제)
        val counted = Learner.sigs(back, mapOf("완료" to listOf(listOf("t:확인", "t:닫기"))))
        assertEquals(1, counted.state("완료")!!.sig!!.n)
        assertEquals(setOf("t:닫기"), counted.state("완료")!!.sig!!.f.keys)
        assertFalse("t:확인" in Learner.sigs(m, mapOf("완료" to listOf(listOf("t:확인")))).state("완료")!!.sig!!.f)
        val ex = MachineEdit.withoutSig(Learner.stats(g, mapOf("t1" to 1), emptyMap(), "2026-12-23"))
        assertTrue(ex.allStates.all { it.sig == null } && ex.transitions.all { it.stats == null })
    }

    @Test fun `안 쓰는 갈래 - 30일 넘게 안 쓴 갈래만, 기본 경로·한 번도 안 쓴 갈래는 아님`() {
        val m = Learner.stats(
            Learner.stats(g, mapOf("t5" to 1, "t3" to 1), emptyMap(), "2026-10-01"),
            mapOf("t6" to 1), emptyMap(), "2026-12-20",
        )
        assertEquals(listOf("t5"), MachineEdit.unused(m, "2026-12-23").map { it.id })
    }

    @Test fun `앞에 단계 넣기 - 화면을 바꾸는 동작은 새 진행 상태로, 뒤 전이는 거기서 출발, 번호는 밀림`() {
        val base = MachineEdit.skeleton("n", "새", "p", "앱", "시작")
        assertTrue(MachineJson.check(base).toString(), MachineJson.check(base).isEmpty())
        assertTrue(MachineEdit.route(base).reachesEnd)
        val (m, id) = MachineEdit.insertBefore(base, "t2", Action.Tap(Selector(textAny = listOf("메뉴"))))
        assertEquals("t3", id)
        val n = m.transitions.first { it.id == "t3" }
        assertEquals(listOf("앱"), n.from)
        assertEquals(listOf("새 화면"), n.to)
        assertEquals(2, n.route)
        assertEquals(listOf("새 화면"), m.transitions.first { it.id == "t2" }.from)
        assertEquals(3, m.transitions.first { it.id == "t2" }.route)
        assertTrue(m.state("새 화면")!!.isProgress)
        assertEquals(listOf("t1", "t3", "t2"), MachineEdit.route(m).lines.filter { !it.branch }.map { it.t.id })
        assertEquals(listOf("t3", "t2"), Planner(m).milestones.map { it.id })
        // 파일로 쓰고 다시 읽혀야 한다
        val back = MachineJson.parse(MachineJson.write(m), "n")
        assertEquals(m.transitions.map { it.id to it.route }, back.transitions.map { it.id to it.route })
        // 같은 화면에 머무는 동작(글자 넣기)은 새 상태 없이, 두 번째 새 화면은 이름이 겹치지 않게
        val (m2, id2) = MachineEdit.insertBefore(m, "t2", Action.Input("abc", null, true))
        val inp = m2.transitions.first { it.id == id2 }
        assertEquals(listOf("새 화면"), inp.from)
        assertEquals(listOf("새 화면"), inp.to)
        assertEquals(m.allStates.size, m2.allStates.size)
        val (m3, _) = MachineEdit.insertBefore(m2, "t2", Action.Back)
        assertNotNull(m3.state("새 화면 2"))
    }

    @Test fun `앱 실행 앞에는 못 넣음`() {
        val base = MachineEdit.skeleton("n", "새", "p", "앱", "시작")
        assertTrue(runCatching { MachineEdit.insertBefore(base, "t1", Action.Back) }.isFailure)
    }
}
