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
import io.nyangmeong.smartroutine.recipe.RecipeParser
import io.nyangmeong.smartroutine.recipe.RecipeRepository
import io.nyangmeong.smartroutine.recipe.StateGraph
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
    /**
     * AI 복구가 이 단계 대신 [target]을 [screen] 화면에서 눌렀음. 뒤 단계가 AI 없이 진행되면 확정돼
     * 상태 머신에 그 단계의 누르기로 들어간다 (레시피 저장과 같은 기준)
     */
    val aiTapped: (screen: ScreenHint, target: Selector) -> Unit = { _, _ -> },
)

/** handled=true면 단계를 처리한 것(요소를 누름)으로 보고 다음 단계로 넘어간다. [message]는 로그·실패 이유에 쓴다 */
data class RecoveryOutcome(val handled: Boolean, val message: String)

/**
 * 목표 복구: 레시피대로 했는데 목표대로 안 될 때 AI가 레시피 목표를 보고 직접 누르며 간다.
 * 1. 확인 단계 글자가 안 나옴 (예: 월요일 이벤트 동의가 먼저 떠서 출석 화면에 남음) → 목표에 닿을 때까지
 * 2. 누를 요소를 못 찾고 한 번 고치기(AI 복구)도 실패 → 목표에 닿거나, **레시피의 뒤 단계 요소가 보이면 그 단계로 복귀**
 *
 * - [reached]: 확인 글자가 화면이나 최근 이벤트에 나왔는지 (출석 완료 팝업처럼 2~3초만 뜨는 것 포함). 확인 단계가 없으면 null
 * - [resume]: 보이면 레시피로 돌아갈 단계들 (단계 번호, 찾기 조건)
 * - [moved]: AI가 누른 것과 그 전·후 화면 (상태 머신에 넣는다)
 */
class GoalContext(
    val service: RoutineAccessibilityService,
    val recipe: Recipe,
    /** 무엇 때문에 왔는지 (AI에게 주는 설명) */
    val situation: String,
    /** 성공하면 나와야 할 글자 (확인 단계). 없으면 AI가 "다 됐다"고 판단 */
    val verify: Selector?,
    /** 레시피 흐름 (단계마다 했음/지금 막힘/남음). AI가 경로를 보고 지금 할 일을 정하게 */
    val flow: String,
    val resume: List<ResumePoint>,
    val note: (String) -> Unit,
    val checkpoint: suspend () -> Unit,
    val screenshot: suspend () -> Bitmap?,
    val reached: () -> String?,
    val moved: (before: ScreenHint, label: String, after: ScreenHint) -> Unit,
    val expectedPackage: String? = null,
    /** AI가 "다 됐다"고 답해 끝낼 수 있는지 (검증할 글자가 없을 때. 지금은 안 씀: 나중에 설명만 있는 레시피용) */
    val allowDone: Boolean = false,
    /**
     * 상태 머신(v3)이 이어받을 수 있는지: 화면마다 부르고, 문구를 돌려주면 AI를 멈추고 [GoalOutcome.Resume](index -1)로 끝낸다.
     * [moved] = AI가 한 번이라도 행동했는지
     */
    val takeover: ((snap: ScreenSnapshot, moved: Boolean) -> String?)? = null,
    /** AI의 행동 하나 (누름: 글자, 뒤로: "back") 와 전·후 화면. 상태 머신이 찾은 길을 배울 때 쓴다 */
    val acted: (before: ScreenSnapshot, action: String, after: ScreenSnapshot) -> Unit = { _, _, _ -> },
)

/**
 * 목표 복구 중에 돌아올 수 있는 레시피 단계 (맨 위 누르기).
 * [ahead]=막힌 단계와 그 뒤: 요소가 보이면 바로, AI가 한 번이라도 움직인 뒤 화면이 [screen]과 같아도 돌아온다.
 * 앞 단계(ahead=false): 시작할 때 없던 요소가 새로 나타나면 돌아온다 (월요일 동의 뒤 '출석체크하기'가 다시 보임 → 다시 누름)
 */
class ResumePoint(val index: Int, val target: Selector, val screen: ScreenHint?, val ahead: Boolean)

sealed class GoalOutcome(val message: String) {
    /** 목표에 닿음. [taps] = 화면을 바꾼 AI 누르기 차례 */
    class Reached(message: String, val taps: List<String>) : GoalOutcome(message)

    /** 레시피 [index]단계의 요소가 보여 레시피로 돌아감 */
    class Resume(message: String, val index: Int, val taps: List<String>) : GoalOutcome(message)
    class Failed(message: String) : GoalOutcome(message)
}

interface StepRecovery {
    suspend fun recover(ctx: RecoveryContext): RecoveryOutcome

    suspend fun reachGoal(ctx: GoalContext): GoalOutcome = GoalOutcome.Failed("목표 복구를 지원하지 않음")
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
    private const val TAG = RunBase.TAG
    private const val MAX_PAUSE_MS = 10 * 60_000L
    private const val MAX_RECOVERIES = 3

    private val running = AtomicBoolean(false)

    /** 요소를 못 찾았을 때의 복구. null이면 못 찾은 단계는 그대로 실패. */
    @Volatile
    var recovery: StepRecovery? = AiRecovery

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

    /**
     * 레시피를 실행한다. 이미 실행 중이면 false.
     * v3 파일([Recipe.machine])이면 상태 머신으로(배운 것을 그 파일에 저장하도록 파일과 함께), v2면 단계 실행
     */
    fun start(service: RoutineAccessibilityService, recipe: Recipe, source: String): Boolean {
        recipe.machine?.let { m ->
            val src = RecipeRepository.machine(service, recipe.id)?.takeIf { it.isV3 }
                ?: RecipeRepository.MachineSource(m, emptyList(), null, true).also { SrLog.w(TAG, "start: '${m.id}' v3 파일을 다시 찾지 못해 저장 없이 실행") }
            return start(service, src, source)
        }
        return launch(service, recipe.id, recipe.name, "${recipe.steps.size}단계", source) { Execution(service, recipe, source) }
    }

    /** 상태 머신(v3)을 실행한다. 이미 실행 중이면 false. */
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
                Notifier.running(service.applicationContext, name)
                if (AppSettings.load(service).showOverlay) {
                    service.overlay.show(
                        onTogglePause = { togglePause("화면 팝업 ‖/▶") ?: false },
                        onStop = { stop("화면 팝업 ✕") },
                    )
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

    /** 목표 복구가 레시피의 [index]번째 맨 위 단계로 돌아가거나(복귀), 끝으로 건너뛸 때 (index = 단계 수) */
    private class JumpTo(val index: Int) : Exception("${index + 1}단계로")

    private class Execution(
        service: RoutineAccessibilityService,
        val recipe: Recipe,
        source: String,
    ) : RunBase(service, recipe.id, recipe.name, recipe.notify, source) {
        override fun intro() = note("목표: ${recipe.goal}")

        override suspend fun body(): String {
            executeAll(recipe.steps, prefix = "", path = emptyList())
            return "완료 (${recipe.steps.size}단계, ${elapsedSec()}초" + (if (recoveries > 0) ", AI 복구 ${recoveries}회" else "") + ")"
        }

        override fun afterSuccess() {
            saveScreens() // 레시피 파일이 개선으로 바뀌기(단계가 늘 수 있음) 전에 이번 실행의 단계 위치로
            saveImprovements()
            noteGraph()
        }

        override fun afterFailure() {
            if (improvements.size + pending.size > 0) note("실행이 실패해서 AI가 찾은 것 ${improvements.size + pending.size}개는 레시피에 저장하지 않음")
        }

        /** AI 복구로 알게 된 것. 실행이 성공하면 레시피에 저장한다 */
        val improvements = mutableListOf<Improvement>()

        /**
         * 아직 맞는지 모르는 AI 결과. 뒤의 누르기·확인 단계가 AI 없이 요소를 찾으면 [improvements]로 옮긴다.
         * 마지막 단계를 AI가 고친 경우처럼 검증할 단계가 없으면 저장하지 않는다 (엉뚱한 버튼을 배우지 않게)
         */
        val pending = mutableListOf<Improvement>()
        var recoveries = 0

        /**
         * 단계마다(조건 블록 안 포함) 실제로 본 화면: 누르기는 누르기 직전, 확인은 확인을 시작할 때.
         * 성공하면 레시피의 `screen`에 적는다. 상태 머신은 레시피 JSON에서 그리므로 이것이 상태 머신을 고친다
         */
        val seen = mutableMapOf<List<Int>, ScreenHint>()

        /** AI가 대신 누른 단계의 화면. 뒤 단계가 AI 없이 진행돼 확인되면 [seen]으로 옮긴다 */
        val pendingAiSeen = mutableMapOf<List<Int>, ScreenHint>()

        /** 목표 복구에서 AI가 누르며 본 이동 (전 화면, 누른 글자, 뒤 화면). 배운 블록의 단계 화면이 된다 */
        val moves = mutableListOf<Triple<ScreenHint, String, ScreenHint>>()

        /** AI가 고친 단계 뒤의 단계가 정상으로 진행됐으니 AI 결과가 맞았다고 본다 */
        private fun confirmPending() {
            if (pendingAiSeen.isNotEmpty()) {
                seen += pendingAiSeen
                pendingAiSeen.clear()
            }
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

        /** 성공한 실행에서 본 단계 화면을 레시피에 적는다 (상태 머신 = 레시피 JSON) */
        private fun saveScreens() {
            val ctx = service.applicationContext
            if (pendingAiSeen.isNotEmpty()) note("AI가 누른 ${pendingAiSeen.size}단계는 뒤에 확인할 단계가 없어 화면을 적지 않음")
            if (seen.isEmpty()) return
            if (RecipeRepository.source(ctx, recipe.id)?.userFile == null) {
                note("내장 레시피라 단계 화면을 적지 않음 (편집 화면에서 한 번 고치면 사용자 레시피가 되어 적힘)")
                return
            }
            RecipeImprover.writeScreens(ctx, recipe.id, seen).fold(
                onSuccess = { note("단계 화면: ${seen.size}개 봄, ${it}개 고쳐 적음") },
                onFailure = {
                    SrLog.e(TAG, "[${recipe.id}] 단계 화면 저장 실패", it)
                    note("단계 화면 저장 실패: ${it.message}")
                },
            )
        }

        /** 저장된 레시피로 그린 상태 머신 크기와, 경로 최적화로 줄일 수 있는지 (편집 화면에서 적용) */
        private fun noteGraph() = runCatching {
            val src = RecipeRepository.source(service.applicationContext, recipe.id) ?: return@runCatching
            val steps = RecipeParser.parse(src.json, recipe.id).steps
            val g = StateGraph.fromRecipe(steps) { }
            val opt = g.optimize(steps, StateGraph.screens(steps))
            note("상태 머신: 화면 ${g.nodes.size}개, 이동 ${g.edges.size}개" +
                if (opt.changes.isNotEmpty()) " → 경로 최적화로 ${opt.removed}단계 줄일 수 있음 (편집 화면)" else "")
        }.onFailure { note("상태 머신 계산 실패: ${it.message}") }

        private suspend fun executeAll(steps: List<Step>, prefix: String, path: List<Int>) {
            var i = 0
            var jumps = 0
            while (i < steps.size) {
                val step = steps[i]
                waitIfPaused()
                note("── $prefix${i + 1}/${steps.size} ${step.label}")
                try {
                    execute(step, "$prefix${i + 1}.", path + i, steps.getOrNull(i + 1))
                } catch (j: JumpTo) {
                    if (path.isNotEmpty()) throw j // 맨 위 단계에서만 옮긴다
                    if (++jumps > MAX_RECOVERIES) throw StepFailed("목표 복구로 레시피 단계를 너무 많이 옮겨 다님")
                    note(if (j.index >= steps.size) "목표에 닿음 → 남은 단계 건너뜀" else "레시피 ${j.index + 1}단계로 복귀")
                    i = j.index
                    continue
                }
                i++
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
                        // 한 번 고치기로 안 되면 AI가 목표를 보고 직접 간다: 목표에 닿거나, 레시피의 이 단계·뒤 단계 요소가 보이면 복귀
                        if (r != null && path.size == 1) {
                            val i = path[0]
                            val lastVerify = recipe.steps.indexOfLast { it is Step.Verify }.takeIf { it > i }
                            val g = tryGoal(
                                "레시피의 ${i + 1}단계 '${step.target}' 을(를) 누를 차례인데 화면에서 찾지 못했다 ($why). " +
                                    "그 요소나 뒤 단계 요소가 있는 화면으로 가거나, 목표를 직접 이룬다.",
                                i,
                                (lastVerify?.let { recipe.steps[it] as Step.Verify })?.target,
                                resume = resumePoints(i),
                                recentMs = 0,
                            )
                            when (g) {
                                is GoalOutcome.Resume -> {
                                    if (g.index == i && g.taps.isNotEmpty()) learnGoal(path, g.taps)
                                    else if (g.index > i) note("레시피 ${i + 1}~${g.index}단계를 건너뛰고 복귀: 앱 화면 구성이 바뀐 듯 (레시피는 그대로, 편집 화면에서 확인)")
                                    throw JumpTo(g.index)
                                }
                                is GoalOutcome.Reached -> throw JumpTo(recipe.steps.size)
                                else -> Unit
                            }
                            throw StepFailed("${step.label}: $why — ${r.message} / 목표 복구: ${g?.message}")
                        }
                        throw StepFailed("${step.label}: $why" + (r?.let { " — ${it.message}" } ?: ""))
                    }
                    note("찾음: ${found.toLine()}")
                    val now = screens.current?.print
                    step.screen?.let { h ->
                        if (now != null && !now.matches(h)) note("참고: 녹화 때 화면(${h.name})과 다름, 지금 ${now.name}")
                    }
                    if (now != null) seen[path] = now.hint()
                    if (!service.tap(found)) throw StepFailed("${step.label}: 누르기 실패")
                    confirmPending()
                    delay(step.settleMs)
                }

                is Step.Verify -> {
                    // 앞 누르기가 도착한 화면: 상태 머신이 마지막 누르기의 간선(→ 이 화면)도 알 수 있게
                    seen[path] = ScreenPrint.of(ScreenReader.snapshot(service)).hint()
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
                    // 단계를 다 했는데 목표에 못 감 (예: 월요일 이벤트 동의가 먼저 떠서 출석 화면에 남음) → AI가 목표까지 간다
                    val r = tryGoal(
                        "레시피 단계는 다 했는데, 성공하면 나와야 할 '${step.target}' 이(가) 아직 안 나왔다. 동의·참여·확인처럼 먼저 해야 할 일이 남았을 수 있다.",
                        path.first(), step.target, resume = if (path.size == 1) resumePoints(path.first()) else emptyList(),
                        recentMs = step.recentMs.takeIf { it > 0 } ?: step.timeoutMs,
                    )
                    if (r is GoalOutcome.Resume) {
                        // 앞 단계로 돌아가 다시 한다. 찾은 길(예: 참여 → 동의)에 그 단계 누르기를 붙여 이 확인 앞에 배운다:
                        // 다음엔 '출석체크하기' 뒤 동의가 뜨면 블록이 동의하고 다시 '출석체크하기'까지 누른다
                        val back = recipe.steps.getOrNull(r.index) as? Step.Tap
                        if (r.taps.isNotEmpty() && back != null) learnGoal(path, r.taps, back.target)
                        throw JumpTo(r.index)
                    }
                    if (r is GoalOutcome.Reached) {
                        // 확인하는 화면은 AI가 도착한 화면 (배운 블록이 앞에 들어가면 그 블록의 도착점)
                        if (r.taps.isNotEmpty()) moves.lastOrNull()?.let { seen[path] = it.third }
                        confirmPending()
                        if (r.taps.isNotEmpty() && path.size == 1) learnGoal(path, r.taps)
                        return
                    }
                    throw StepFailed("${step.label}: ${step.timeoutMs}ms 안에 확인 요소가 나타나지 않음" + (r?.let { " — ${it.message}" } ?: ""))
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
                aiTapped = { h, _ -> pendingAiSeen[path] = h },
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

        /**
         * 목표 복구. [verify]가 있으면 그 글자가 나오면 목표 도착, [resume]의 요소가 보이면 그 단계로 복귀.
         * AI 복구 횟수에 포함. AI가 없거나 꺼졌으면 null
         */
        /** AI에게 줄 레시피 흐름: 단계마다 무엇을 하는지와 했음/지금 막힘/남음 */
        private fun flowText(at: Int): String = recipe.steps.mapIndexed { k, s ->
            "${k + 1}. ${stepText(s)} (" + when { k < at -> "했음"; k == at -> "지금 막힘"; else -> "남음" } + ")"
        }.joinToString("\n")

        private fun stepText(s: Step): String {
            fun sel(t: Selector) = "'" + (t.textAny.firstOrNull() ?: t.textContains.firstOrNull() ?: t.resourceId?.substringAfter(":id/") ?: t.className ?: "?") + "'"
            return when (s) {
                is Step.Launch -> "앱 실행"
                is Step.Open -> "링크 열기"
                is Step.Tap -> "${sel(s.target)} 누르기" + (if (s.optional) " (없으면 건너뜀)" else "") + (s.screen?.let { " [녹화 때 화면: ${it.name}]" } ?: "")
                is Step.Verify -> "${sel(s.target)} 보이면 성공"
                is Step.IfSeen -> "${sel(s.target)} 보이면: " + s.steps.joinToString(" → ") { stepText(it) }
                is Step.Wait -> "기다리기"
                is Step.Scroll -> "화면 넘기기"
                Step.Back -> "뒤로"
                else -> s.label
            }
        }

        /** 목표 복구가 돌아올 수 있는 단계들: 맨 위의 건너뛸 수 없는 누르기. [at]과 그 뒤는 ahead */
        private fun resumePoints(at: Int): List<ResumePoint> = recipe.steps.withIndex().mapNotNull { (k, s) ->
            (s as? Step.Tap)?.takeIf { !it.optional }?.let { ResumePoint(k, it.target, it.screen, ahead = k >= at) }
        }

        private suspend fun tryGoal(situation: String, at: Int, verify: Selector?, resume: List<ResumePoint>, recentMs: Long): GoalOutcome? {
            val r = recovery ?: return null
            if (recoveries >= MAX_RECOVERIES) return GoalOutcome.Failed("이번 실행에서 AI 복구를 이미 ${MAX_RECOVERIES}번 함")
            recoveries++
            val since = System.currentTimeMillis() - recentMs
            val ctx = GoalContext(
                service = service,
                recipe = recipe,
                situation = situation,
                verify = verify,
                flow = flowText(at),
                resume = resume,
                note = ::note,
                checkpoint = {
                    waitIfPaused()
                    checkUserLeft(ScreenReader.snapshot(service).foregroundPackage)
                },
                screenshot = ::captureScreenshot,
                reached = reached@{
                    val v = verify ?: return@reached null
                    val snap = ScreenReader.snapshot(service)
                    remember(snap)
                    snap.find(v)?.let { "화면: ${it.toLine()}" } ?: recentMatch(v, System.currentTimeMillis() - since)
                },
                moved = { a, label, b -> moves += Triple(a, label, b) },
                expectedPackage = expectedPackage,
            )
            return try {
                r.reachGoal(ctx).also { note("목표 복구 ${if (it is GoalOutcome.Failed) "실패" else "성공"}: ${it.message}") }
            } catch (e: CancellationException) {
                throw e
            } catch (e: StepFailed) {
                throw e
            } catch (e: Exception) {
                SrLog.e(TAG, "목표 복구 중 오류", e)
                note("목표 복구 중 오류: ${e.javaClass.simpleName}: ${e.message}")
                GoalOutcome.Failed("목표 복구 오류: ${e.message}")
            }
        }

        /** 목표 복구로 찾은 길을 [path] 단계 앞에 "첫 글자가 보이면 차례로 누르기"로 넣을 후보 (실행이 성공하면 저장) */
        private fun learnGoal(path: List<Int>, taps: List<String>, redo: Selector? = null) {
            val targets = taps.map { Selector.stableFor(it) } + listOfNotNull(redo)
            if (targets.any { it == null }) {
                note("목표 복구로 찾은 길에 다음에 다시 찾을 수 없는 글자(숫자만 다른 등)가 있어 레시피에 넣지 않음: ${taps.joinToString(" → ")}")
                return
            }
            val sels = targets.filterNotNull()
            val names = sels.map { (it.textAny + it.textContains).first() }
            // 누를 때마다의 화면: 되돌아간 막다른 길은 빼고, 남은 누르기를 뒤에서부터 이동 기록과 맞춘다
            var k = moves.size
            val screens = taps.reversed().map { label ->
                k = (k - 1 downTo 0).firstOrNull { moves[it].second == label } ?: -1
                if (k >= 0) moves[k].first else null
            }.reversed() + listOfNotNull(redo?.let { moves.lastOrNull()?.third })
            pending += Improvement.InsertGoalBlock(path, names, sels, screens, "${path.last() + 1}단계 앞에 추가: '${names.first()}' 보이면 ${names.joinToString(" → ")}")
            confirmPending() // 목표 도착·레시피 복귀로 이미 확인됨
        }

    }
}
