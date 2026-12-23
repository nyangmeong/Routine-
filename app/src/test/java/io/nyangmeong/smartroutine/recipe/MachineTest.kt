package io.nyangmeong.smartroutine.recipe

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File

/** v3 레시피(상태 머신) 읽기·쓰기·검사와 v2 → v3 변환 (docs/RECIPE_SPEC.md) */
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
        // 저장 경로(RecipeJson.write)도 v3는 그대로 쓴다
        assertEquals(text, RecipeJson.write(JSONObject(text)))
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

    @Test fun `v2 레시피를 v3로 읽으려 하면 아직 실행 못 한다고 알림`() {
        try {
            RecipeParser.parse(Examples.galaxyV3, "v3")
            fail("오류가 나야 함")
        } catch (e: RecipeFormatException) {
            assertTrue(e.message!!.contains("v3"))
        }
    }

    // ── v2 → v3 (예전 내장 레시피 원본: src/test/resources/v2) ──

    private fun asset(name: String) = JSONObject(File("src/test/resources/v2/$name").readText())

    private fun roundTrip(m: Machine) {
        val text = MachineJson.write(m)
        assertEquals(text, MachineJson.write(MachineJson.parse(text, "변환 결과")))
    }

    @Test fun `내장 갤스 레시피 변환 - 기본 경로, 조건 블록은 갈래, 끝 상태`() {
        val r = V2ToV3.convert(asset("galaxy_store_attendance.json"))
        val m = r.machine
        roundTrip(m)
        assertTrue(MachineJson.check(m).toString(), MachineJson.check(m).none { it.contains("길이 없음") })
        val route = m.transitions.filter { it.route != null }.sortedBy { it.route }
        assertEquals(4, route.size)
        assertEquals(Action.Launch(store), route[0].action)
        assertEquals(listOf(Machine.START), route[0].from)
        assertEquals(listOf("혜택", "출석체크", "출석체크하기"), route.drop(1).map { (it.action as Action.Tap).target.textAny.first() })
        // 화면 정보가 없는 손 레시피라 진행 상태로 이음
        assertTrue(route.drop(1).all { m.state(it.from.single())!!.isProgress })
        // 업데이트 블록: '업데이트' 보임 상태에서 누르고, 업데이트를 기다리고, 다시 앱 실행
        val upd = m.state("'업데이트' 보임")!!
        assertEquals(Selector(textAny = listOf("업데이트", "Update"), className = "Button"), upd.conds.seen.single())
        val updTap = m.transitions.single { it.from == listOf(upd.path) }
        assertNull(updTap.route)
        assertTrue(updTap.then.single() is Then.WaitAppUpdated)
        // 출석체크하기 뒤: 동의 화면이거나 바로 완료. 스크린샷은 그 전이 뒤에
        val att = route[3]
        assertEquals(listOf(Then.Screenshot), att.then)
        assertTrue(att.to!!.toString(), att.to!!.containsAll(listOf("'동의' 보임", "완료")))
        assertTrue(att.scrollToFind)
        val done = m.state("완료")!!
        assertEquals(FinalKind.SUCCESS, done.final)
        assertEquals(20000L, done.recentMs)
        // 동의 블록 안의 선택 단계도 조건 상태로
        assertTrue(m.state("'확인' 보임") != null && m.state("'출석체크하기' 보임") != null)
        // 효과: 앱 실행은 이동만, 손으로 쓴 누르기는 해야 함
        assertEquals(Effect.NONE, route[0].effect)
        assertTrue(route.drop(1).all { it.effect == Effect.NEEDED })
        assertTrue(r.notes.isEmpty())
    }

    @Test fun `내장 설정 시험 레시피 - 확인 뒤 단계는 빼고 알림`() {
        val r = V2ToV3.convert(asset("settings_test.json"))
        roundTrip(r.machine)
        assertEquals(2, r.notes.size) // 스크린샷, 홈
        assertEquals(FinalKind.SUCCESS, r.machine.state("완료")!!.final)
    }


    @Test fun `녹화 YouTube 변환 - 화면 트리, 팝업 자식, 효과 판정, AI 갈래`() {
        val m = V2ToV3.convert(JSONObject(Examples.ytV2)).machine
        roundTrip(m)
        val yt = m.states.first { it.name == "YouTube" }
        assertEquals(listOf("홈", "내 페이지", "노래 모음 [내 페이지]", "팝업"), yt.children.map { it.name })
        assertEquals(true, m.state("YouTube/팝업")!!.conds.popup)
        val route = m.transitions.filter { it.route != null }.sortedBy { it.route }
        fun t(label: String) = route.first { (it.action as? Action.Tap)?.target?.let { s -> label in s.textAny || label in s.textContains } == true }
        assertEquals(listOf("YouTube/홈"), t("내 페이지").from)
        assertEquals(listOf("YouTube/내 페이지"), t("내 페이지").to)
        assertEquals(Effect.NONE, t("내 페이지").effect) // 탭 바꾸기
        assertEquals(Effect.NEEDED, t("노래 모음").effect) // 카드
        assertEquals(Effect.NONE, t("옵션 더보기").effect) // 메뉴 열기
        assertEquals(Effect.NEEDED, t("셔플").effect)
        assertTrue(route.all { it.by == By.RECORD })
        // AI 블록: '확인' 보임 상태에서 나가는 AI 갈래, 효과 모름
        val ai = m.transitions.single { it.from == listOf("YouTube/홈/'확인' 보임") }
        assertEquals(By.AI, ai.by)
        assertEquals(Effect.UNKNOWN, ai.effect)
        assertNull(ai.route)
        // 앱 실행 뒤에는 공지 팝업이거나 홈
        assertEquals(listOf("YouTube/홈/'확인' 보임", "YouTube/홈"), route[0].to)
        assertFalse(MachineJson.check(m).any { it.contains("길이 없음") })
    }
}
