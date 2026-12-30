package io.nyangmeong.smartroutine.settings

import android.content.Context

/**
 * 앱 설정 (메인 화면에서 바꿈).
 *
 * 결과 알림 문구는 모드 및 루틴의 "알림 트리거(앱 + 키워드)"로 다음 루틴을 이어서 실행할 때 쓴다.
 * 그래서 알림 제목을 이 문구 그대로 쓰고, 자세한 내용(단계 수, 걸린 시간, 실패 이유)은 본문에 넣는다.
 * 레시피 JSON의 "notify"가 있으면 그 레시피는 그 문구를 쓴다.
 *
 * 문구 안의 치환자: {name} 레시피 이름, {id} 레시피 id, {sec} 걸린 초, {message} 결과 설명
 */
object AppSettings {
    private const val PREFS = "settings"
    private const val K_SUCCESS = "notify_success"
    private const val K_FAIL = "notify_fail"
    private const val K_STOPPED = "notify_stopped"
    private const val K_OVERLAY = "show_overlay"

    const val DEFAULT_SUCCESS = "{name} 완료"
    const val DEFAULT_FAIL = "{name} 실패"
    const val DEFAULT_STOPPED = "{name} 중단"

    data class Values(
        val successText: String,
        val failText: String,
        val stoppedText: String,
        val showOverlay: Boolean,
    )

    fun load(context: Context): Values {
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return Values(
            successText = p.getString(K_SUCCESS, null)?.takeIf { it.isNotBlank() } ?: DEFAULT_SUCCESS,
            failText = p.getString(K_FAIL, null)?.takeIf { it.isNotBlank() } ?: DEFAULT_FAIL,
            stoppedText = p.getString(K_STOPPED, null)?.takeIf { it.isNotBlank() } ?: DEFAULT_STOPPED,
            showOverlay = p.getBoolean(K_OVERLAY, true),
        )
    }

    fun save(context: Context, v: Values) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(K_SUCCESS, v.successText.trim())
            .putString(K_FAIL, v.failText.trim())
            .putString(K_STOPPED, v.stoppedText.trim())
            .putBoolean(K_OVERLAY, v.showOverlay)
            .remove("auto_shorten") // 예전 경로 자동 줄이기 (상태 머신 + 직접 적용으로 바꿈)
            .remove("max_run_sec") // 예전 전체 제한 시간 설정
            .apply()
    }

    private const val K_RECORD_TOUCH = "record_touch"

    /** 녹화 때 손가락 터치를 직접 감지 (Android 13+, 시험 기능). 기본 켬 */
    fun recordTouch(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(K_RECORD_TOUCH, true)

    fun setRecordTouch(context: Context, on: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(K_RECORD_TOUCH, on).apply()
    }

    fun render(template: String, name: String, id: String, sec: Long, message: String): String =
        template.replace("{name}", name).replace("{id}", id).replace("{sec}", sec.toString()).replace("{message}", message)
}
