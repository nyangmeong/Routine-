package io.nyangmeong.smartroutine.recipe

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 화면 모델: 화면 조건과 배운 특징은 앱마다 두고, 레시피는 상태 이름·끝 표시·전이만 가진다 */
class ScreenModelTest {
    private fun recipe(id: String, tab: String = "혜택", tabName: String = tab, extraStates: String = "") = MachineJson.parse(
        """{ "format": 3, "id": "$id", "app": "p",
        "states": {
          "스토어": { "activity": ".Main", "states": { "$tabName": { "selected": ["$tab"] } } },
          "진행": {},
          $extraStates
          "끝": { "final": "success", "seen": ["완료"] } },
        "transitions": [
          { "id": "t1", "route": 1, "from": "@start", "launch": "p", "to": "스토어" },
          { "id": "t2", "route": 2, "from": "스토어", "tap": "$tab", "to": "스토어/$tabName" },
          { "id": "t3", "route": 3, "from": "스토어/$tabName", "tap": "가", "to": "진행" },
          { "id": "t4", "route": 4, "from": "진행", "tap": "나", "to": "끝" } ] }""",
        id,
    )

    private fun withSig(m: Machine, path: String, sig: Sig?): Machine {
        fun f(l: List<MState>): List<MState> = l.map { if (it.path == path) it.copy(sig = sig) else it.copy(children = f(it.children)) }
        return m.copy(states = f(m.states))
    }

    private val sigA = Sig(3, linkedMapOf("id:list" to (3 to 3), "t:받기" to (3 to 3), "h:abc" to (2 to 3)))

    private fun store(m: Machine, model: AppScreens?, mode: ScreenModel.Mode = ScreenModel.Mode.UPDATE) =
        ScreenModel.store(m, { if (it == "p") model else null }, mode, "2026-12-31")

    private fun modelOf(r: ScreenModel.Stored, before: AppScreens? = null) = r.models.singleOrNull() ?: before

    @Test fun `조건과 특징은 화면 모델로, 레시피 파일에는 이름과 끝 표시만, 다시 붙이면 그대로`() {
        val a = withSig(recipe("a"), "스토어/혜택", sigA)
        val r = store(a, null)
        val model = modelOf(r)!!
        assertEquals(setOf("스토어", "스토어/혜택", "끝", "@a/진행"), model.screens.keys)
        assertEquals(listOf("혜택"), model.screens.getValue("스토어/혜택").conds!!.selected)
        val text = MachineJson.write(r.recipe)
        assertFalse(text.contains("\"sig\""))
        assertFalse(text.contains("activity"))
        assertFalse(text.contains("selected"))
        assertTrue(text.contains("\"final\": \"success\""))
        val back = ScreenModel.attach(MachineJson.parse(text, "a")) { if (it == "p") model else null }
        assertEquals(a.allStates.map { it.path to it.conds }, back.allStates.map { it.path to it.conds })
        assertEquals(sigA, back.state("스토어/혜택")!!.sig)
        assertTrue(back.state("진행")!!.isProgress)
        assertTrue(back.warnings.isEmpty())
    }

    @Test fun `녹화가 같은 화면을 다른 이름으로 만들면 화면 모델의 이름으로 맞춘다`() {
        val model = modelOf(store(withSig(recipe("a"), "스토어/혜택", sigA), null))!!
        val rec = recipe("b", tabName = "갤럭시 스토어·혜택")
        val r = store(rec, model, ScreenModel.Mode.SEED)
        assertEquals(mapOf("스토어/갤럭시 스토어·혜택" to "스토어/혜택"), r.renamed)
        assertNotNull(r.recipe.state("스토어/혜택"))
        assertEquals(listOf("스토어/혜택"), r.recipe.transitions.first { it.id == "t2" }.to)
        val next = modelOf(r, model)!!
        assertEquals(sigA, next.screens.getValue("스토어/혜택").sig) // 녹화는 배운 특징을 덮지 않음
        assertEquals(setOf("a:스토어/혜택", "b:스토어/혜택"), next.screens.getValue("스토어/혜택").users)
    }

    @Test fun `이름은 같은데 조건이 다르면 새 이름`() {
        val model = modelOf(store(recipe("a"), null))!!
        val r = store(recipe("b", tab = "게임", tabName = "혜택"), model, ScreenModel.Mode.SEED)
        assertEquals(mapOf("스토어/혜택" to "스토어/혜택 2"), r.renamed)
        val next = modelOf(r, model)!!
        assertEquals(listOf("혜택"), next.screens.getValue("스토어/혜택").conds!!.selected)
        assertEquals(listOf("게임"), next.screens.getValue("스토어/혜택 2").conds!!.selected)
    }

    @Test fun `쓰던 레시피가 조건을 고치면 화면이 바뀌고 다른 레시피도 따른다`() {
        val m1 = modelOf(store(recipe("a"), null))!!
        val m2 = modelOf(store(recipe("b"), m1), m1)!!
        val edited = recipe("a").let { m ->
            m.copy(states = m.states.map { s -> s.copy(children = s.children.map { it.copy(conds = it.conds.copy(selected = listOf("혜택", "Benefits"))) }) })
        }
        val m3 = modelOf(store(edited, m2), m2)!!
        assertEquals(listOf("혜택", "Benefits"), m3.screens.getValue("스토어/혜택").conds!!.selected)
        val bFile = MachineJson.parse(MachineJson.write(store(recipe("b"), m1).recipe), "b")
        val b = ScreenModel.attach(bFile) { m3 }
        assertEquals(listOf("혜택", "Benefits"), b.state("스토어/혜택")!!.conds.selected)
    }

    @Test fun `실행은 배운 특징을 고치고 녹화는 덮지 않는다`() {
        val learned = modelOf(store(withSig(recipe("a"), "스토어/혜택", sigA), null))!!
        val fresh = Sig.first(listOf("id:other"))
        val seeded = store(withSig(recipe("b"), "스토어/혜택", fresh), learned, ScreenModel.Mode.SEED)
        assertEquals(sigA, modelOf(seeded, learned)!!.screens.getValue("스토어/혜택").sig)
        val updated = store(withSig(recipe("b"), "스토어/혜택", fresh), learned)
        assertEquals(fresh, modelOf(updated, learned)!!.screens.getValue("스토어/혜택").sig)
    }

    @Test fun `화면 모델에 없는 화면은 경고`() {
        val r = store(recipe("a"), null)
        val text = MachineJson.write(r.recipe)
        val m = ScreenModel.attach(MachineJson.parse(text, "a")) { null }
        assertTrue(m.warnings.any { "스토어" in it })
    }

    @Test fun `한 레시피 안에서 같은 화면이 둘이면 둘째는 조건을 레시피에 남긴다`() {
        val m = recipe("a", extraStates = """ "끝2": { "seen": ["완료"] }, """)
        val r = store(m, null)
        val inline = r.recipe.allStates.filter { it.conds.seen.isNotEmpty() }.map { it.path }
        assertEquals(1, inline.size)
        val model = modelOf(r)!!
        assertTrue(model.screens.keys.any { ScreenModel.isLocal(it) && it.endsWith(inline.single()) })
    }

    @Test fun `예전 화면 모델(조건 열쇠)의 특징을 이어받고 옮기면 지운다`() {
        val old = JSONObject("""{ "format": 1, "pkg": "p", "screens": {
            "activity=p.Main > selected=혜택": { "sig": { "n": 3, "f": { "id:list": [3, 3] } }, "users": ["a:스토어/혜택"] } } }""")
        val v1 = ScreenModel.parse(old, mutableListOf())
        assertTrue(v1.screens.isEmpty())
        val a = ScreenModel.attach(recipe("a")) { v1 }
        assertEquals(setOf("id:list"), a.state("스토어/혜택")!!.sig!!.f.keys)
        val next = modelOf(store(a, v1), v1)!!
        assertTrue(next.legacy.isEmpty())
        assertEquals(setOf("id:list"), next.screens.getValue("스토어/혜택").sig!!.f.keys)
    }

    @Test fun `화면 모델 파일 읽기와 쓰기`() {
        val model = modelOf(store(withSig(recipe("a"), "스토어/혜택", sigA), null))!!
        val warns = mutableListOf<String>()
        val back = ScreenModel.parse(JSONObject(ScreenModel.toJson(model).toString()), warns)
        assertTrue(warns.toString(), warns.isEmpty())
        assertEquals(model, back)
        assertEquals("2026-12-31", back.screens.getValue("스토어").updated)
    }

    @Test fun `화면 이름 바꾸기는 자식과 users도 함께`() {
        val m1 = modelOf(store(recipe("a"), null))!!
        val model = modelOf(store(recipe("b"), m1), m1)!!
        assertEquals(setOf("a", "b"), ScreenModel.usersOf(model, "스토어"))
        val r = ScreenModel.rename(model, "스토어", "갤스")
        assertNotNull(r.screens["갤스/혜택"])
        assertNull(r.screens["스토어"])
        assertEquals(setOf("a:갤스/혜택", "b:갤스/혜택"), r.screens.getValue("갤스/혜택").users)
        assertTrue(runCatching { ScreenModel.rename(r, "끝", "갤스") }.isFailure)
    }

    @Test fun `완전히 지운 레시피의 흔적만 빼고 함께 쓰는 화면은 남긴다`() {
        val m1 = modelOf(store(recipe("a"), null))!!
        val model = modelOf(store(recipe("b", tab = "게임", tabName = "게임"), m1), m1)!!
        assertNull(ScreenModel.forget(model, setOf("a", "b")))
        val left = ScreenModel.forget(model, setOf("b"))!!
        // a만 쓰던 혜택 탭과 a만의 자리는 지우고, 함께 쓰던 스토어는 b만 남김
        assertNull(left.screens["스토어/혜택"])
        assertNull(left.screens["@a/진행"])
        assertEquals(setOf("b:스토어"), left.screens.getValue("스토어").users)
        assertTrue(ScreenModel.forget(model, emptySet())!!.screens.isEmpty())
        // 부모가 지워진 화면도 지움
        val orphan = AppScreens("p", mapOf("x/y" to ScreenEntry(StateConds(heading = "y"))))
        assertTrue(ScreenModel.forget(orphan, emptySet())!!.screens.isEmpty())
    }
}
