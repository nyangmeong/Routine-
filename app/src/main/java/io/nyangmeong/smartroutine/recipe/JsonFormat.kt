package io.nyangmeong.smartroutine.recipe

import org.json.JSONArray
import org.json.JSONObject

/** 레시피 파일 쓰기 형식: 짧은 객체·배열은 한 줄로, '/'는 그대로 (링크가 읽히게) */
object JsonFormat {
    private const val WIDTH = 110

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
