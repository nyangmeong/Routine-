package io.nyangmeong.smartroutine.ai

import android.graphics.Bitmap
import android.util.Base64
import io.nyangmeong.smartroutine.SrLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * 클라우드 "결정 모델" 호출. 글을 생성하지 않고 정해진 선택지마다 확률을 매긴다.
 * 로컬은 [GemmaLocal] (답 형식을 정규식으로 강제).
 */

/** 선택지 하나. [key]는 응답에서 돌아오는 이름 (예: "e12", "obstacle") */
data class Choice(val key: String, val description: String)

/** 고른 선택지, 그 확률, 전체 확률표 */
data class ChoiceAnswer(val selected: String, val probability: Float, val probabilities: Map<String, Float>) {
    fun top(n: Int, names: Map<String, String> = emptyMap()) = probabilities.entries.sortedByDescending { it.value }.take(n)
        .joinToString(", ") { "${names[it.key] ?: it.key}=${"%.2f".format(it.value)}" }
}

class AiException(message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * 클라우드 결정 모델: Gemini Decisions API (POST v1beta/decisions).
 * 질문 여러 개를 한 번에 묻고(입력은 한 번만 과금), 스크린샷도 같이 볼 수 있다.
 */
object CloudDecider {
    private const val TAG = "AiCloud"
    private const val URL_DECISIONS = "https://generativelanguage.googleapis.com/v1beta/decisions"

    data class Question(val id: String, val instructions: String, val choices: List<Choice>)

    /** 질문 id → 답. 실패하면 [AiException] (메시지는 사용자에게 그대로 보여줄 수 있게) */
    suspend fun decide(settings: AiSettings.Values, text: String, image: Bitmap?, questions: List<Question>): Map<String, ChoiceAnswer> {
        if (settings.apiKey.isBlank()) throw AiException("클라우드 API 키가 없음")
        val input = JSONArray().put(JSONObject().put("type", "text").put("text", text))
        if (image != null) {
            input.put(
                JSONObject().put("type", "image").put("mime_type", "image/jpeg").put("resolution", "low")
                    .put("data", Base64.encodeToString(jpeg(image), Base64.NO_WRAP))
            )
        }
        val qs = JSONObject()
        for (q in questions) {
            val criteria = JSONObject()
            q.choices.forEach { criteria.put(it.key, it.description) }
            qs.put(q.id, JSONObject().put("type", "choice").put("instructions", q.instructions).put("criteria", criteria))
        }
        val body = JSONObject().put("model", settings.cloudModel).put("input", input).put("questions", qs).toString()

        val t0 = System.currentTimeMillis()
        val (code, resp) = runInterruptible(Dispatchers.IO) { post(settings.apiKey, body) }
        SrLog.i(TAG, "decisions: HTTP $code, ${System.currentTimeMillis() - t0}ms, 요청 ${body.length}자, 이미지=${image != null}")
        if (code !in 200..299) throw AiException(httpError(code, resp))

        val o = JSONObject(resp)
        o.optJSONObject("prompt_feedback")?.optString("block_reason")?.takeIf { it.isNotBlank() }?.let {
            throw AiException("클라우드가 입력을 거부함 ($it)")
        }
        val answers = o.optJSONObject("answers") ?: throw AiException("응답에 answers 없음")
        return questions.associate { q ->
            val a = answers.optJSONObject(q.id) ?: throw AiException("응답에 '${q.id}' 답 없음")
            val probs = HashMap<String, Float>()
            a.optJSONObject("probabilities")?.let { p -> p.keys().forEach { k -> probs[k] = p.getDouble(k).toFloat() } }
            val sel = a.getString("choice")
            q.id to ChoiceAnswer(sel, probs[sel] ?: a.optDouble("confidence", 0.0).toFloat(), probs)
        }
    }

    private fun post(key: String, body: String): Pair<Int, String> {
        val c = URL(URL_DECISIONS).openConnection() as HttpURLConnection
        try {
            c.requestMethod = "POST"
            c.connectTimeout = 10_000
            c.readTimeout = 30_000
            c.doOutput = true
            c.setRequestProperty("Content-Type", "application/json")
            c.setRequestProperty("x-goog-api-key", key)
            c.outputStream.use { it.write(body.toByteArray()) }
            val code = c.responseCode
            val text = (if (code in 200..299) c.inputStream else c.errorStream)?.bufferedReader()?.use { it.readText() }.orEmpty()
            return code to text
        } catch (e: IOException) {
            throw AiException("클라우드 연결 실패: ${e.message}", e)
        } finally {
            c.disconnect()
        }
    }

    private fun httpError(code: Int, resp: String): String {
        val msg = runCatching { JSONObject(resp).getJSONObject("error").getString("message") }.getOrNull() ?: resp.take(200)
        return when (code) {
            400 -> "클라우드 요청 오류 (400): $msg"
            401, 403 -> "API 키가 잘못됐거나 권한 없음 ($code): $msg"
            404 -> "모델이나 주소를 찾지 못함 (404): $msg"
            429 -> "클라우드 사용량 한도 초과 (429). 잠시 뒤 다시 시도"
            else -> "클라우드 오류 ($code): $msg"
        }
    }

    /** 긴 변 1024px 이하 JPEG (resolution=low라 이 이상은 의미 없음) */
    private fun jpeg(src: Bitmap): ByteArray {
        val scale = 1024f / maxOf(src.width, src.height)
        val bmp = if (scale < 1f) Bitmap.createScaledBitmap(src, (src.width * scale).toInt(), (src.height * scale).toInt(), true) else src
        return ByteArrayOutputStream().use { bmp.compress(Bitmap.CompressFormat.JPEG, 70, it); it.toByteArray() }
    }
}
