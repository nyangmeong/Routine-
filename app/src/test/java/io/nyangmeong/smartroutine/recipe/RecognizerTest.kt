package io.nyangmeong.smartroutine.recipe

import io.nyangmeong.smartroutine.recipe.Recognizer.Result
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 상태 인식.
 * 화면 파일(src/test/resources/screens)은 2026-12-23 S25 덤프에서 만들었다: 누를 수 있는 짧은 이름만 그대로,
 * 나머지 글자는 가린 이름(같은 글자 = 같은 이름)이라 개인 내용이 없다 (QA.md V1·X)
 */
class RecognizerTest {
    companion object {
        private val LINE = Regex("""^\[(\d+)] (\S*)(?: text='(.*?)')?(?: desc='(.*?)')?(?: id='(.*?)')?( \(C\))?( \(S\))?( \(SEL\))? \[(-?\d+),(-?\d+)]\[(-?\d+),(-?\d+)]$""")

        fun screen(name: String): ScreenView {
            val head = HashMap<String, String>()
            val items = mutableListOf<ScreenView.Item>()
            for (ln in File("src/test/resources/screens/$name.txt").readLines()) {
                val m = LINE.matchEntire(ln)
                if (m == null) {
                    if ('=' in ln) head[ln.substringBefore('=')] = ln.substringAfter('=')
                    continue
                }
                val g = m.groupValues
                items += ScreenView.Item(g[3], g[4], g[5], g[2], g[6].isNotEmpty(), g[10].toInt())
            }
            return ScreenView(
                pkg = head["pkg"], activity = head["activity"], popup = head["popup"] == "true",
                heading = head["heading"]?.ifEmpty { null },
                selected = head["selected"].orEmpty().split('|').filter { it.isNotBlank() }.map(ScreenHint::normTab),
                items = items,
            )
        }

        fun view(
            vararg labels: String, pkg: String = "p", activity: String? = "p.Main", popup: Boolean = false,
            heading: String? = null, selected: List<String> = emptyList(),
        ) = ScreenView(pkg, activity, popup, heading, selected, labels.mapIndexed { i, l -> ScreenView.Item(l, "", "", "Button", true, i * 100) })
    }

    private fun machine(states: String, app: String = "p") = MachineJson.parse(
        """{ "format": 3, "id": "r", "app": "$app", "states": { $states, "끝": { "final": "success", "seen": ["완료되었습니다"] } },
            "transitions": [ { "from": "@start", "launch": "$app" } ] }""",
        "test",
    )

    private fun known(r: Result) = (r as? Result.Known)?.state?.path

    @Test fun `시계 하단 탭 4개는 구조(선택된 탭)만으로 갈린다`() {
        val app = "com.sec.android.app.clockpackage"
        val tabs = listOf("알람", "세계시각", "스톱워치", "타이머")
        val m = machine(""""시계": { "activity": ".ClockPackage", "states": { ${tabs.joinToString(", ") { "\"$it\": { \"selected\": [\"$it\"] }" }} } }""", app)
        val r = Recognizer(m)
        for (t in tabs) assertEquals(t, "시계/$t", known(r.recognize(screen("clock_$t"))))
    }

    @Test fun `갤스 하단 탭 5개도 구조로, 위쪽 탭(추천)·배지 문구가 같이 선택돼 있어도`() {
        val tabs = listOf("발견", "게임", "앱", "혜택", "메뉴")
        val m = machine(""""스토어": { "activity": ".SamsungAppsMainActivity", "states": { ${tabs.joinToString(", ") { "\"$it\": { \"selected\": [\"$it\"] }" }} } }""", Examples.STORE)
        val r = Recognizer(m)
        for (t in tabs) assertEquals(t, "스토어/$t", known(r.recognize(screen("galaxy_$t"))))
    }

    private val play = "com.android.vending"
    private val playTabs = listOf("게임", "앱", "검색")

    private fun playMachine(sigs: Map<String, Sig?>): Machine {
        val m = machine(""""Play 스토어": { "activity": "com.google.android.finsky.activities.MainActivity", "states": { ${playTabs.joinToString(", ") { "\"$it\": { \"seen\": [{ \"className\": \"View\" }] }" }} } }""", play)
        val parent = m.states.first { it.name == "Play 스토어" }
        val withSig = parent.copy(children = parent.children.map { it.copy(sig = sigs[it.name]) })
        return m.copy(states = m.states.map { if (it.name == "Play 스토어") withSig else it })
    }

    @Test fun `Play 스토어(Compose)는 구조가 같아 애매함, 예상 상태가 있으면 그것`() {
        val r = Recognizer(playMachine(emptyMap()))
        val res = r.recognize(screen("play_앱"))
        assertTrue(res.toString(), res is Result.Ambiguous)
        assertEquals("Play 스토어/앱", known(r.recognize(screen("play_앱"), expected = listOf("Play 스토어/앱"))))
    }

    @Test fun `Play 스토어 탭은 배운 특징으로 갈린다 (한 번 본 뒤, 세 번 본 뒤)`() {
        for (visits in listOf(1, 3)) {
            val sigs = playTabs.associateWith { t ->
                val f = SigFeatures.of(screen("play_$t"), SigFeatures.SALT)
                (2..visits).fold(Sig.first(f)) { s, _ -> s.observe(f) }
            }
            val r = Recognizer(playMachine(sigs))
            for (t in playTabs) assertEquals("$t (방문 $visits)", "Play 스토어/$t", known(r.recognize(screen("play_$t"))))
        }
    }

    @Test fun `세 번 본 뒤에는 모든 탭에 있는 특징(하단 탭 이름)은 구분에 안 쓰고, 남의 탭 점수는 낮다`() {
        val feats = playTabs.associateWith { SigFeatures.of(screen("play_$it"), SigFeatures.SALT) }
        val sigs = feats.mapValues { (_, f) -> Sig.first(f).observe(f).observe(f) }
        val m = playMachine(sigs)
        val r = Recognizer(m)
        val game = m.state("Play 스토어/게임")!!
        assertEquals(1f, r.score(game, feats.getValue("게임").toSet()))
        assertTrue(r.score(game, feats.getValue("앱").toSet()) < 0.8f)
        assertTrue(r.score(game, feats.getValue("검색").toSet()) < 0.8f)
    }

    @Test fun `가장 깊은 상태, 끝 상태는 마지막 이정표 뒤에만 (anytime은 언제든)`() {
        val m = MachineJson.parse(
            """{ "format": 3, "id": "r", "app": "p", "states": {
                 "메인": { "activity": ".Main", "states": { "동의": { "seen": ["동의"] } } },
                 "끝": { "final": "success", "seen": ["재생 중"] },
                 "이미": { "final": "already", "anytime": true, "seen": ["이미 출석"] } },
               "transitions": [ { "from": "@start", "launch": "p", "to": "메인" } ] }""",
            "test",
        )
        val r = Recognizer(m)
        assertEquals("메인", known(r.recognize(view("확인"))))
        assertEquals("메인/동의", known(r.recognize(view("동의"))))
        assertEquals("메인/동의", known(r.recognize(view("동의", "재생 중"), finals = false)))
        assertEquals("끝", known(r.recognize(view("동의", "재생 중"), finals = true)))
        assertEquals("이미", known(r.recognize(view("이미 출석"), finals = false)))
        assertEquals(Result.Unknown, r.recognize(view("동의", pkg = "other")))
        assertEquals(Result.Unknown, r.recognize(view("동의", activity = "p.Other")))
        // 액티비티를 모르면(실행 직후) 액티비티는 안 본다
        assertEquals("메인/동의", known(r.recognize(view("동의", activity = null))))
    }

    @Test fun `굳은 조건 - 제목, 팝업, 안 보여야 함, 최근에 본 글자`() {
        val m = MachineJson.parse(
            """{ "format": 3, "id": "r", "app": "p", "states": {
                 "웹": { "activity": ".Web", "heading": "위클리 출석체크", "states": {
                   "참여 전": { "seen": ["이벤트 참여하기"], "notSeen": ["출석체크하기"] },
                   "메뉴": { "popup": true } } },
                 "끝": { "final": "success", "seen": [{ "textContains": ["출석 체크가 완료"] }], "recentMs": 20000 } },
               "transitions": [ { "from": "@start", "launch": "p", "to": "웹" } ] }""",
            "test",
        )
        val r = Recognizer(m)
        val web = "p.Web"
        assertEquals("웹", known(r.recognize(view("x", activity = web, heading = "위클리 출석체크"))))
        assertEquals(Result.Unknown, r.recognize(view("x", activity = web, heading = "연말 감사제")))
        assertEquals("웹/참여 전", known(r.recognize(view("이벤트 참여하기", activity = web, heading = "위클리 출석체크"))))
        assertEquals("웹", known(r.recognize(view("이벤트 참여하기", "출석체크하기", activity = web, heading = "위클리 출석체크"))))
        assertEquals("웹/메뉴", known(r.recognize(view("공유", activity = web, heading = "위클리 출석체크", popup = true))))
        // 완료 팝업은 이미 사라졌지만 20초 안에 봤음
        val recent = { s: Selector, ms: Long -> ms == 20000L && s.matchesText("출석 체크가 완료되었습니다") }
        assertEquals("끝", known(r.recognize(view("x", activity = web, heading = "위클리 출석체크"), recent = recent)))
    }

    @Test fun `같은 깊이 둘이면 예상 상태, 아니면 점수 차이, 아니면 애매함`() {
        val m = machine(""""A": { "activity": ".Main", "seen": ["공통"] }, "B": { "activity": ".Main", "seen": ["공통"] }""")
        val r = Recognizer(m)
        assertTrue(r.recognize(view("공통")) is Result.Ambiguous)
        assertEquals("B", known(r.recognize(view("공통"), expected = listOf("B"))))
        val withSig = m.copy(states = m.states.map { if (it.name == "A") it.copy(sig = Sig(1, mapOf("t:가" to (1 to 1), "t:나" to (1 to 1)))) else it })
        val r2 = Recognizer(withSig)
        // A는 특징 반만 있어 0.5 (기준 0.5 통과), B는 sig 없어 1 → 차이 0.5로 B
        assertEquals("B", known(r2.recognize(view("공통", "가"))))
        assertEquals(0.5f, r2.score(withSig.state("A")!!, setOf("t:가")))
    }

    @Test fun `화면 특징 - 숫자·긴 글자·난독화 id는 빼고, 글자는 해시, 버튼 이름은 그대로`() {
        val v = ScreenView(
            "p", "p.Main", false, "제목", listOf("홈"),
            listOf(
                ScreenView.Item("", "옵션 더보기", "p:id/menu", "ImageButton", true, 10),
                ScreenView.Item("홍길동의 재생목록", "", "p:id/0_resource_name_obfuscated", "TextView", false, 20),
                ScreenView.Item("동영상 12개", "", "", "TextView", false, 30),
                ScreenView.Item("아주 긴 설명 글자입니다. 서른 자를 넘으면 매번 바뀔 수 있어서 넣지 않음", "", "", "TextView", false, 40),
            ),
        )
        val f = SigFeatures.of(v, "recipe1")
        assertEquals(listOf("id:menu", "t:제목", "t:홈", "t:옵션 더보기", "h:" + SigFeatures.hash("recipe1", "홍길동의 재생목록")), f)
        assertFalse(f.joinToString().contains("홍길동"))
        assertTrue(SigFeatures.hash("recipe1", "가") != SigFeatures.hash("recipe2", "가"))
    }

    @Test fun `특징 세기 - 필수, 보조, 버림, 후보`() {
        var s = Sig.first(listOf("a", "b", "c"))
        assertEquals(Sig.Kind.CANDIDATE, s.kind("a"))
        s = s.observe(listOf("a", "b")).observe(listOf("a")) // a 3/3, b 2/3, c 1/3
        assertEquals(3, s.n)
        assertEquals(Sig.Kind.REQUIRED, s.kind("a"))
        assertEquals(Sig.Kind.AUX, s.kind("b"))
        assertNull(s.f["c"]) // 버림
        assertEquals(setOf("a"), s.required)
    }

    @Test fun `글자만으로 알아보는 상태는 예상될 때만 (조건 블록 화면)`() {
        val m = machine(""""'확인' 보임": { "seen": ["확인"] }, "메인": { "activity": ".Main" }""")
        val r = Recognizer(m)
        assertEquals(setOf("'확인' 보임"), r.weak)
        assertEquals("메인", known(r.recognize(view("확인"))))
        assertEquals("'확인' 보임", known(r.recognize(view("확인", activity = "p.Other"), expected = listOf("'확인' 보임", "메인"))))
    }

    @Test fun `인식 결과가 정해진 시간 동안 같아야 확정`() {
        val st = Stabilizer(600)
        val a = Result.Unknown
        assertNull(st.feed(a, 0))
        assertNull(st.feed(a, 500))
        assertEquals(a, st.feed(a, 600))
        val m = machine(""""A": { "seen": ["가"] }""")
        val k = Result.Known(m.state("A")!!, 1f)
        assertNull(st.feed(k, 700))
        assertEquals(k, st.feed(k, 1300))
    }
}
