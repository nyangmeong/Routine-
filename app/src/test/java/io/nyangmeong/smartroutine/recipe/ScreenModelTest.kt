package io.nyangmeong.smartroutine.recipe

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 화면 모델: 레시피에서 화면 특징(sig)을 떼어 앱마다 두고 레시피들이 함께 쓴다 */
class ScreenModelTest {
    private fun recipe(id: String, extraStates: String = "") = MachineJson.parse(
        """{ "format": 3, "id": "$id", "app": "p",
        "states": {
          "혜택": { "activity": ".Main", "selected": ["혜택"] },
          "진행": {},
          $extraStates
          "끝": { "final": "success", "seen": ["완료"] } },
        "transitions": [
          { "id": "t1", "route": 1, "from": "@start", "launch": "p", "to": "혜택" },
          { "id": "t2", "route": 2, "from": "혜택", "tap": "가", "to": "진행" },
          { "id": "t3", "route": 3, "from": "진행", "tap": "나", "to": "끝" } ] }""",
        id,
    )

    private fun withSig(m: Machine, path: String, sig: Sig?) =
        m.copy(states = m.states.map { if (it.path == path) it.copy(sig = sig) else it })

    private val sigA = Sig(3, linkedMapOf("id:list" to (3 to 3), "t:받기" to (3 to 3), "h:abc" to (2 to 3)))

    @Test fun `같은 조건의 화면은 레시피가 달라도 같은 열쇠, 조건 없는 상태는 레시피만의 열쇠`() {
        val a = ScreenModel.keys(recipe("a"))
        val b = ScreenModel.keys(recipe("b"))
        assertEquals("p", a.getValue("혜택").first)
        assertEquals(a.getValue("혜택"), b.getValue("혜택"))
        assertEquals(a.getValue("끝"), b.getValue("끝"))
        assertTrue(ScreenModel.isLocal(a.getValue("진행").second))
        assertNotEquals(a.getValue("진행"), b.getValue("진행"))
    }

    @Test fun `한 레시피 안에서 조건이 겹치면 레시피만의 열쇠`() {
        val m = recipe("a", """ "혜택2": { "activity": ".Main", "selected": ["혜택"] }, """)
        val k = ScreenModel.keys(m)
        assertTrue(ScreenModel.isLocal(k.getValue("혜택").second))
        assertTrue(ScreenModel.isLocal(k.getValue("혜택2").second))
        assertFalse(ScreenModel.isLocal(k.getValue("끝").second))
    }

    @Test fun `한 레시피가 배운 화면을 다른 레시피가 쓴다`() {
        val a = withSig(recipe("a"), "혜택", sigA)
        val changed = ScreenModel.absorb(a, { null }, ScreenModel.Mode.UPDATE, "2026-12-30")
        assertEquals(1, changed.size)
        val model = changed.single()
        val entry = model.screens.values.single()
        assertEquals(sigA, entry.sig)
        assertEquals(setOf("a:혜택"), entry.users)
        val b = ScreenModel.attach(recipe("b")) { if (it == "p") model else null }
        assertEquals(sigA, b.state("혜택")!!.sig)
        assertNull(b.state("진행")!!.sig)
    }

    @Test fun `레시피 파일에는 sig를 쓰지 않고, 예전 파일의 sig는 글자 해시만 빼고 쓴다`() {
        val a = withSig(recipe("a"), "혜택", sigA)
        val text = MachineJson.write(ScreenModel.strip(a))
        assertFalse(text.contains("\"sig\""))
        val legacy = ScreenModel.attach(MachineJson.parse(MachineJson.write(a), "a")) { null }
        assertEquals(setOf("id:list", "t:받기"), legacy.state("혜택")!!.sig!!.f.keys)
    }

    @Test fun `녹화는 이미 배운 화면을 덮지 않는다`() {
        val learned = ScreenModel.absorb(withSig(recipe("a"), "혜택", sigA), { null }, ScreenModel.Mode.UPDATE, null).single()
        val fresh = Sig.first(listOf("id:other"))
        val seeded = ScreenModel.absorb(withSig(recipe("b"), "혜택", fresh), { learned }, ScreenModel.Mode.SEED, null)
        assertTrue(seeded.isEmpty())
        val updated = ScreenModel.absorb(withSig(recipe("b"), "혜택", fresh), { learned }, ScreenModel.Mode.UPDATE, null).single()
        assertEquals(fresh, updated.screens.values.single().sig)
        assertEquals(setOf("a:혜택", "b:혜택"), updated.screens.values.single().users)
    }

    @Test fun `편집에서 특징을 지우면 그 레시피가 쓰던 화면만 모델에서 지운다`() {
        val model = ScreenModel.absorb(withSig(recipe("a"), "혜택", sigA), { null }, ScreenModel.Mode.UPDATE, null).single()
        // 이 화면을 쓴 적 없는 레시피 b: sig가 없어도 지우지 않는다
        assertTrue(ScreenModel.absorb(recipe("b"), { model }, ScreenModel.Mode.UPDATE, null).isEmpty())
        // 쓰던 레시피 a가 지움
        val cleared = ScreenModel.absorb(recipe("a"), { model }, ScreenModel.Mode.UPDATE, null).single()
        assertTrue(cleared.screens.isEmpty())
    }

    @Test fun `화면 모델 파일 읽기와 쓰기`() {
        val model = ScreenModel.absorb(withSig(recipe("a"), "혜택", sigA), { null }, ScreenModel.Mode.UPDATE, "2026-12-30").single()
        val warns = mutableListOf<String>()
        val back = ScreenModel.parse(JSONObject(ScreenModel.toJson(model).toString()), warns)
        assertTrue(warns.isEmpty())
        assertEquals(model, back)
        assertNotNull(back.screens.values.single().updated)
    }

    @Test fun `완전히 지운 레시피의 흔적만 빼고 함께 쓰는 화면은 남긴다`() {
        val a = withSig(withSig(recipe("a"), "혜택", sigA), "진행", sigA)
        val b = withSig(recipe("b"), "혜택", sigA)
        val m1 = ScreenModel.absorb(a, { null }, ScreenModel.Mode.UPDATE, null).single()
        val model = ScreenModel.absorb(b, { m1 }, ScreenModel.Mode.UPDATE, null).single()
        assertEquals(2, model.screens.size)
        assertNull(ScreenModel.forget(model, setOf("a", "b")))

        val left = ScreenModel.forget(model, setOf("b"))!!
        // a만의 열쇠(진행)는 지우고, 함께 쓰던 혜택은 b만 남김
        assertEquals(1, left.screens.size)
        assertEquals(setOf("b:혜택"), left.screens.values.single().users)
        assertTrue(ScreenModel.forget(model, emptySet())!!.screens.isEmpty())
        // 누가 쓰는지 모르는 공용 화면은 그대로
        val unknown = AppScreens("p", mapOf("activity=.X" to ScreenEntry(sigA)))
        assertNull(ScreenModel.forget(unknown, emptySet()))
    }
}
