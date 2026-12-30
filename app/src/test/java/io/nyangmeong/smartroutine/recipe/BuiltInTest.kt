package io.nyangmeong.smartroutine.recipe

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** 앱에 들어가는 내장 레시피(src/main/assets/recipes): 모두 v3이고, 검사 경고 없이 끝까지 길이 있다 */
class BuiltInTest {
    private fun load(name: String): Machine {
        val text = File("src/main/assets/recipes/$name.json").readText()
        val m = MachineJson.parse(text, name)
        assertEquals(name, m.id)
        // 앱이 저장해도 같은 내용 (다시 읽어 다시 쓰면 같음)
        val w = MachineJson.write(m)
        assertEquals(w, MachineJson.write(MachineJson.parse(w, "다시")))
        return m
    }

    @Test fun `내장 레시피는 모두 v3, 경고 없음, 끝까지 길이 있음`() {
        val names = File("src/main/assets/recipes").listFiles()!!.filter { it.extension == "json" }.map { it.nameWithoutExtension }
        assertEquals(setOf("galaxy_store_attendance", "settings_test"), names.toSet())
        for (n in names) {
            val m = load(n)
            assertTrue("$n: ${MachineJson.check(m)}", MachineJson.check(m).isEmpty())
            val r = MachineEdit.route(m)
            assertTrue("$n: 끝까지 못 감 (${r.stuckAt})", r.reachesEnd)
        }
    }

    @Test fun `갤스 - 이정표, 갈래, 실제 덤프 화면 인식`() {
        val m = load("galaxy_store_attendance")
        val route = MachineEdit.route(m).lines.filter { !it.branch }.map { it.t.id }
        assertEquals(listOf("t1", "t3", "t4", "t7"), route)
        // 앱 실행·혜택 탭 바꾸기는 이동만, 출석체크 카드·출석체크하기는 이정표
        assertEquals(listOf(Effect.NONE, Effect.NONE, Effect.NEEDED, Effect.NEEDED), route.map { id -> m.effectOf(m.transitions.single { it.id == id }) })
        // S25 덤프(2026-12-23): 혜택 탭은 '스토어/혜택', 다른 탭은 '스토어'
        val rec = Recognizer(m)
        assertEquals("스토어/혜택", (rec.recognize(RecognizerTest.screen("galaxy_혜택")) as Recognizer.Result.Known).state.path)
        for (t in listOf("게임", "앱", "발견")) assertEquals(t, "스토어", (rec.recognize(RecognizerTest.screen("galaxy_$t")) as Recognizer.Result.Known).state.path)
    }

    @Test fun `갤스 월요일 - 참여하기, 약관동의는 전체 동의 뒤 응모 완료, 광고 페이지는 닫기`() {
        val m = load("galaxy_store_attendance")
        val p = Planner(m)
        // 출석 페이지에 들어왔다(이정표 1개 지남). 참여 버튼 글자는 주마다 다름
        fun first(cur: String) = (p.next(cur, 1) as Planner.Next.Run).t.id
        assertEquals("t5", first("출석 페이지/참여 전"))
        assertTrue(m.transitions.single { it.id == "t5" }.let { (it.action as Action.Tap).target.textContains == listOf("참여하기") })
        // 약관동의에서는 바로 응모하지 않고 전체 동의부터 (동의함은 진행 상태라 화면으로는 안 알아봄)
        assertEquals("t6", first("약관동의"))
        assertTrue(m.state("약관동의/동의함")!!.isProgress)
        assertEquals("t8", first("약관동의/동의함"))
        // 실행 직후 뜨는 광고 페이지는 닫고 스토어로
        assertEquals("t9", (p.next("광고 페이지", 0) as Planner.Next.Run).t.id)
    }

    @Test fun `설정 시험 - 진행 상태로 이어지고 끝 상태는 글자로`() {
        val m = load("settings_test")
        assertTrue(m.state("설정")!!.isProgress)
        assertEquals(FinalKind.SUCCESS, m.state("휴대전화 정보")!!.final)
        assertEquals(listOf(Then.Wait(1000), Then.Screenshot), m.transitions.single { it.id == "t2" }.then)
    }
}
