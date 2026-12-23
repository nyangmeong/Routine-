package io.nyangmeong.smartroutine.recipe

import org.json.JSONArray
import org.json.JSONObject

/**
 * 레시피 파일 형식 (README "레시피 형식" 참고).
 *
 * 파일에서는 화면(상태 머신의 상태)을 위쪽 "screens"에 한 번만 적고, 단계는 그 이름으로 가리킨다:
 *   "screens": { "스토어 [혜택]": { "activity": ".SamsungAppsMainActivity", "selected": ["혜택"] } },
 *   "steps": [ { "action": "tap", "target": { "textAny": ["출석체크"] }, "screen": "스토어 [혜택]" } ]
 * 액티비티가 "."으로 시작하면 레시피 첫 launch/open 앱 패키지를 앞에 붙인다.
 *
 * 앱 안(편집 화면, AI 개선, 파서)은 [read]로 펼친 형태(단계마다 screen 객체)만 다루고,
 * 저장할 때 [write]가 다시 표로 모으고 기본값을 빼고 짧은 것은 한 줄로 쓴다.
 * 예전 형식(단계 안에 screen 객체)도 그대로 읽힌다.
 */
object RecipeJson {
    /** 한 줄로 쓸 최대 너비 (들여쓰기 포함) */
    private const val WIDTH = 110

    fun read(text: String): JSONObject = expand(JSONObject(text))

    fun write(o: JSONObject): String = format(if (MachineJson.isV3(o)) o else compact(o)) + "\n"

    /** 화면 이름 참조를 screen 객체로 펼친 복사본. 없는 이름을 가리키면 [RecipeFormatException] */
    fun expand(src: JSONObject): JSONObject {
        val o = JSONObject(src.toString())
        if (MachineJson.isV3(o)) return o // v3는 화면 표가 없다 (상태 트리)
        val table = o.optJSONObject("screens")
        o.remove("screens")
        val base = basePackage(o)
        o.optJSONArray("steps")?.let { expandSteps(it, table, base, "steps") }
        return o
    }

    private fun expandSteps(arr: JSONArray, table: JSONObject?, base: String?, where: String) {
        for (i in 0 until arr.length()) {
            val step = arr.optJSONObject(i) ?: continue
            when (val s = step.opt("screen")) {
                is String -> {
                    val def = table?.optJSONObject(s) ?: throw RecipeFormatException("$where[$i]: screens에 '$s' 화면이 없음")
                    step.put("screen", screenObject(s, def, base))
                }
                is JSONObject -> step.put("screen", screenObject(s.optString("name"), s, base))
            }
            step.optJSONArray("steps")?.let { expandSteps(it, table, base, "$where[$i].steps") }
        }
    }

    private fun screenObject(key: String, def: JSONObject, base: String?): JSONObject = JSONObject().apply {
        put("name", def.optString("name").ifBlank { key })
        def.optString("activity").ifBlank { null }?.let { a ->
            put("activity", if (a.startsWith(".") && base != null) base + a else a)
        }
        def.optString("heading").ifBlank { null }?.let { put("heading", it) }
        def.optJSONArray("selected")?.takeIf { it.length() > 0 }?.let { put("selected", JSONArray(it.toString())) }
    }

    /** 레시피 첫 launch/open의 앱 패키지 (액티비티 이름 줄이기 기준) */
    private fun basePackage(o: JSONObject): String? {
        val steps = o.optJSONArray("steps") ?: return null
        for (i in 0 until steps.length()) {
            val s = steps.optJSONObject(i) ?: continue
            if (s.optString("action") in setOf("launch", "open")) return s.optString("package").ifBlank { null }
        }
        return null
    }

    /** 저장할 형태: 화면을 screens 표로 모으고, 기본값을 빼고, 키 순서를 맞춘다 */
    fun compact(src: JSONObject): JSONObject {
        val o = expand(src)
        val base = basePackage(o)
        val table = LinkedHashMap<String, JSONObject>()
        val steps = o.optJSONArray("steps")?.let { compactSteps(it, table, base) }
        val out = JSONObject()
        for (k in listOf("id", "name", "goal", "ai", "notify")) o.opt(k)?.let { out.put(k, it) }
        // maxRunSec: 예전 전체 제한 시간 (없앰)
        for (k in o.keys()) if (k != "steps" && k != "maxRunSec" && !out.has(k)) out.put(k, o.get(k))
        if (table.isNotEmpty()) out.put("screens", JSONObject().apply { table.forEach { (k, v) -> put(k, v) } })
        steps?.let { out.put("steps", it) }
        return out
    }

    private fun compactSteps(arr: JSONArray, table: LinkedHashMap<String, JSONObject>, base: String?): JSONArray {
        val out = JSONArray()
        for (i in 0 until arr.length()) {
            val step = arr.optJSONObject(i)
            if (step == null) {
                out.put(arr.get(i))
                continue
            }
            out.put(compactStep(step, table, base))
        }
        return out
    }

    private fun compactStep(step: JSONObject, table: LinkedHashMap<String, JSONObject>, base: String?): JSONObject {
        val s = JSONObject(step.toString())
        dropDefaults(s)
        s.optJSONObject("target")?.let { if (it.optInt("index", 0) == 0) it.remove("index") }
        val screenKey = s.optJSONObject("screen")?.let { screenKey(it, table, base) }
        val inner = s.optJSONArray("steps")?.let { compactSteps(it, table, base) }
        // 키 순서: action, 무엇을(package/url/target), 나머지, screen, 안쪽 steps, 메모
        val out = JSONObject()
        for (k in listOf("action", "package", "url", "target")) s.opt(k)?.let { out.put(k, it) }
        for (k in s.keys()) if (k !in setOf("screen", "steps", "_note") && !out.has(k)) out.put(k, s.get(k))
        screenKey?.let { out.put("screen", it) }
        inner?.let { out.put("steps", it) }
        s.opt("_note")?.let { out.put("_note", it) }
        return out
    }

    /** 같은 내용의 화면은 같은 이름으로. 이름이 같은데 내용이 다르면 "이름 2", "이름 3" */
    private fun screenKey(screen: JSONObject, table: LinkedHashMap<String, JSONObject>, base: String?): String {
        val name = screen.optString("name").ifBlank { "화면" }
        val def = JSONObject().apply {
            screen.optString("activity").ifBlank { null }?.let { a ->
                put("activity", if (base != null && a.startsWith("$base.")) a.removePrefix(base) else a)
            }
            screen.optString("heading").ifBlank { null }?.let { put("heading", it) }
            screen.optJSONArray("selected")?.takeIf { it.length() > 0 }?.let { put("selected", it) }
        }
        var n = 1
        while (true) {
            val key = if (n == 1) name else "$name $n"
            val have = table[key]
            if (have == null) {
                // 키가 "이름 2"면 펼칠 때 이름이 바뀌지 않게 원래 이름을 적어 둔다
                if (n > 1) def.put("name", name)
                table[key] = def
                return key
            }
            if (sameDef(have, def)) return key
            n++
        }
    }

    private fun sameDef(a: JSONObject, b: JSONObject): Boolean {
        val keys = setOf("activity", "heading", "selected")
        return keys.all { k -> a.opt(k)?.toString() == b.opt(k)?.toString() }
    }

    private fun dropDefaults(s: JSONObject) {
        fun dropIf(key: String, v: Any) {
            val cur = s.opt(key) ?: return
            if (cur.toString() == v.toString()) s.remove(key)
        }
        when (s.optString("action")) {
            "launch" -> { dropIf("timeoutMs", RecipeParser.DEFAULT_LAUNCH_TIMEOUT); dropIf("fresh", true) }
            "open" -> dropIf("timeoutMs", RecipeParser.DEFAULT_LAUNCH_TIMEOUT)
            "tap" -> {
                val optional = s.optBoolean("optional", false)
                dropIf("timeoutMs", if (optional) RecipeParser.DEFAULT_OPTIONAL_TIMEOUT else RecipeParser.DEFAULT_FIND_TIMEOUT)
                dropIf("settleMs", RecipeParser.DEFAULT_SETTLE)
                dropIf("optional", false)
                dropIf("scroll", false)
            }
            "verify" -> { dropIf("timeoutMs", RecipeParser.DEFAULT_FIND_TIMEOUT); dropIf("recentMs", 0) }
            "ifSeen" -> { dropIf("timeoutMs", RecipeParser.DEFAULT_OPTIONAL_TIMEOUT); dropIf("scroll", false) }
            "waitAppUpdated" -> dropIf("timeoutMs", RecipeParser.DEFAULT_UPDATE_TIMEOUT)
            "scroll" -> dropIf("direction", "down")
        }
    }

    // ── 쓰기: 짧은 객체/배열은 한 줄로 ──

    fun format(v: Any?): String = fmt(v, 0, 0)

    private fun fmt(v: Any?, indent: Int, lead: Int): String {
        val one = inline(v)
        if ((v !is JSONObject && v !is JSONArray) || indent + lead + one.length <= WIDTH) return one
        val pad = " ".repeat(indent + 2)
        val end = " ".repeat(indent)
        return when (v) {
            is JSONObject -> v.keys().asSequence().joinToString(",\n", "{\n", "\n$end}") { k ->
                val key = quote(k) + ": "
                pad + key + fmt(v.get(k), indent + 2, key.length)
            }
            is JSONArray -> (0 until v.length()).joinToString(",\n", "[\n", "\n$end]") { pad + fmt(v.get(it), indent + 2, 0) }
            else -> one
        }
    }

    private fun inline(v: Any?): String = when (v) {
        null, JSONObject.NULL -> "null"
        is JSONObject -> if (v.length() == 0) "{}" else v.keys().asSequence().joinToString(", ", "{ ", " }") { quote(it) + ": " + inline(v.get(it)) }
        is JSONArray -> (0 until v.length()).joinToString(", ", "[", "]") { inline(v.get(it)) }
        is String -> quote(v)
        is Double -> if (v % 1.0 == 0.0 && kotlin.math.abs(v) < 1e15) v.toLong().toString() else v.toString()
        else -> v.toString()
    }

    /** JSON 문자열. org.json과 달리 '/'는 그대로 둔다 (링크가 읽히게) */
    private fun quote(s: String): String = buildString {
        append('"')
        for (c in s) when {
            c == '"' -> append("\\\"")
            c == '\\' -> append("\\\\")
            c == '\n' -> append("\\n")
            c == '\r' -> append("\\r")
            c == '\t' -> append("\\t")
            c < ' ' -> append("\\u%04x".format(c.code))
            else -> append(c)
        }
        append('"')
    }
}
