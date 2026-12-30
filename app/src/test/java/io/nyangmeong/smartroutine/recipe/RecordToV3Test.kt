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

/** 녹화 → v3 */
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

    @Test fun `탭으로 갈리는 상태는 내용이 달라도 맞음 (글자 특징은 안 봄)`() {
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
        // 탭('홈')만으로 형제와 갈리므로 예상하지 않았어도 '홈' (추천 목록은 매일 바뀐다, 2026-12-30 스토어 게임 탭)
        assertEquals(home, (r.recognize(today, expected = emptyList(), finals = false) as? Recognizer.Result.Known)?.state?.path)
    }

    @Test fun `탭 안에서 더 들어간 화면은 탭이 같아도 구조(id)가 달라 탭 상태로 안 봄`() {
        val app = "p"
        fun v(ids: List<String>, vararg labels: String) = ScreenView(
            app, "p.Main", false, null, listOf("홈"),
            ids.mapIndexed { i, id -> ScreenView.Item("", "", "p:id/$id", "FrameLayout", false, i * 10) } +
                labels.mapIndexed { i, l -> ScreenView.Item(l, "", "", "Button", true, 500 + i * 100) },
        )
        val first = Screen(v(listOf("feed_list", "chip_bar", "feed_item"), "구독", "추천 하나"), "앱 [홈]")
        val m = RecordToV3.build(
            "rec_z", "z", "g",
            listOf(Step(Act.Launch(app, true), null), Step(tap("구독"), first)),
            end = Screen(view("홈", "구독", "채널", selected = listOf("구독")), "앱 [구독]"), verify = null,
        ).machine
        val home = m.transitions[1].from.single()
        val r = Recognizer(m)
        assertEquals(home, (r.recognize(v(listOf("feed_list", "chip_bar", "feed_item"), "구독", "다른 추천"), finals = false) as? Recognizer.Result.Known)?.state?.path)
        val deeper = v(listOf("channel_header", "video_grid", "subscribe_button"), "구독", "채널 영상")
        assertEquals(home.substringBefore('/'), (r.recognize(deeper, finals = false) as? Recognizer.Result.Known)?.state?.path)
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
    /** HoYoLAB 비슷한 홈: 액티비티·탭은 같고, 머리의 게임 이름(한 번만 나오는 id)과 하위 탭·글 목록이 게임마다 다름 */
    private fun home(game: String, vararg rest: String, clickable: List<String> = emptyList()): Screen {
        val items = mutableListOf(ScreenView.Item(game, "", "p:id/gameTopName", "TextView", false, 0))
        repeat(3) { items += ScreenView.Item("", "", "p:id/gameIcon", "ImageView", false, 100) }
        items += ScreenView.Item("출석체크", "", "p:id/sign", "Button", true, 200)
        clickable.forEachIndexed { i, t -> items += ScreenView.Item(t, "", "p:id/title", "TextView", true, 300 + i) }
        rest.forEachIndexed { i, t -> items += ScreenView.Item(t, "", "", "TextView", false, 400 + i * 10) }
        items += listOf("홈", "글쓰기", "내 정보").map { ScreenView.Item(it, "", "", "TextView", true, 2000) }
        return Screen(ScreenView("p", "p.Home", false, null, emptyList(), items), "앱")
    }

    private val web = Screen(view("출석하기", "이벤트 안내", activity = "p.Web"), "앱 웹")
    private val icon2 = Act.Tap(Selector(resourceId = "p:id/gameIcon"), false, null, tryEach = true)

    private fun hoyo() = RecordToV3.build(
        "rec_h", "h", "g",
        listOf(
            Step(Act.Launch("p", true), null),
            Step(tap("출석체크"), home("게임 가", "가 소식", "가 공지", clickable = listOf("공식", "캐릭터"))),
            Step(tap("출석하기"), web),
            Step(Act.Back, web),
            Step(icon2, home("게임 가", "가 소식", "가 공지", clickable = listOf("공식", "캐릭터"))),
            Step(tap("출석체크"), home("게임 나", "나 소식", "나 이벤트", clickable = listOf("공식", "열차"))),
            Step(tap("출석하기"), web),
        ),
        end = web, verify = "출석 완료",
    )

    @Test fun `구조가 같아도 누르기로 내용(한 번만 나오는 id의 글자)이 바뀌면 내용 자식으로 나눈다`() {
        val res = hoyo()
        val m = res.machine
        val parent = m.states.first { it.conds.activity == "p.Home" }
        assertEquals(listOf("게임 가", "게임 나"), parent.children.map { it.name })
        assertNull(parent.sig)
        val a = parent.children[0]
        val b = parent.children[1]
        assertEquals(listOf(Selector(resourceId = "p:id/gameTopName", textAny = listOf("게임 나"))), b.conds.seen)
        assertTrue("처음 본 화면의 특징 전부가 후보", b.sig!!.f.size >= 6)
        val t = m.transitions
        assertEquals(listOf(a.path), t[1].from)
        assertEquals(listOf(a.path), t[3].to) // 웹에서 뒤로: 글자가 같은 묶음
        assertEquals("차례로 누르기는 어느 내용에서든: 구조 상태에서 출발", listOf(parent.path), t[4].from)
        assertEquals("앱을 켜면 어느 내용일지 모름", listOf(parent.path), t[0].to)
        assertEquals(listOf(b.path), t[4].to)
        assertEquals(listOf(b.path), t[5].from)
        assertEquals(Effect.NEEDED, m.effectOf(t[4]))
        assertTrue("글자 없는 아이콘은 도착할 때까지 차례로", t[4].tryEach)
        assertTrue(MachineJson.parse(MachineJson.write(m), "다시").transitions[4].tryEach)
        assertTrue(res.notes.any { "나눔" in it })
        assertEquals(emptyList<String>(), MachineJson.check(MachineJson.parse(MachineJson.write(m), "다시")))
    }

    @Test fun `내용 자식은 게임 이름 글자로 알아본다 - 글 목록이 바뀌고 예상과 달라도`() {
        val m = hoyo().machine
        val r = Recognizer(m)
        val todayB = home("게임 나", "오늘 글 하나", "오늘 글 둘", clickable = listOf("공식", "열차")).view
        val todayA = home("게임 가", "새 글", clickable = listOf("공식", "캐릭터")).view
        assertEquals("앱/게임 나", (r.recognize(todayB, expected = emptyList(), finals = false) as? Recognizer.Result.Known)?.state?.path)
        assertEquals("앱/게임 나", (r.recognize(todayB, expected = listOf("앱/게임 가"), finals = false) as? Recognizer.Result.Known)?.state?.path)
        assertEquals("앱/게임 가", (r.recognize(todayA, expected = listOf("앱/게임 나"), finals = false) as? Recognizer.Result.Known)?.state?.path)
    }

    @Test fun `나누는 글자는 가장 자주 바뀐 글자 id - 홈 탭에서 넘어올 때 바뀐 글 제목·좋아요 수(숫자뿐)는 아님`() {
        fun withPost(sc: Screen, title: String, likes: String) = Screen(
            sc.view.copy(items = sc.view.items + listOf(
                ScreenView.Item(title, "", "p:id/postTitle", "TextView", false, 1500),
                ScreenView.Item(likes, "", "p:id/likeNum", "TextView", false, 1600),
            )), sc.name,
        )
        val homeTab = withPost(Screen(view("추천 글", "홈", "글쓰기", "내 정보"), "앱"), "홈 글", "2,708")
        val gameTab = Act.Tap(Selector(resourceId = "p:id/tab", index = 1), false, null, tryEach = true)
        val m = RecordToV3.build(
            "rec_k", "k", "g",
            listOf(
                Step(Act.Launch("p", true), null),
                Step(gameTab, homeTab.let { Screen(it.view.copy(activity = "p.Home"), it.name) }),
                Step(icon2, withPost(home("게임 가", "가 소식"), "가 글", "312")),
                Step(icon2, withPost(home("게임 나", "나 소식"), "나 글", "1,017")),
            ),
            end = withPost(home("게임 다", "다 소식"), "다 글", "55"), verify = null,
        ).machine
        val parent = m.states.first { it.conds.activity == "p.Home" }
        assertEquals(listOf("'gameTopName' 있는 화면", "내용 1"), parent.children.map { it.name })
        val group = parent.children[0]
        assertEquals(listOf(Selector(resourceId = "p:id/gameTopName")), group.conds.seen)
        assertEquals(listOf("게임 가", "게임 나", "게임 다"), group.children.map { it.name })
        assertTrue(group.children.all { it.conds.seen.single().resourceId == "p:id/gameTopName" })
        val t = m.transitions
        assertEquals("앱을 켜면 어느 탭일지 모름", listOf(parent.path), t[0].to)
        assertEquals("홈 탭에서 게임 탭: 어느 게임이 나올지 모름", listOf(group.path), t[1].to)
        assertEquals(listOf(parent.path), t[1].from)
        assertEquals("게임 바꾸기는 어느 게임에서든", listOf(group.path), t[2].from)
        assertEquals(listOf(group.children[1].path), t[2].to)
        assertEquals(FinalKind.SUCCESS, m.state(t.last().to!!.single())!!.final)
        // 기록에 없는 게임이면 중간 상태까지
        val other = withPost(home("게임 라", "라 소식"), "라 글", "1").view
        assertEquals(group.path, (Recognizer(m).recognize(other, finals = false) as? Recognizer.Result.Known)?.state?.path)
    }

    @Test fun `글자 id가 없으면 특징이 거의 다 바뀔 때만 나누고, 조금 바뀌면 그대로`() {
        val a = Screen(view("하나", "둘", "셋", "넷", "다섯"), "앱")
        val b = Screen(view("여섯", "일곱", "여덟", "아홉", "열"), "앱")
        val a2 = Screen(view("하나", "둘", "셋", "넷", "좋아요 취소"), "앱")
        fun build(vararg screens: Screen) = RecordToV3.build(
            "rec_j", "j", "g",
            listOf(Step(Act.Launch("p", true), null)) + screens.map { Step(tap("하나"), it) },
            end = null, verify = "끝",
        ).machine
        val split = build(a, b).states.first { it.conds.activity == "p.Main" }
        assertEquals(listOf("내용 1", "내용 2"), split.children.map { it.name })
        assertTrue(split.children.all { it.conds.seen.isEmpty() && it.sig != null })
        val same = build(a, a2).states.first { it.conds.activity == "p.Main" }
        assertTrue(same.children.isEmpty())
        assertEquals(2, same.sig!!.n)
    }
}
