package io.nyangmeong.smartroutine.ai

import android.content.Context
import io.nyangmeong.smartroutine.recipe.AiMode

/**
 * AI 복구 설정. 클라우드 API 키가 있으므로 일반 설정과 따로 "ai.xml"에 두고 백업에서 뺀다
 * (res/xml/backup_rules.xml, data_extraction_rules.xml).
 *
 * - 로컬: Gemma 4 E2B (files/models/). 파일이 있으면 쓴다
 * - 클라우드: Gemini Decisions API. 키를 넣으면 쓴다
 * - [Values.mode]: 기본 방식. 레시피마다 "ai"로 바꿀 수 있다 (Recipe.ai)
 */
object AiSettings {
    private const val PREFS = "ai"

    const val DEFAULT_CLOUD_MODEL = "gemini-decision-2"

    data class Values(
        /** 꺼져 있으면 요소를 못 찾았을 때 AI를 부르지 않고 바로 실패 */
        val enabled: Boolean,
        val apiKey: String,
        val cloudModel: String,
        /** 성공한 실행에서 AI가 찾은 것을 레시피 파일에 저장 */
        val autoImprove: Boolean,
        /** 클라우드에 스크린샷도 보낸다 (글자 없는 화면은 설정과 상관없이 보냄) */
        val sendScreenshot: Boolean,
        /** 기본 AI 방식 (OFF는 [enabled]로 대신하므로 AUTO/LOCAL/CLOUD만) */
        val mode: AiMode = AiMode.AUTO,
        /** AI가 누르지 않는 버튼 ([BlockedWords]). 고친 적 없으면 기본 목록 */
        val blocked: List<String> = BlockedWords.DEFAULT,
    ) {
        val cloudReady get() = enabled && apiKey.isNotBlank()
    }

    fun load(context: Context): Values {
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return Values(
            enabled = p.getBoolean("enabled", true),
            apiKey = p.getString("api_key", null).orEmpty(),
            cloudModel = p.getString("cloud_model", null)?.takeIf { it.isNotBlank() } ?: DEFAULT_CLOUD_MODEL,
            autoImprove = p.getBoolean("auto_improve", true),
            sendScreenshot = p.getBoolean("send_screenshot", false),
            mode = AiMode.of(p.getString("mode", null))?.takeIf { it != AiMode.OFF } ?: AiMode.AUTO,
            // 키가 없으면 기본 목록, 있으면(비운 것도) 사용자가 고친 목록
            blocked = if (p.contains("blocked_words")) BlockedWords.parse(p.getString("blocked_words", null).orEmpty()) else BlockedWords.DEFAULT,
        )
    }

    fun save(context: Context, v: Values) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean("enabled", v.enabled)
            .putString("api_key", v.apiKey.trim())
            .putString("cloud_model", v.cloudModel.trim())
            .putBoolean("auto_improve", v.autoImprove)
            .putBoolean("send_screenshot", v.sendScreenshot)
            .putString("mode", v.mode.key)
            .apply {
                // 기본 목록 그대로면 저장하지 않는다: 나중에 앱이 기본 목록을 늘리면 따라가게
                if (v.blocked == BlockedWords.DEFAULT) remove("blocked_words") else putString("blocked_words", BlockedWords.format(v.blocked))
            }
            .apply()
    }
}
