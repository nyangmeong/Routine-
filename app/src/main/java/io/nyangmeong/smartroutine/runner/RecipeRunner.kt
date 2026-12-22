package io.nyangmeong.smartroutine.runner

import io.nyangmeong.smartroutine.ai.GemmaLocal
import android.graphics.Bitmap
import io.nyangmeong.smartroutine.SrLog
import io.nyangmeong.smartroutine.ai.AiRecovery
import io.nyangmeong.smartroutine.ai.AiSettings
import io.nyangmeong.smartroutine.ai.Improvement
import io.nyangmeong.smartroutine.ai.RecipeImprover
import io.nyangmeong.smartroutine.recipe.Recipe
import org.json.JSONObject
import org.json.JSONArray
import io.nyangmeong.smartroutine.recipe.RecipeRepository
import io.nyangmeong.smartroutine.recipe.StateGraphStore
import io.nyangmeong.smartroutine.recipe.PathStore
import io.nyangmeong.smartroutine.recipe.ScreenHint
import io.nyangmeong.smartroutine.recipe.Selector
import io.nyangmeong.smartroutine.recipe.Step
import io.nyangmeong.smartroutine.screen.ScreenReader
import io.nyangmeong.smartroutine.screen.ScreenPrint
import io.nyangmeong.smartroutine.screen.ScreenSnapshot
import io.nyangmeong.smartroutine.screen.ScreenTracker
import io.nyangmeong.smartroutine.screen.UiElement
import io.nyangmeong.smartroutine.service.RoutineAccessibilityService
import io.nyangmeong.smartroutine.settings.AppSettings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * "누르기" 단계에서 요소를 못 찾았을 때 복구에 필요한 것들.
 * - [path]: 단계 위치 (레시피 개선 저장용), [nextStep]: 다음 단계 (AI가 상황을 이해하도록)
 * - [checkpoint]: 일시정지/사용자 전환 확인. 복구가 오래 걸려도 중단 버튼이 듣게 반복할 때마다 부른다
 * - [learn]: 알게 된 것을 쌓아 두면 실행이 성공했을 때 레시피에 저장된다
 */
class RecoveryContext(
    val service: RoutineAccessibilityService,
    val recipe: Recipe,
    val step: Step.Tap,
    val path: List<Int>,
    val nextStep: Step?,
    val note: (String) -> Unit,
    val checkpoint: suspend () -> Unit,
    val screenshot: suspend () -> Bitmap?,
    val learn: (Improvement) -> Unit,
    /** 지금 화면 이름 (화면 지문 기준, 모르면 null) */
    val screenName: () -> String? = { null },
    /** 레시피가 다루는 앱 (마지막으로 실행한 앱). AI는 이 앱이 앞에 있을 때만 누른다 */
    val expectedPackage: String? = null,
)

/** handled=true면 단계를 처리한 것(요소를 누름)으로 보고 다음 단계로 넘어간다. [message]는 로그·실패 이유에 쓴다 */
data class RecoveryOutcome(val handled: Boolean, val message: String)

fun interface StepRecovery {
    suspend fun recover(ctx: RecoveryContext): RecoveryOutcome
}

/**
 * 레시피를 단계별로 실행한다.
 * - 한 번에 하나만 실행 (루틴이 두 번 호출되거나 버튼을 연타해도 겹치지 않게)
 * - 성공/실패와 상관없이 마지막에 스크린샷 + 실행 로그를 저장하고 알림을 띄운다
 * - 실패하면 그 순간의 화면 덤프를 로그에 넣는다 → 레시피를 고칠 때 바로 쓸 수 있다
 * - 폰을 쓰는 중에 돌 수 있으므로 언제든 멈추거나 쉴 수 있다: 화면 팝업(‖ 일시정지 · ✕ 중지), 알림의 [중단],
 *   smartroutine://stop · pause · resume,
 *   그리고 사용자가 다른 앱으로 넘어가면 자동 중단 ([LEAVE_GRACE_MS] 이상 다른 앱이 앞에 있으면)
 * - 갇힘 방지: 같은 화면 맴돎 감지, 녹화 때와 다른 화면이면 일찍 복구로, 일시정지 최대 [MAX_PAUSE_MS],
 *   AI 복구는 한 실행에 [MAX_RECOVERIES]번까지 (AI 복구 안에도 시간 제한과 맴돎 감지가 있음)
 */
object RecipeRunner {
    private const val TAG = "Runner"
    private const val POLL_MS = 300L
    private const val MAX_SCROLLS = 12
    private const val LEAVE_GRACE_MS = 2_000L
    private const val MAX_PAUSE_MS = 10 * 60_000L
    private const val MAX_RECOVERIES = 3

    /** 녹화 때와 다른 화면이면 이만큼 찾아보고, 화면이 [STABLE_MS] 동안 그대로면 복구로 넘긴다 */
    private const val EARLY_GIVE_UP_MS = 5_000L
    private const val STABLE_MS = 2_000L

    /** 이 패키지가 앞에 와도 "사용자가 다른 앱으로 갔다"로 보지 않는다 (알림창 내리기, 우리 앱 토스트/알림) */
    private val IGNORED_FOREGROUND = setOf("com.android.systemui", "io.nyangmeong.smartroutine")

    private val running = AtomicBoolean(false)

    /** 요소를 못 찾았을 때의 복구. null이면 못 찾은 단계는 그대로 실패. */
    @Volatile
    var recovery: StepRecovery? = AiRecovery

    val isRunning get() = running.get()

    @Volatile
    private var job: Job? = null

    @Volatile
    private var stopReason: String? = null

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

    /** 실행을 시작한다. 이미 실행 중이면 false. */
    fun start(service: RoutineAccessibilityService, recipe: Recipe, source: String): Boolean {
        if (service.recorder.active) {
            SrLog.w(TAG, "start: 녹화 중이라 '${recipe.id}' 요청 무시 (source=$source)")
            return false
        }
        if (!running.compareAndSet(false, true)) {
            SrLog.w(TAG, "start: 이미 실행 중이라 '${recipe.id}' 요청 무시 (source=$source)")
            return false
        }
        SrLog.i(TAG, "start: '${recipe.id}' (${recipe.steps.size}단계), source=$source")
        stopReason = null
        paused = false
        currentService = service
        job = service.scope.launch {
            try {
                Notifier.running(service.applicationContext, recipe.name)
                if (AppSettings.load(service).showOverlay) {
                    service.overlay.show(
                        onTogglePause = { togglePause("화면 팝업 ‖/▶") ?: false },
                        onStop = { stop("화면 팝업 ✕") },
                    )
                }
                val pauseWatch = launch { watchPause(recipe.id) }
                try {
                    Execution(service, recipe, source).run()
                } finally {
                    pauseWatch.cancel()
                }
            } finally {
                paused = false
                currentService = null
                service.overlay.hide()
                Notifier.clearRunning(service.applicationContext)
                job = null
                running.set(false)
                // Gemma는 메모리를 약 3GB 쓰므로 실행이 끝나면 내려놓는다
                if (GemmaLocal.isLoaded) withContext(NonCancellable) { GemmaLocal.close() }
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

    private enum class Outcome(val label: String) { SUCCESS("성공"), FAILED("실패"), STOPPED("중단") }

    private open class StepFailed(message: String) : Exception(message)

    /** 사용자가 폰을 쓰기 시작해서 멈춘 경우. 실패와 구분해서 알린다. */
    private class Interrupted(message: String) : StepFailed(message)

    private class Execution(
        val service: RoutineAccessibilityService,
        val recipe: Recipe,
        val source: String,
    ) {
        val startedAt = System.currentTimeMillis()
        val ts = RunStorage.timestamp()
        val log = StringBuilder()
        var lastScreenshotAt = 0L

        /** 마지막으로 실행한 앱. 이 앱이 아닌 앱이 계속 앞에 있으면 사용자가 폰을 쓰는 것으로 보고 멈춘다 */
        var expectedPackage: String? = null
        var awaySince = 0L

        /** 실행 중에 화면에서 본 글자 → 마지막으로 본 시각. 금방 사라진 팝업을 확인할 때 쓴다 */
        val seenTexts = HashMap<String, Long>()

        /** AI 복구로 알게 된 것. 실행이 성공하면 레시피에 저장한다 */
        val improvements = mutableListOf<Improvement>()

        /**
         * 아직 맞는지 모르는 AI 결과. 뒤의 누르기·확인 단계가 AI 없이 요소를 찾으면 [improvements]로 옮긴다.
         * 마지막 단계를 AI가 고친 경우처럼 검증할 단계가 없으면 저장하지 않는다 (엉뚱한 버튼을 배우지 않게)
         */
        val pending = mutableListOf<Improvement>()
        var recoveries = 0

        /** 이번 실행에서 본 화면들과 바뀐 순서 (루프 찾기, 실행 로그) */
        val screens = ScreenTracker()

        /** 맨 위 단계마다 누르기 직전 화면 (AI 없이 찾은 누르기만). 성공하면 저장하고 경로 줄이기에 쓴다 */
        val stepScreens = arrayOfNulls<ScreenHint>(recipe.steps.size)

        /** 일시정지로 쉰 시간 합계 (경과 시간에서 뺀다) */
        var pausedTotal = 0L
        val timeFmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

        fun note(msg: String) {
            SrLog.d(TAG, "[${recipe.id}] $msg")
            log.append(timeFmt.format(Date())).append("  ").append(msg).append('\n')
        }

        suspend fun run() {
            note("실행 시작: ${recipe.name} (source=$source)")
            note("목표: ${recipe.goal}")
            var success = false
            var message: String
            try {
                if (!service.canReadScreen) {
                    throw StepFailed(
                        "시스템이 화면 읽기 권한을 주지 않음 (capabilities=${service.capabilities}). " +
                            "접근성 설정에서 SmartRoutine을 껐다 켜 보세요."
                    )
                }
                executeAll(recipe.steps, prefix = "", path = emptyList())
                success = true
                message = "완료 (${recipe.steps.size}단계, ${elapsedSec()}초" + (if (recoveries > 0) ", AI 복구 ${recoveries}회" else "") + ")"
                saveImprovements()
                recordGraph()
            } catch (e: CancellationException) {
                message = "중단됨: " + (stopReason ?: "접근성 서비스가 꺼졌을 수 있음")
                note(message)
                withContext(NonCancellable) { finish(Outcome.STOPPED, message) }
                throw e
            } catch (e: Interrupted) {
                message = "중단됨: ${e.message}"
                note(message)
                finish(Outcome.STOPPED, message)
                return
            } catch (e: StepFailed) {
                message = e.message ?: "실패"
            } catch (e: Exception) {
                SrLog.e(TAG, "[${recipe.id}] 예기치 못한 오류", e)
                message = "예기치 못한 오류: ${e.javaClass.simpleName}: ${e.message}"
            }
            if (!success) {
                if (improvements.size + pending.size > 0) note("실행이 실패해서 AI가 찾은 것 ${improvements.size + pending.size}개는 레시피에 저장하지 않음")
                note("실패: $message")
                note("── 실패 시점 화면 ──\n" + ScreenReader.snapshot(service).toDumpText())
            }
            finish(if (success) Outcome.SUCCESS else Outcome.FAILED, message)
        }

        private suspend fun finish(outcome: Outcome, message: String) {
            val success = outcome == Outcome.SUCCESS
            note("화면 이력 (${screens.transitions}번 바뀜): ${screens.summary()}")
            note("결과: ${outcome.label} — $message")
            service.overlay.hide() // 결과 스크린샷에 팝업이 찍히지 않게
            delay(300)
            val ctx = service.applicationContext
            val base = "${ts}_${recipe.id}"
            val png = captureScreenshot()?.let { RunStorage.savePng(ctx, "runs", "$base.png", it) }
            val txt = RunStorage.saveText(ctx, "runs", "$base.txt", log.toString())
            RunStorage.pruneRuns(ctx)
            val files = listOfNotNull(txt?.name, png?.name).joinToString(", ")
            RunStorage.saveLast(ctx, RunStorage.LastResult(recipe.id, success, message, System.currentTimeMillis(), files))
            val settings = AppSettings.load(ctx)
            val template = when (outcome) {
                Outcome.SUCCESS -> recipe.notify.success ?: settings.successText
                Outcome.FAILED -> recipe.notify.fail ?: settings.failText
                Outcome.STOPPED -> recipe.notify.stopped ?: settings.stoppedText
            }
            val title = AppSettings.render(template, recipe.name, recipe.id, elapsedSec(), message)
            note("결과 알림: '$title'")
            Notifier.runResult(ctx, success, title, message)
            SrLog.i(TAG, "[${recipe.id}] 종료: success=$success, $message, files=[$files]")
        }

        /** AI가 고친 단계 뒤의 단계가 정상으로 진행됐으니 AI 결과가 맞았다고 본다 */
        private fun confirmPending() {
            if (pending.isEmpty()) return
            note("AI 복구 뒤 단계가 정상 진행 → 찾은 것 ${pending.size}개 확정")
            improvements += pending
            pending.clear()
        }

        /** 성공한 실행에서 AI가 찾은 것을 레시피 파일에 반영하고 알린다 */
        private fun saveImprovements() {
            if (pending.isNotEmpty()) note("AI가 찾은 것 ${pending.size}개는 뒤에 확인할 단계가 없어 레시피에 저장하지 않음")
            if (improvements.isEmpty()) return
            val ctx = service.applicationContext
            if (!AiSettings.load(ctx).autoImprove) {
                note("레시피 자동 개선 꺼짐: AI가 찾은 것 ${improvements.size}개를 저장하지 않음")
                return
            }
            RecipeImprover.apply(ctx, recipe.id, improvements).fold(
                onSuccess = {
                    note("레시피 개선 저장:\n$it")
                    Notifier.info(ctx, "레시피를 고쳤습니다: ${recipe.name}", it)
                },
                onFailure = {
                    SrLog.e(TAG, "[${recipe.id}] 레시피 개선 저장 실패", it)
                    note("레시피 개선 저장 실패: ${it.message}")
                    Notifier.info(ctx, "레시피 개선 저장 실패: ${recipe.name}", it.message ?: it.javaClass.simpleName)
                },
            )
        }

        /**
         * 성공한 실행을 레시피의 상태 머신에 더한다 (화면 A에서 X를 누르니 화면 B).
         * 레시피는 바꾸지 않는다: 편집 화면의 [경로 최적화]에서 사용자가 확인하고 적용한다
         */
        private fun recordGraph() {
            val ctx = service.applicationContext
            val hints = stepScreens.toList()
            PathStore.save(ctx, recipe.id, recipe.steps, hints)
            runCatching {
                val src = RecipeRepository.source(ctx, recipe.id) ?: error("레시피 원본을 찾지 못함")
                val arr = JSONObject(src.json).getJSONArray("steps")
                check(arr.length() == recipe.steps.size) { "실행 중에 레시피 단계 수가 바뀜" }
                // 간선에 붙일 단계 JSON: 이번에 본 화면을 screen으로 (최적화로 끼워 넣을 때 녹화 때 화면 역할)
                val payload = (0 until arr.length()).map { k ->
                    hints[k]?.let { h -> JSONObject(arr.getJSONObject(k).toString()).put("screen", h.toJson()) }
                }
                val g = StateGraphStore.load(ctx, recipe.id)
                val added = g.record(recipe.steps, hints, payload, System.currentTimeMillis())
                StateGraphStore.save(ctx, recipe.id, g)
                val opt = g.optimize(recipe.steps, hints)
                note("상태 머신: 이동 ${added}개 더함 (화면 ${g.nodes.size}개, 이동 ${g.edges.size}개)" +
                    if (opt.changes.isNotEmpty()) " → 경로 최적화로 ${opt.removed}단계 줄일 수 있음 (편집 화면)" else "")
            }.onFailure {
                SrLog.e(TAG, "[${recipe.id}] 상태 머신 저장 실패", it)
                note("상태 머신 저장 실패: ${it.message}")
            }
        }

        /** [pkg] 앱이 앞으로 올 때까지 기다린다 (앱 실행·링크 열기 뒤) */
        private suspend fun awaitForeground(pkg: String, timeoutMs: Long, label: String) {
            var deadline = System.currentTimeMillis() + timeoutMs
            while (true) {
                deadline += waitIfPaused()
                val snap = ScreenReader.snapshot(service)
                val fg = snap.foregroundPackage
                if (fg == pkg) {
                    track(snap)
                    break
                }
                if (System.currentTimeMillis() > deadline) {
                    throw StepFailed("$label: ${timeoutMs}ms 안에 앱이 앞으로 오지 않음 (현재 화면: $fg)")
                }
                delay(POLL_MS)
            }
            note("앱이 화면에 올라옴")
            expectedPackage = pkg
            awaySince = 0L
            delay(500) // 첫 화면 그리기 여유
        }

        private suspend fun executeAll(steps: List<Step>, prefix: String, path: List<Int>) {
            steps.forEachIndexed { i, step ->
                waitIfPaused()
                note("── $prefix${i + 1}/${steps.size} ${step.label}")
                execute(step, "$prefix${i + 1}.", path + i, steps.getOrNull(i + 1))
            }
        }

        private suspend fun execute(step: Step, prefix: String, path: List<Int>, next: Step?) {
            when (step) {
                is Step.IfSeen -> {
                    val found = findWithRetry(step.target, step.timeoutMs, step.scroll)
                    if (found == null) {
                        note("조건 안 맞음: 블록 건너뜀")
                        return
                    }
                    note("조건 맞음: ${found.toLine()}")
                    executeAll(step.steps, prefix, path)
                }

                is Step.WaitAppUpdated -> {
                    val pm = service.packageManager
                    var deadline = System.currentTimeMillis() + step.timeoutMs
                    while (true) {
                        deadline += waitIfPaused()
                        val updatedAt = runCatching { pm.getPackageInfo(step.packageName, 0).lastUpdateTime }.getOrNull()
                        if (updatedAt != null && updatedAt >= startedAt) {
                            note("업데이트 설치 확인 (${elapsedSec()}초 경과)")
                            break
                        }
                        if (System.currentTimeMillis() > deadline) {
                            throw StepFailed("${step.label}: ${step.timeoutMs / 1000}초 안에 업데이트가 끝나지 않음")
                        }
                        delay(2_000)
                    }
                    delay(1_500) // 설치 직후 실행 준비 여유
                }

                is Step.Launch -> {
                    service.launchApp(step.packageName, step.fresh).onFailure { throw StepFailed("${step.label} 실패: ${it.message}") }
                    awaitForeground(step.packageName, step.timeoutMs, step.label)
                }

                is Step.Open -> {
                    val pkg = service.openUrl(step.url, step.packageName).getOrElse { throw StepFailed("${step.label} 실패: ${it.message}") }
                    awaitForeground(pkg, step.timeoutMs, step.label)
                }

                is Step.Tap -> {
                    val found = findWithRetry(step.target, step.timeoutMs, step.scroll, expected = if (step.optional) null else step.screen)
                    if (found == null) {
                        if (step.optional) {
                            note("선택 단계: 요소가 없어 건너뜀")
                            return
                        }
                        val r = tryRecovery(step, path, next)
                        if (r?.handled == true) {
                            recoveries++
                            delay(step.settleMs)
                            return
                        }
                        val why = wrongScreen?.let { "녹화 때와 다른 화면($it)에서 요소를 찾지 못함" } ?: "${step.timeoutMs}ms 안에 요소를 찾지 못함"
                        throw StepFailed("${step.label}: $why" + (r?.let { " — ${it.message}" } ?: ""))
                    }
                    note("찾음: ${found.toLine()}")
                    val now = screens.current?.print
                    step.screen?.let { h ->
                        if (now != null && !now.matches(h)) note("참고: 녹화 때 화면(${h.name})과 다름, 지금 ${now.name}")
                    }
                    if (path.size == 1 && now != null) stepScreens[path[0]] = now.hint()
                    if (!service.tap(found)) throw StepFailed("${step.label}: 누르기 실패")
                    confirmPending()
                    delay(step.settleMs)
                }

                is Step.Verify -> {
                    if (step.recentMs > 0) recentMatch(step.target, step.recentMs)?.let {
                        note("확인됨 (최근 ${step.recentMs}ms 안에 봄): $it")
                        confirmPending()
                        return
                    }
                    val found = findWithRetry(step.target, step.timeoutMs, scroll = false)
                    if (found != null) {
                        note("확인됨: ${found.toLine()}")
                        confirmPending()
                        return
                    }
                    if (step.recentMs > 0) recentMatch(step.target, step.recentMs)?.let {
                        note("확인됨 (최근 ${step.recentMs}ms 안에 봄): $it")
                        confirmPending()
                        return
                    }
                    throw StepFailed("${step.label}: ${step.timeoutMs}ms 안에 확인 요소가 나타나지 않음")
                }

                is Step.Wait -> delay(step.ms)

                is Step.Scroll -> {
                    if (!service.scroll(ScreenReader.snapshot(service).mainScrollable(), step.forward)) {
                        throw StepFailed("${step.label} 실패")
                    }
                    delay(600)
                }

                Step.Back -> if (!service.back()) throw StepFailed("뒤로가기 실패")
                Step.Home -> if (!service.home()) throw StepFailed("홈 이동 실패")

                Step.Screenshot -> {
                    val bmp = captureScreenshot() ?: throw StepFailed("스크린샷 실패")
                    val f = RunStorage.savePng(service.applicationContext, "runs", "${ts}_${recipe.id}_step.png", bmp)
                    note("스크린샷 저장: ${f?.name}")
                }
            }
        }

        /**
         * 요소가 나타날 때까지 [timeoutMs] 동안 반복해서 찾는다.
         * scroll=true면 못 찾을 때마다 아래로 넘긴다. 넘겨도 화면이 그대로면 끝에 닿은 것으로 보고 멈춘다.
         */
        /** 마지막 [findWithRetry]가 녹화 때와 다른 화면이라 일찍 그만뒀으면 그 화면 이름 */
        private var wrongScreen: String? = null

        private suspend fun findWithRetry(selector: Selector, timeoutMs: Long, scroll: Boolean, expected: ScreenHint? = null): UiElement? {
            wrongScreen = null
            val findStart = System.currentTimeMillis()
            var deadline = findStart + timeoutMs
            var lastPrint: ScreenPrint? = null
            var changedAt = findStart
            var scrolls = 0
            var reachedEnd = false
            var triedSwipe = false
            var lastSignature: String? = null
            var justScrolled = false
            while (true) {
                deadline += waitIfPaused()
                val snap = ScreenReader.snapshot(service)
                remember(snap)
                checkUserLeft(snap.foregroundPackage)
                track(snap, justScrolled)
                justScrolled = false
                snap.find(selector)?.let { return it }

                // 녹화 때와 다른 화면(액티비티·제목·선택된 탭이 다름)이 2초 넘게 그대로면 남은 시간을 기다리지 않고 복구로 넘긴다.
                // 스크롤로 찾는 중에는 끝에 닿을 때까지 기다린다
                if (expected != null && (!scroll || reachedEnd)) {
                    val p = ScreenPrint.of(snap)
                    val now = System.currentTimeMillis()
                    if (lastPrint?.sameScreen(p) != true) changedAt = now
                    lastPrint = p
                    if (now - findStart >= EARLY_GIVE_UP_MS && now - changedAt >= STABLE_MS && !p.matches(expected)) {
                        note("녹화 때 화면(${expected.name})이 아니고 그대로임: 지금 ${p.name} → 기다리지 않고 복구로")
                        wrongScreen = p.name
                        return null
                    }
                }

                if (System.currentTimeMillis() > deadline) {
                    note("못 찾음: $selector (현재 화면 ${snap.foregroundPackage}, 요소 ${snap.elements.size}개)")
                    return null
                }

                if (scroll && !reachedEnd && scrolls < MAX_SCROLLS) {
                    val signature = snap.meaningful().joinToString("|") { it.text + it.desc }
                    if (signature == lastSignature && !triedSwipe) {
                        // 접근성 스크롤이 true를 돌려줘도 화면이 안 바뀌는 앱이 있다. 끝으로 판단하기 전에 스와이프로 한 번 더 시도한다.
                        note("스크롤해도 화면이 그대로라 스와이프로 다시 시도")
                        triedSwipe = true
                        service.scroll(null, forward = true)
                        scrolls++
                        justScrolled = true
                        delay(600)
                        continue
                    } else if (signature == lastSignature) {
                        reachedEnd = true
                        note("스크롤 끝에 도달")
                    } else {
                        lastSignature = signature
                        service.scroll(snap.mainScrollable(), forward = true)
                        scrolls++
                        justScrolled = true
                        delay(600)
                        continue
                    }
                }
                delay(POLL_MS)
            }
        }

        /**
         * 일시정지 중이면 풀릴 때까지 기다리고, 쉰 시간(ms)을 돌려준다 (부르는 쪽은 제한 시간을 그만큼 늘린다).
         * 쉬는 동안 사용자가 다른 앱을 썼을 수 있으므로, 재개할 때 실행하던 앱을 다시 앞으로 가져온다.
         */
        private suspend fun waitIfPaused(): Long {
            if (!paused) return 0
            val from = System.currentTimeMillis()
            note("일시정지")
            while (paused) delay(200)
            val rested = System.currentTimeMillis() - from
            pausedTotal += rested
            awaySince = 0L
            note("재개 (${rested / 1000}초 쉼)")
            val pkg = expectedPackage ?: return rested
            val fg = ScreenReader.snapshot(service).foregroundPackage
            if (fg != pkg && fg !in IGNORED_FOREGROUND) {
                note("다른 앱($fg)이 앞에 있어 $pkg 을(를) 다시 앞으로 가져옴")
                service.launchApp(pkg, fresh = false)
                val until = System.currentTimeMillis() + 5_000
                while (System.currentTimeMillis() < until && ScreenReader.snapshot(service).foregroundPackage != pkg) delay(POLL_MS)
                delay(800)
            }
            return System.currentTimeMillis() - from
        }

        /**
         * 화면 지문으로 화면이 바뀌었는지 보고 로그에 남긴다. 같은 화면들을 3번 넘게 되풀이하면 갇힌 것으로 보고 실패.
         * (레시피는 앞으로만 가므로 정상 실행에서 A→B→A→B→A→B는 나오지 않는다)
         */
        private fun track(snap: ScreenSnapshot, scrolled: Boolean = false) {
            if (snap.foregroundPackage == null || snap.foregroundPackage in IGNORED_FOREGROUND) return
            val (prev, now) = screens.observe(snap, scrolled) ?: return
            note("화면: ${prev?.let { "S${it.no}" } ?: "시작"} → ${now.label}")
            screens.loop()?.let { cycle ->
                throw StepFailed("같은 화면을 계속 오가며 갇힘: ${cycle.joinToString(" → ") { it.label }} (3번 반복)")
            }
        }

        private fun remember(snap: ScreenSnapshot) {
            val now = System.currentTimeMillis()
            for (e in snap.elements) {
                if (e.text.isNotBlank()) seenTexts[e.text] = now
                if (e.desc.isNotBlank()) seenTexts[e.desc] = now
            }
        }

        /** 최근 [withinMs] 안에 화면이나 이벤트(토스트 등)에서 본 글자 중 [selector]에 맞는 것 */
        private fun recentMatch(selector: Selector, withinMs: Long): String? {
            val since = System.currentTimeMillis() - withinMs
            seenTexts.entries.firstOrNull { it.value >= since && selector.matchesText(it.key) }?.let { return "화면: ${it.key}" }
            service.eventTextsSince(since).firstOrNull { selector.matchesText(it.text) }?.let { return "이벤트(${it.pkg}): ${it.text}" }
            return null
        }

        /** 실행한 앱이 아닌 다른 앱이 [LEAVE_GRACE_MS] 넘게 앞에 있으면 사용자가 폰을 쓰는 것으로 보고 멈춘다 */
        private fun checkUserLeft(fg: String?) {
            val expected = expectedPackage ?: return
            if (fg == null || fg == expected || fg in IGNORED_FOREGROUND) {
                awaySince = 0L
                return
            }
            val now = System.currentTimeMillis()
            if (awaySince == 0L) {
                awaySince = now
                note("다른 앱이 앞에 옴: $fg (계속되면 중단)")
            } else if (now - awaySince > LEAVE_GRACE_MS) {
                throw Interrupted("다른 앱($fg)으로 전환됨. 폰을 쓰는 중이라 멈춤")
            }
        }

        private suspend fun tryRecovery(step: Step.Tap, path: List<Int>, next: Step?): RecoveryOutcome? {
            val r = recovery ?: return null
            if (recoveries >= MAX_RECOVERIES) {
                return RecoveryOutcome(false, "이번 실행에서 AI 복구를 이미 ${MAX_RECOVERIES}번 함. 레시피가 화면과 많이 달라 멈춤 (녹화로 다시 만들기 권장)")
            }
            val ctx = RecoveryContext(
                service = service,
                recipe = recipe,
                step = step,
                path = path,
                nextStep = next,
                note = ::note,
                checkpoint = {
                    waitIfPaused()
                    checkUserLeft(ScreenReader.snapshot(service).foregroundPackage)
                },
                screenshot = ::captureScreenshot,
                learn = { pending += it },
                screenName = { screens.current?.print?.name },
                expectedPackage = expectedPackage,
            )
            return try {
                r.recover(ctx).also { note("복구 ${if (it.handled) "성공" else "실패"}: ${it.message}") }
            } catch (e: CancellationException) {
                throw e
            } catch (e: StepFailed) {
                throw e // 사용자 전환으로 멈춤 등
            } catch (e: Exception) {
                SrLog.e(TAG, "복구 중 오류", e)
                note("복구 중 오류: ${e.javaClass.simpleName}: ${e.message}")
                RecoveryOutcome(false, "AI 복구 오류: ${e.message}")
            }
        }

        /** 스크린샷은 시스템이 1초에 1장으로 제한하므로 간격을 맞춰서 찍는다. */
        private suspend fun captureScreenshot(): Bitmap? {
            val wait = 1100 - (System.currentTimeMillis() - lastScreenshotAt)
            if (wait > 0) delay(wait)
            return service.screenshot().also { lastScreenshotAt = System.currentTimeMillis() }
        }

        private fun elapsedSec() = (System.currentTimeMillis() - startedAt - pausedTotal) / 1000
    }
}
