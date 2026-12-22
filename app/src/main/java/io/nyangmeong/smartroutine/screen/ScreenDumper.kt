package io.nyangmeong.smartroutine.screen

import io.nyangmeong.smartroutine.SrLog
import io.nyangmeong.smartroutine.runner.Notifier
import io.nyangmeong.smartroutine.runner.RunStorage
import io.nyangmeong.smartroutine.service.RoutineAccessibilityService
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * 레시피 작성 도우미: N초 뒤 현재 화면의 요소 목록을 파일과 logcat에 남긴다.
 * 사용법: 메인 화면에서 "5초 뒤 화면 덤프" → 갤럭시 스토어로 이동 → 결과 파일에서 버튼 텍스트/id 확인
 */
object ScreenDumper {
    private const val TAG = "Dump"

    fun dumpAfter(service: RoutineAccessibilityService, delaySec: Int) {
        SrLog.i(TAG, "dumpAfter: ${delaySec}초 뒤 화면 덤프 예약")
        service.scope.launch {
            delay(delaySec * 1000L)
            val snap = ScreenReader.snapshot(service)
            val text = snap.toDumpText()
            text.lineSequence().forEach { SrLog.d(TAG, it) }
            val name = "${RunStorage.timestamp()}_${snap.foregroundPackage ?: "unknown"}.txt"
            val f = RunStorage.saveText(service.applicationContext, "dumps", name, text)
            val msg = if (f != null) "${snap.meaningful().size}개 요소 → dumps/$name" else "파일 저장 실패 (logcat에는 남음)"
            SrLog.i(TAG, "덤프 완료: ${snap.foregroundPackage}, $msg")
            Notifier.info(service.applicationContext, "화면 덤프: ${snap.foregroundPackage}", msg)
        }
    }
}
