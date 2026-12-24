package io.nyangmeong.smartroutine.runner

import android.graphics.Bitmap
import io.nyangmeong.smartroutine.SrLog
import io.nyangmeong.smartroutine.ai.AiRecovery
import io.nyangmeong.smartroutine.ai.GemmaLocal
import io.nyangmeong.smartroutine.recipe.Machine
import io.nyangmeong.smartroutine.recipe.RecipeRepository
import io.nyangmeong.smartroutine.recipe.Selector
import io.nyangmeong.smartroutine.screen.ScreenSnapshot
import io.nyangmeong.smartroutine.service.RoutineAccessibilityService
import io.nyangmeong.smartroutine.settings.AppSettings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 목표 복구: 상태 머신의 길로 갈 수 없을 때 AI가 레시피 목표를 보고 직접 누르며 간다.
 * 상태 머신이 이어받을 수 있는 화면에 오면([takeover]) 멈추고 상태 머신에 맡긴다.
 *
 * - [reached]: 확인 글자가 화면이나 최근 이벤트에 나왔는지 (출석 완료 팝업처럼 2~3초만 뜨는 것 포함). 확인 단계가 없으면 null
 * - [acted]: AI의 행동과 그 전·후 화면 (상태 머신이 찾은 길을 배운다)
 */
class GoalContext(
    val service: RoutineAccessibilityService,
    val machine: Machine,
    /** 무엇 때문에 왔는지 (AI에게 주는 설명) */
    val situation: String,
    /** 성공하면 나와야 할 글자 (확인 단계). 없으면 AI가 "다 됐다"고 판단 */
    val verify: Selector?,
    /** 레시피 흐름 (이정표마다 했음/지금/남음). AI가 경로를 보고 지금 할 일을 정하게 */
    val flow: String,
    val note: (String) -> Unit,
    val checkpoint: suspend () -> Unit,
    val screenshot: suspend () -> Bitmap?,
    val reached: () -> String?,
    val expectedPackage: String? = null,
    /** AI가 "다 됐다"고 답해 끝낼 수 있는지 (검증할 글자가 없을 때. 지금은 안 씀: 나중에 설명만 있는 레시피용) */
    val allowDone: Boolean = false,
    /**
     * 상태 머신이 이어받을 수 있는지: 화면마다 부르고, 문구를 돌려주면 AI를 멈추고 [GoalOutcome.Resume]로 끝낸다.
     * [moved] = AI가 한 번이라도 행동했는지
     */
    val takeover: ((snap: ScreenSnapshot, moved: Boolean) -> String?)? = null,
    /** AI의 행동 하나 (누름: 글자, 뒤로: "back") 와 전·후 화면. 상태 머신이 찾은 길을 배울 때 쓴다 */
    val acted: (before: ScreenSnapshot, action: String, after: ScreenSnapshot) -> Unit = { _, _, _ -> },
)

sealed class GoalOutcome(val message: String) {
    /** 목표에 닿음. [taps] = 화면을 바꾼 AI 누르기 차례 */
    class Reached(message: String, val taps: List<String>) : GoalOutcome(message)

    /** 상태 머신이 이어받음 ([GoalContext.takeover]) */
    class Resume(message: String) : GoalOutcome(message)
    class Failed(message: String) : GoalOutcome(message)
}

interface GoalRecovery {
    suspend fun reachGoal(ctx: GoalContext): GoalOutcome
}

/**
 * 레시피(상태 머신)를 실행한다. 실행 자체는 [MachineExecution].
 * - 한 번에 하나만 실행 (루틴이 두 번 호출되거나 버튼을 연타해도 겹치지 않게)
 * - 성공/실패와 상관없이 마지막에 스크린샷 + 실행 로그를 저장하고 알림을 띄운다
 * - 실패하면 그 순간의 화면 덤프를 로그에 넣는다 → 레시피를 고칠 때 바로 쓸 수 있다
 * - 폰을 쓰는 중에 돌 수 있으므로 언제든 멈추거나 쉴 수 있다: 화면 팝업(‖ 일시정지 · ✕ 중단), 알림의 [중단],
 *   smartroutine://stop · pause · resume,
 *   그리고 사용자가 다른 앱으로 넘어가면 자동 중단 ([LEAVE_GRACE_MS] 이상 다른 앱이 앞에 있으면)
 * - 갇힘 방지: 같은 화면 맴돎 감지, 일시정지 최대 [MAX_PAUSE_MS] (AI 복구 횟수·시간 제한은 실행기와 AI 쪽에)
 */
object RecipeRunner {
    private const val TAG = RunBase.TAG
    private const val MAX_PAUSE_MS = 10 * 60_000L

    private val running = AtomicBoolean(false)

    /** 길이 없을 때의 AI 목표 복구. null이면 AI 없이 실패 */
    @Volatile
    var recovery: GoalRecovery? = AiRecovery

    val isRunning get() = running.get()

    @Volatile
    private var job: Job? = null

    @Volatile
    internal var stopReason: String? = null
        private set

    @Volatile
    private var currentService: RoutineAccessibilityService? = null

    /** 일시정지 중이면 단계 진행, 경과 시간, "다른 앱으로 전환" 자동 중단이 모두 멈춘다 */
    @Volatile
    var paused = false
        private set

    /** 일시정지/재개 전환. 실행 중이 아니면 null, 아니면 바뀐 뒤 일시정지 여부. */
    fun togglePause(reason: String): Boolean? = setPaused(!paused, reason)

    fun setPaused(value: Boolean, reason: String): Boolean? {
        val j = job
        if (j == null || !j.isActive) {
            SrLog.i(TAG, "setPaused($value): 실행 중인 레시피 없음 ($reason)")
            return null
        }
        if (paused != value) {
            paused = value
            SrLog.i(TAG, (if (value) "일시정지" else "재개") + ": $reason")
            currentService?.overlay?.setPaused(value)
        }
        return paused
    }

    /** 실행 중인 레시피를 멈춘다. 실행 중이 아니면 false. */
    fun stop(reason: String): Boolean {
        val j = job
        if (j == null || !j.isActive) {
            SrLog.i(TAG, "stop: 실행 중인 레시피 없음 ($reason)")
            return false
        }
        SrLog.i(TAG, "stop: $reason")
        stopReason = reason
        j.cancel(CancellationException(reason))
        return true
    }

    /** 레시피를 실행한다. 배운 것을 파일에 저장하도록 파일을 다시 찾는다. 이미 실행 중이면 false */
    fun start(service: RoutineAccessibilityService, m: Machine, source: String): Boolean {
        val src = RecipeRepository.machine(service, m.id)
            ?: RecipeRepository.MachineSource(m, null).also { SrLog.w(TAG, "start: '${m.id}' 파일을 다시 찾지 못해 저장 없이 실행") }
        return start(service, src, source)
    }

    /** 파일과 함께 실행한다. 이미 실행 중이면 false. */
    fun start(service: RoutineAccessibilityService, src: RecipeRepository.MachineSource, source: String): Boolean =
        launch(service, src.machine.id, src.machine.name, "상태 ${src.machine.allStates.size}개, 전이 ${src.machine.transitions.size}개", source) {
            MachineExecution(service, src, source)
        }

    private fun launch(service: RoutineAccessibilityService, id: String, name: String, size: String, source: String, make: () -> RunBase): Boolean {
        if (service.recorder.active) {
            SrLog.w(TAG, "start: 녹화 중이라 '$id' 요청 무시 (source=$source)")
            return false
        }
        if (!running.compareAndSet(false, true)) {
            SrLog.w(TAG, "start: 이미 실행 중이라 '$id' 요청 무시 (source=$source)")
            return false
        }
        SrLog.i(TAG, "start: '$id' ($size), source=$source")
        stopReason = null
        paused = false
        currentService = service
        job = service.scope.launch {
            try {
                // 실행 중 알림은 화면 팝업을 끈 때만 (중단 수단). 켜 두면 알림 트리거(모드 및 루틴)에
                // 레시피 이름이 든 알림이 하나 더 잡히지 않게 결과 알림만 남긴다 (사용자 요청)
                if (AppSettings.load(service).showOverlay) {
                    SrLog.d(TAG, "화면 팝업 표시 (실행 중 알림 없음)")
                    service.overlay.show(
                        onTogglePause = { togglePause("화면 팝업 ‖/▶") ?: false },
                        onStop = { stop("화면 팝업 ✕") },
                    )
                } else {
                    Notifier.running(service.applicationContext, name)
                }
                val pauseWatch = launch { watchPause(id) }
                try {
                    make().run()
                } finally {
                    pauseWatch.cancel()
                }
            } finally {
                paused = false
                currentService = null
                service.overlay.hide()
                Notifier.clearRunning(service.applicationContext)
                job = null
                // Gemma는 메모리를 약 3GB 쓰므로 실행이 끝나면 내려놓는다. 실행 표시를 풀기 전에:
                // 풀고 나서 닫으면 바로 시작한 다음 실행이 불러 둔 엔진을 닫을 수 있다
                if (GemmaLocal.isLoaded) withContext(NonCancellable) { GemmaLocal.close() }
                running.set(false)
            }
        }
        return true
    }

    /** 일시정지가 [MAX_PAUSE_MS] 넘게 계속되면 중단한다 (일시정지한 채 잊어버린 경우) */
    private suspend fun watchPause(id: String) {
        var pausedFor = 0L
        while (true) {
            delay(1_000)
            if (paused) {
                pausedFor += 1_000
                if (pausedFor > MAX_PAUSE_MS) {
                    SrLog.w(TAG, "[$id] 일시정지 ${MAX_PAUSE_MS / 60_000}분 초과")
                    stop("일시정지가 ${MAX_PAUSE_MS / 60_000}분 넘게 계속됨")
                    return
                }
                continue
            }
            pausedFor = 0
        }
    }
}
