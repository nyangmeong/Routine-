package io.nyangmeong.smartroutine.recipe

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RecipeJsonTest {
    private val storeActivity = "com.sec.android.app.samsungapps.SamsungAppsMainActivity"

    /** 예전 형식: 단계마다 screen 객체, 기본값도 다 적힘 */
    private val old = """
        {
          "id": "t", "name": "시험", "goal": "목표",
          "steps": [
            { "action": "launch", "package": "com.sec.android.app.samsungapps", "timeoutMs": 10000, "fresh": true },
            { "action": "tap", "target": { "textAny": ["혜택"], "index": 0 }, "timeoutMs": 8000, "settleMs": 1000, "scroll": false,
              "screen": { "name": "스토어 [발견]", "activity": "$storeActivity", "selected": ["발견"] } },
            { "action": "ifSeen", "target": { "textAny": ["동의"] }, "timeoutMs": 3000, "steps": [
              { "action": "tap", "target": { "textAny": ["동의"] }, "optional": true, "timeoutMs": 3000,
                "screen": { "name": "스토어 [발견]", "activity": "$storeActivity", "selected": ["발견"] } }
            ] },
            { "action": "tap", "target": { "textAny": ["출석"] }, "_note": "메모", "settleMs": 2000,
              "screen": { "name": "스토어 [발견]", "activity": "$storeActivity", "selected": ["혜택"] } },
            { "action": "open", "url": "https://www.youtube.com/playlist?list=x" },
            { "action": "verify", "target": { "textContains": "완료" }, "recentMs": 0 }
          ]
        }
    """.trimIndent()

    @Test
    fun writeMakesScreenTableAndKeepsMeaning() {
        val text = RecipeJson.write(JSONObject(old))
        val o = JSONObject(text)
        val screens = o.getJSONObject("screens")
        // 같은 화면은 한 번, 이름이 같고 내용이 다르면 "이름 2"
        assertEquals(setOf("스토어 [발견]", "스토어 [발견] 2"), screens.keys().asSequence().toSet())
        assertEquals(".SamsungAppsMainActivity", screens.getJSONObject("스토어 [발견]").getString("activity"))
        val steps = o.getJSONArray("steps")
        assertEquals("스토어 [발견]", steps.getJSONObject(1).getString("screen"))
        assertEquals("스토어 [발견]", steps.getJSONObject(2).getJSONArray("steps").getJSONObject(0).getString("screen"))
        assertEquals("스토어 [발견] 2", steps.getJSONObject(3).getString("screen"))
        // 기본값은 빠지고, 기본이 아닌 값과 메모는 남는다
        assertFalse(steps.getJSONObject(0).has("timeoutMs"))
        assertFalse(steps.getJSONObject(0).has("fresh"))
        assertFalse(steps.getJSONObject(1).has("timeoutMs"))
        assertFalse(steps.getJSONObject(1).has("scroll"))
        assertFalse(steps.getJSONObject(1).getJSONObject("target").has("index"))
        assertEquals(2000, steps.getJSONObject(3).getInt("settleMs"))
        assertEquals("메모", steps.getJSONObject(3).getString("_note"))
        // 링크의 '/'를 이스케이프하지 않는다
        assertTrue(text.contains("https://www.youtube.com/playlist"))
        // 짧은 단계는 한 줄 (JVM의 org.json은 키 순서를 지키지 않아 내용만 본다)
        assertTrue(text.lines().any { it.contains(""""textAny": ["혜택"]""") && it.contains(""""screen": "스토어 [발견]"""") })

        // 다시 읽으면 예전 형식과 같은 레시피
        assertEquals(RecipeParser.parse(old, "old"), RecipeParser.parse(text, "new"))
        // 펼친 형태에는 screens 표가 없고 단계마다 화면 객체 (원래 이름과 전체 액티비티)
        val back = RecipeJson.read(text)
        assertFalse(back.has("screens"))
        val s3 = back.getJSONArray("steps").getJSONObject(3).getJSONObject("screen")
        assertEquals("스토어 [발견]", s3.getString("name"))
        assertEquals(storeActivity, s3.getString("activity"))
        // 두 번 써도 같다
        assertEquals(text, RecipeJson.write(JSONObject(text)))
    }

    @Test(expected = RecipeFormatException::class)
    fun unknownScreenNameIsError() {
        RecipeParser.parse("""{ "id": "t", "steps": [ { "action": "tap", "target": { "textAny": ["a"] }, "screen": "없음" } ] }""", "t")
    }
}
