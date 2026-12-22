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
    private const val K_MAX_RUN = "max_run_sec"

    const val DEFAULT_SUCCESS = "{name} 완료"
    const val DEFAULT_FAIL = "{name} 실패"
    const val DEFAULT_STOPPED = "{name} 중단"

    /** 레시피 전체 제한 시간 기본값. 업데이트 설치 대기(기본 180초)가 들어가도 넘지 않게 */
    const val DEFAULT_MAX_RUN_SEC = 300

    data class Values(
        val successText: String,
        val failText: String,
        val stoppedText: String,
        val showOverlay: Boolean,
        /** 레시피가 이 시간(초, 일시정지 제외)을 넘기면 갇힌 것으로 보고 실패 처리 */
        val maxRunSec: Int = DEFAULT_MAX_RUN_SEC,
    )

    fun load(context: Context): Values {
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return Values(
            successText = p.getString(K_SUCCESS, null)?.takeIf { it.isNotBlank() } ?: DEFAULT_SUCCESS,
            failText = p.getString(K_FAIL, null)?.takeIf { it.isNotBlank() } ?: DEFAULT_FAIL,
            stoppedText = p.getString(K_STOPPED, null)?.takeIf { it.isNotBlank() } ?: DEFAULT_STOPPED,
            showOverlay = p.getBoolean(K_OVERLAY, true),
            maxRunSec = p.getInt(K_MAX_RUN, DEFAULT_MAX_RUN_SEC),
        )
    }

    fun save(context: Context, v: Values) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(K_SUCCESS, v.successText.trim())
            .putString(K_FAIL, v.failText.trim())
            .putString(K_STOPPED, v.stoppedText.trim())
            .putBoolean(K_OVERLAY, v.showOverlay)
            .putInt(K_MAX_RUN, v.maxRunSec.coerceAtLeast(10))
            .apply()
    }

    fun render(template: String, name: String, id: String, sec: Long, message: String): String =
        template.replace("{name}", name).replace("{id}", id).replace("{sec}", sec.toString()).replace("{message}", message)
}
