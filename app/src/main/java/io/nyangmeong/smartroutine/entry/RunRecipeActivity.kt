package io.nyangmeong.smartroutine.entry

import android.app.Activity
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import io.nyangmeong.smartroutine.SrLog
import io.nyangmeong.smartroutine.recipe.RecipeRepository
import io.nyangmeong.smartroutine.runner.Notifier
import io.nyangmeong.smartroutine.runner.RecipeRunner
import io.nyangmeong.smartroutine.screen.ScreenDumper
import io.nyangmeong.smartroutine.service.RoutineAccessibilityService

/**
 * 외부 실행 입구 (화면에 아무것도 안 그리는 투명 액티비티).
 *
 *   smartroutine://run/<레시피 id>   레시피 실행
 *   smartroutine://run/<레시피 id>?engine=v3   상태 머신으로 실행 (v2 레시피는 바꿔서, 파일은 그대로. 시험용)
 *   smartroutine://dump?delay=5      N초 뒤 화면 덤프
 *   smartroutine://stop              실행 중인 레시피 중단
 *   smartroutine://pause / resume    일시정지 / 재개
 *   smartroutine://record/start|save|cancel   녹화 시작 / 저장 / 취소
 *
 * 호출 경로: 앱 바로가기(모드 및 루틴/런처) · 딥링크 · adb
 *   adb shell am start -a android.intent.action.VIEW -d "smartroutine://run/settings_test"
 *
 * 실제 작업은 접근성 서비스에서 돌고, 이 액티비티는 요청만 넘기고 즉시 닫힌다.
 * (windowNoDisplay 테마는 onResume 전에 finish()하지 않으면 크래시가 나므로 onCreate에서 끝낸다)
 */
class RunRecipeActivity : Activity() {
    companion object {
        private const val TAG = "Entry"
        const val SCHEME = "smartroutine"
        fun runUri(recipeId: String): Uri = Uri.parse("$SCHEME://run/$recipeId")
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        try {
            handle(intent?.data)
        } catch (e: Exception) {
            SrLog.e(TAG, "요청 처리 중 오류: ${intent?.data}", e)
            fail("요청 처리 오류", e.message ?: e.javaClass.simpleName)
        } finally {
            finish()
        }
    }

    private fun handle(uri: Uri?) {
        SrLog.i(TAG, "요청 수신: $uri (caller=$referrer)")
        if (uri == null || uri.scheme != SCHEME) {
            fail("잘못된 요청", "지원하지 않는 주소: $uri")
            return
        }

        if (uri.host == "stop") {
            val stopped = RecipeRunner.stop("링크로 중단 (${referrer ?: "알 수 없음"})")
            Toast.makeText(this, if (stopped) "SmartRoutine 중단" else "실행 중인 작업 없음", Toast.LENGTH_SHORT).show()
            return
        }

        if (uri.host == "pause" || uri.host == "resume") {
            val r = RecipeRunner.setPaused(uri.host == "pause", "링크 (${referrer ?: "알 수 없음"})")
            Toast.makeText(this, when (r) { null -> "실행 중인 작업 없음"; true -> "SmartRoutine 일시정지"; false -> "SmartRoutine 재개" }, Toast.LENGTH_SHORT).show()
            return
        }

        val service = RoutineAccessibilityService.instance
        if (service == null) {
            val inSettings = RoutineAccessibilityService.isEnabledInSettings(this)
            SrLog.w(TAG, "접근성 서비스 미연결 (설정 켜짐=$inSettings)")
            fail(
                "접근성 서비스가 꺼져 있음",
                if (inSettings) "설정에는 켜져 있지만 연결되지 않았습니다. 접근성 설정에서 껐다 켜 주세요."
                else "설정 > 접근성 > 설치된 앱 > SmartRoutine 을 켜 주세요."
            )
            return
        }

        when (uri.host) {
            "run" -> {
                val id = uri.pathSegments.firstOrNull()
                if (id.isNullOrBlank()) {
                    fail("레시피 id 없음", "형식: smartroutine://run/<레시피 id>")
                    return
                }
                if (uri.getQueryParameter("engine") == "v3") {
                    val conv = RecipeRepository.machine(this, id)
                    if (conv == null) {
                        fail("레시피 없음", "'$id' 레시피를 찾지 못했습니다.")
                        return
                    }
                    val m = conv.machine
                    if (!RecipeRunner.start(service, conv, source = "entry:$referrer")) {
                        fail("이미 실행 중", "다른 레시피가 실행 중이라 '${m.name}' 요청을 건너뜁니다.")
                        return
                    }
                    Toast.makeText(this, "${m.name} 실행 (상태 머신)", Toast.LENGTH_SHORT).show()
                    return
                }
                val recipe = RecipeRepository.find(this, id)
                if (recipe == null) {
                    fail("레시피 없음", "'$id' 레시피를 찾지 못했습니다.")
                    return
                }
                if (!RecipeRunner.start(service, recipe, source = "entry:$referrer")) {
                    fail("이미 실행 중", "다른 레시피가 실행 중이라 '${recipe.name}' 요청을 건너뜁니다.")
                    return
                }
                Toast.makeText(this, "${recipe.name} 실행", Toast.LENGTH_SHORT).show()
            }

            "record" -> {
                val rec = service.recorder
                when (val cmd = uri.pathSegments.firstOrNull() ?: "start") {
                    "start" -> rec.start().fold(
                        onSuccess = { Toast.makeText(this, "녹화 시작: 앱을 열고 평소처럼 누르세요. 끝나면 ✓", Toast.LENGTH_LONG).show() },
                        onFailure = { fail("녹화 시작 실패", it.message ?: "") },
                    )
                    "save" -> if (rec.active) rec.save() else fail("녹화 중 아님", "저장할 녹화가 없습니다.")
                    "cancel" -> rec.cancel()
                    else -> fail("잘못된 요청", "record/$cmd (start, save, cancel 중 하나)")
                }
            }

            "dump" -> {
                val delay = uri.getQueryParameter("delay")?.toIntOrNull()?.coerceIn(0, 60) ?: 5
                ScreenDumper.dumpAfter(service, delay)
                Toast.makeText(this, "${delay}초 뒤 화면 덤프", Toast.LENGTH_SHORT).show()
            }

            else -> fail("잘못된 요청", "알 수 없는 명령: ${uri.host}")
        }
    }

    private fun fail(title: String, message: String) {
        SrLog.w(TAG, "$title: $message")
        Toast.makeText(this, "$title: $message", Toast.LENGTH_LONG).show()
        Notifier.info(this, title, message)
    }
}
