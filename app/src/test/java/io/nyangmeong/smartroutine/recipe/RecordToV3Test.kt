package io.nyangmeong.smartroutine.recipe

import io.nyangmeong.smartroutine.recipe.RecognizerTest.Companion.screen
import io.nyangmeong.smartroutine.recipe.RecognizerTest.Companion.view
import io.nyangmeong.smartroutine.recipe.RecordToV3.Act
import io.nyangmeong.smartroutine.recipe.RecordToV3.Screen
import io.nyangmeong.smartroutine.recipe.RecordToV3.Step
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 녹화 → v3 (명세 10장) */
class RecordToV3Test {
    private fun tap(label: String) = Act.Tap(Selector(textAny = listOf(label)), false, null)
    private fun s(name: String) = Screen(screen(name), name)

    /** 갤스: 실행 → (발견) 혜택 → (혜택) 출석체크 → (출석 페이지) 출석체크하기, 끝에 완료 문구 */
    private val page = Screen(view("출석체크하기", "이벤트 안내", pkg = Examples.STORE, activity = "x.WebActivity", heading = "출석체크"), "갤럭시 스토어: 출석체크")
    private val galaxy = RecordToV3.build(
        "rec_g", "녹화 갤스", "목표",
        listOf(
            Step(Act.Launch(Examples.STORE, true), null),
            Step(tap("혜택"), s("galaxy_발견")),
            Step(tap("출석체크"), s("galaxy_혜택")),
            Step(tap("출석체크하기"), page),
        ),
        end = page, verify = "출석 체크가 완료되었습니다",
    ).machine

    @Test fun `갤스 녹화 - 탭은 액티비티 부모의 자식, 전이는 순서대로, 탭 바꾸기는 이동만`() {
        val m = galaxy
        assertEquals(Examples.STORE, m.app)
        val parent = m.states.first { it.conds.activity?.endsWith("SamsungAppsMainActivity") == true }
        assertEquals(2, parent.children.size)
        assertNull("자식이 있는 상태는 sig 없음", parent.sig)
        assertTrue(parent.children.all { it.sig != null && it.sig!!.n == 1 })
        assertEquals(listOf(1, 2, 3, 4), m.transitions.map { it.route })
        assertTrue(m.transitions.all { it.by == By.RECORD })
        assertEquals(listOf(Machine.START), m.transitions[0].from)
        assertEquals(m.transitions[1].from, m.transitions[0].to)
        assertEquals(Effect.NONE, m.effectOf(m.transitions[1])) // '혜택' = 도착 상태의 선택된 탭
        assertEquals(Effect.NEEDED, m.effectOf(m.transitions[2]))
        // 끝: 완료 문구가 보이는 끝 상태(recentMs)
        val fin = m.state(m.transitions[3].to!!.single())!!
        assertEquals(FinalKind.SUCCESS, fin.final)
        assertEquals(RecordToV3.VERIFY_RECENT_MS, fin.recentMs)
        assertEquals(listOf("t3", "t4"), Planner(m).milestones.map { it.id })
        assertTrue("끝 화면(출석 페이지)은 확인 글자가 있으면 따로 안 만듦", m.allStates.none { it.conds.activity == "x.WebActivity" && it.path != m.transitions[3].from.single().substringBefore('/') })
        assertEquals(emptyList<String>(), MachineJson.check(m))
        // 저장해도 그대로 읽힘
        val back = MachineJson.parse(MachineJson.write(m), "다시 읽기")
        assertEquals(m.allStates.map { it.path }.toSet(), back.allStates.map { it.path }.toSet())
        assertEquals(m.transitions.map { it.effect }, back.transitions.map { it.effect })
    }

    @Test fun `녹화한 상태는 녹화 화면으로 다시 알아본다`() {
        val r = Recognizer(galaxy)
        val t = galaxy.transitions
        for ((i, name) in listOf(1 to "galaxy_발견", 2 to "galaxy_혜택")) {
            val want = t[i].from.single()
            assertEquals(name, want, (r.recognize(screen(name), expected = t[i - 1].to!!, finals = false) as? Recognizer.Result.Known)?.state?.path)
        }
    }

    @Test fun `후보뿐인 sig는 예상 상태면 내용이 달라도 맞음, 예상 아니면 기준대로`() {
        val app = "p"
        val first = Screen(view("홈", "구독", "추천 영상 하나", "추천 영상 둘", "추천 영상 셋", selected = listOf("홈")), "앱 [홈]")
        val m = RecordToV3.build(
            "rec_y", "y", "g",
            listOf(Step(Act.Launch(app, true), null), Step(tap("구독"), first)),
            end = Screen(view("홈", "구독", "채널", selected = listOf("구독")), "앱 [구독]"), verify = null,
        ).machine
        val home = m.transitions[1].from.single()
        val today = view("홈", "구독", "다른 영상 하나", "다른 영상 둘", "다른 영상 셋", "다른 영상 넷", selected = listOf("홈"))
        val r = Recognizer(m)
        assertEquals(home, (r.recognize(today, expected = listOf(home), finals = false) as? Recognizer.Result.Known)?.state?.path)
        // 예상하지 않았으면 '홈'은 기준(0.5) 아래라 빠지고 부모(액티비티)까지만
        assertEquals(home.substringBefore('/'), (r.recognize(today, expected = emptyList(), finals = false) as? Recognizer.Result.Known)?.state?.path)
    }

    @Test fun `팝업은 액티비티 부모의 자식(첫 버튼 글자), 메뉴 열기는 이동만, 지나온 화면으로 끝나면 조건 없는 끝`() {
        val list = Screen(view("재생목록", "작업 메뉴", selected = listOf("내 페이지")), "YouTube [내 페이지]")
        val menu = Screen(view("셔플", "삭제", popup = true), "팝업 창")
        val m = RecordToV3.build(
            "rec_p", "p", "g",
            listOf(Step(Act.Launch("p", true), null), Step(tap("작업 메뉴"), list), Step(tap("셔플"), menu)),
            end = list, verify = null,
        ).machine
        val popup = m.state(m.transitions[2].from.single())!!
        assertEquals(true, popup.conds.popup)
        assertEquals(listOf(Selector(textAny = listOf("셔플"))), popup.conds.seen)
        assertEquals(1, popup.path.count { it == '/' })
        assertEquals(Effect.NONE, m.effectOf(m.transitions[1]))
        val last = m.transitions[2]
        val fin = m.state(last.to!!.single())!!
        assertEquals(FinalKind.SUCCESS, fin.final)
        assertTrue(fin.conds.isEmpty())
        assertTrue(last.assume)
    }

    @Test fun `처음 보는 화면에서 끝나면 그 화면이 끝 상태, 뒤로는 back 전이, 화면 모르면 앞 도착에서 출발`() {
        val a = Screen(view("설정 하나", heading = "설정"), "설정: 설정")
        val b = Screen(view("휴대전화 정보", heading = "휴대전화 정보"), "설정: 휴대전화 정보")
        val c = Screen(view("소프트웨어 정보", heading = "소프트웨어 정보"), "설정: 소프트웨어 정보")
        val m = RecordToV3.build(
            "rec_s", "s", "g",
            listOf(
                Step(Act.Launch("p", true), null),
                Step(tap("휴대전화 정보"), a),
                Step(Act.Back, b),
                Step(tap("휴대전화 정보"), null), // 너무 빨리 누름
                Step(tap("소프트웨어 정보"), b),
            ),
            end = c, verify = null,
        ).machine
        val t = m.transitions
        assertEquals(Action.Back, t[2].action)
        assertEquals(t[2].to, t[3].from)
        val fin = m.state(t.last().to!!.single())!!
        assertEquals(FinalKind.SUCCESS, fin.final)
        assertEquals("소프트웨어 정보", fin.conds.heading)
        assertNull("끝 상태는 sig 없음", fin.sig)
        assertTrue(t.last().assume)
        assertNotNull(m.state(t[1].from.single())!!.sig)
        assertEquals(emptyList<String>(), MachineJson.check(MachineJson.parse(MachineJson.write(m), "다시")))
    }
}
