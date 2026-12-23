package io.nyangmeong.smartroutine.recipe

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** 레시피(상태 머신) 읽기·쓰기·검사 (docs/RECIPE_SPEC.md) */
class MachineTest {
    private val store = Examples.STORE


    @Test fun `v3 읽기 - 상태 트리, 액티비티 줄임, 글자 줄임, id 붙이기`() {
        val m = MachineJson.parse(Examples.galaxyV3, "test")
        // JVM의 org.json은 키 순서를 지키지 않는다(안드로이드는 지킴): 순서는 보지 않음
        assertEquals(setOf("스토어", "출석 페이지", "완료"), m.states.map { it.name }.toSet())
        val ups = m.state("스토어/업데이트 안내")!!
        assertEquals(true, ups.conds.popup)
        assertEquals("$store.SamsungAppsMainActivity", m.state("스토어")!!.conds.activity)
        assertEquals(Selector(textAny = listOf("이벤트 참여하기")), m.state("출석 페이지/참여 전")!!.conds.seen.single())
        assertEquals(FinalKind.ALREADY, m.state("출석 페이지/이미 함")!!.final)
        assertEquals("t2", m.transitions[1].id) // 없던 id
        assertEquals(listOf(Machine.START), m.transitions[1].to)
        assertEquals(Then.WaitAppUpdated(store, 300000), m.transitions[1].then.single())
        assertEquals(listOf("출석 페이지/동의", "출석 페이지/출석 전"), m.transitions[4].to)
        assertEquals(3 to 3, m.state("완료")!!.sig!!.f["id:webview"])
        assertTrue(MachineJson.check(m).toString(), MachineJson.check(m).isEmpty())
    }

    @Test fun `v3 쓰기 - 다시 읽으면 같고 두 번 써도 같음`() {
        val m = MachineJson.parse(Examples.galaxyV3, "test")
        val text = MachineJson.write(m)
        assertTrue(text, text.contains("\".SamsungAppsMainActivity\""))
        assertTrue(text, text.contains("\"tap\": \"혜택\""))
        val again = MachineJson.parse(text, "again")
        assertEquals(m.copy(extra = emptyMap()), again.copy(extra = emptyMap()))
        assertEquals(text, MachineJson.write(again))
    }

    @Test fun `v3 형식 오류는 한 번에 모아서`() {
        val bad = """
            { "format": 3, "id": "b", "states": { "a/b": {}, "x": { "recentMs": 5 } },
              "transitions": [ { "from": "x" }, { "from": "x", "tap": "a", "back": true }, { "from": "없음", "tap": "a", "to": "x" } ] }
        """.trimIndent()
        try {
            MachineJson.parse(bad, "bad")
            fail("오류가 나야 함")
        } catch (e: RecipeFormatException) {
            val msg = e.message!!
            for (part in listOf("'/'", "recentMs", "동작이 정확히 하나", "from '없음'", "끝 상태")) assertTrue("$part 없음: $msg", msg.contains(part))
        }
    }

    @Test fun `틀린 sig는 버리고 경고, 길 없음과 구분 못 하는 형제도 경고`() {
        val text = """
            { "format": 3, "id": "w", "app": "p",
              "states": { "A": { "activity": ".A", "sig": { "f": { "x:1": [1, 1] } } }, "B": { "activity": ".B" }, "C": { "activity": ".B" },
                "끝": { "final": "success", "seen": ["완료"] } },
              "transitions": [ { "from": "@start", "launch": "p", "to": "A" }, { "from": "A", "tap": "가", "to": "B" } ] }
        """.trimIndent()
        val m = MachineJson.parse(text, "w")
        assertNull(m.state("A")!!.sig)
        val w = MachineJson.check(m).joinToString("\n")
        assertTrue(w, w.contains("sig"))
        assertTrue(w, w.contains("끝 상태로 가는 길이 없음"))
        assertTrue(w, w.contains("형제 상태와 조건이 같아"))
    }

    @Test fun `예전 형식(v2)은 읽지 않고 알림`() {
        try {
            MachineJson.parse("""{ "id": "old", "steps": [ { "action": "back" } ] }""", "old")
            fail("오류가 나야 함")
        } catch (e: RecipeFormatException) {
            assertTrue(e.message!!, e.message!!.contains("v2"))
        }
    }
}
