package io.nyangmeong.smartroutine.ai

import io.nyangmeong.smartroutine.recipe.AiMode
import io.nyangmeong.smartroutine.recipe.ScreenHint
import io.nyangmeong.smartroutine.recipe.Selector
import io.nyangmeong.smartroutine.recipe.Step as RecipeStep
import io.nyangmeong.smartroutine.runner.GoalContext
import io.nyangmeong.smartroutine.runner.GoalOutcome
import io.nyangmeong.smartroutine.runner.ResumePoint
import io.nyangmeong.smartroutine.runner.RecoveryContext
import io.nyangmeong.smartroutine.runner.RecoveryOutcome
import io.nyangmeong.smartroutine.runner.StepRecovery
import io.nyangmeong.smartroutine.screen.ScreenPrint
import io.nyangmeong.smartroutine.screen.ScreenReader
import io.nyangmeong.smartroutine.screen.ScreenSnapshot
import io.nyangmeong.smartroutine.screen.UiElement
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay

/**
 * 레시피의 "누르기" 단계에서 요소를 못 찾았을 때 AI로 복구한다. 두 가지 상황을 다룬다.
 *
 * 1. **접근성으로 화면이 읽히는데 원하는 요소가 없음** (글자가 바뀜, 팝업·동의가 가로막음)
 *    → 로컬 Gemma 먼저: 화면 요소 목록을 주고 "지금 누를 요소 번호 하나만" 묻는다 (답 형식을 정규식으로 강제)
 *    → 누른 뒤 원래 요소가 나타나면 **가로막던 화면**이었던 것 → 다시 처음부터 (그 화면은 레시피에 "보이면 누르기"로 추가)
 *      안 나타나면 **찾던 요소**였던 것 → 레시피 조건에 그 글자 추가
 *    (작은 모델에게 "찾던 것인지 팝업인지"까지 물으면 틀린다: QA.md F1. 그래서 누른 결과로 판단)
 *    → 로컬이 없거나 "none"이면 클라우드
 * 2. **접근성으로 읽히지 않음** (게임 등 글자 요소가 거의 없음)
 *    → 스크린샷에 칸 번호를 그려 "몇 번 칸?"을 묻는다. 빠르고 정확해야 하므로 **클라우드 먼저**, 없으면 로컬 Gemma
 *    → 좌표는 레시피에 저장하지 않는다
 *
 * 찾은 것은 [Improvement]로 남기고, 실행이 성공하면 RecipeRunner가 레시피에 저장한다.
 * 결제·구매·삭제·설치처럼 되돌릴 수 없는 버튼은 선택지에서 뺀다 (설정 탭 "AI가 누르지 않는 버튼", [BlockedWords]).
 */
object AiRecovery : StepRecovery {
    private const val MAX_ROUNDS = 4

    /** AI가 고른 것을 누른 뒤 다음 단계 요소를 기다리는 시간 (갤스 WebView는 2~3초 걸려 뜬다) */
    private const val LOOK_AHEAD_MS = 6_000L

    /** 한 번의 복구에 쓰는 최대 시간 (로컬 첫 로딩 10초 + 판단 여러 번) */
    private const val MAX_RECOVERY_MS = 90_000L

    /** 클라우드: 상황 판단과 요소 선택 모두 이 확률 이상일 때만 행동 */
    private const val CLOUD_ACT = 0.5f
    private const val CLOUD_LEARN = 0.8f

    private const val MAX_CHOICES = 80
    private const val GRID_COLS = 6
    private const val GRID_ROWS = 10
    private const val LABEL_MAX = 30

    /** 글자 있는 요소가 이보다 적으면 "접근성으로 읽히지 않는 화면"으로 본다 */
    private const val MIN_LABELED = 3

    /**
     * 가로막는 안내·팝업을 닫는 버튼. 이것을 눌러 화면이 바뀌어도 "찾던 것"이 아니다:
     * YouTube ReVanced 공지 팝업에서 Gemma가 '확인'을 골랐고, 마지막 단계라 확인할 뒤 단계가 없어 '셔플' 대신 성공으로 끝났다 (QA.md T)
     */
    private val DISMISS_WORDS = setOf(
        "확인", "닫기", "취소", "나중에", "다음에", "건너뛰기", "아니요", "괜찮아요", "허용 안함", "거부",
        "OK", "Ok", "Close", "Cancel", "Dismiss", "Skip", "Not now", "No thanks", "Later", "Got it",
    )


    private val ACTIONS = listOf(
        Choice("target", "찾던 요소가 화면에 있다 (글자가 조금 다르거나 같은 역할의 버튼 포함)"),
        Choice("obstacle", "팝업·안내·동의·광고·업데이트 같은 다른 화면이 가로막고 있어 먼저 닫기/확인/동의를 눌러야 한다"),
        Choice("scroll", "찾는 요소가 화면 아래쪽에 숨어 있어 아래로 넘겨야 한다"),
        Choice("back", "엉뚱한 화면이라 뒤로 가야 한다"),
        Choice("wait", "화면이 아직 불러오는 중이다"),
        Choice("give_up", "이 화면에서는 해결할 수 없다"),
    )

    /**
     * AI에게 보여 줄 요소. [element]는 누를 것, [labelEl]은 글자를 가진 것(레시피에 배울 것).
     * 글자 없는 누름 칸(카드 FrameLayout)은 안쪽 글자를 이름으로 삼는다: 그래야 작은 모델이
     * "누를 수 없는 '출석체크'"보다 "누를 수 있는 '발견' 탭"을 고르는 일이 없다 (QA.md I5)
     */
    private class Cand(val key: String, val element: UiElement, val label: String, val labelEl: UiElement, val clickable: Boolean)

    /** 한 번의 복구 동안 쌓이는 상태 */
    private class Run(val ctx: RecoveryContext, val settings: AiSettings.Values, val useLocal: Boolean, val useCloud: Boolean, val query: String) {
        /** 라운드마다 본 화면 지문. 바뀐 화면이 앞에서 본 화면으로 돌아오면 맴도는 것 (A→B→A) */
        val visited = mutableListOf<ScreenPrint>()

        /** 눌러서 치운 화면의 글자 (실행이 성공하면 "보이면 누르기"로 레시피에 추가) */
        val dismissed = mutableListOf<String>()

        /** 이미 눌러 본 요소 (같은 것을 또 누르며 맴돌지 않게 AI에게 알려준다) */
        val tried = mutableListOf<String>()

        /**
         * 고르지 못하게 뺄 글자: 레시피의 다른 단계가 누르는 것(예: 이미 누른 '혜택' 탭)과, 눌러도 화면이 안 바뀐 것.
         * 작은 모델은 목표 문장에 나온 글자(혜택)를 고르기 쉽다: QA.md G1
         */
        val excluded: MutableSet<String> = ctx.recipe.steps
            .filterIsInstance<RecipeStep.Tap>()
            .filter { it !== ctx.step }
            .flatMap { it.target.textAny }
            .map { it.trim() }
            .toMutableSet()
    }

    /** 한 라운드의 결과: 끝(성공/실패) 또는 계속 */
    private sealed class Step {
        data class Done(val outcome: RecoveryOutcome) : Step()
        object Next : Step()
    }

    /** 이 레시피에 쓸 AI (앱 설정 + 레시피 설정). 쓸 수 없으면 이유 */
    private class Engines(val settings: AiSettings.Values, val useLocal: Boolean, val useCloud: Boolean, val desc: String)

    private fun engines(context: android.content.Context, recipe: io.nyangmeong.smartroutine.recipe.Recipe): Pair<Engines?, String?> {
        val settings = AiSettings.load(context)
        if (!settings.enabled) return null to "AI 복구 꺼짐 (앱 설정)"
        val mode = recipe.ai ?: settings.mode
        val modeFrom = if (recipe.ai != null) "레시피 설정" else "앱 기본값"
        if (mode == AiMode.OFF) return null to "AI 복구 꺼짐 (레시피 설정)"
        val useLocal = mode != AiMode.CLOUD && GemmaLocal.isReady(context)
        val useCloud = mode != AiMode.LOCAL && settings.cloudReady
        if (!useLocal && !useCloud) {
            return null to when (mode) {
                AiMode.LOCAL -> "AI 복구 불가: 로컬만 쓰도록 설정됐는데($modeFrom) 로컬 모델이 없음"
                AiMode.CLOUD -> "AI 복구 불가: 클라우드만 쓰도록 설정됐는데($modeFrom) API 키가 없음"
                else -> "AI 복구 불가: 로컬 모델도 클라우드 키도 없음 (메인 화면 'AI 복구'에서 설정)"
            }
        }
        val desc = "[${mode.label}, $modeFrom] (로컬=${if (useLocal) "Gemma" else "안 씀"}, 클라우드=${if (useCloud) settings.cloudModel else "안 씀"})"
        return Engines(settings, useLocal, useCloud, desc) to null
    }

    override suspend fun recover(ctx: RecoveryContext): RecoveryOutcome {
        val service = ctx.service
        val (eng, why) = engines(service, ctx.recipe)
        if (eng == null) return RecoveryOutcome(false, why!!)
        val settings = eng.settings
        val useLocal = eng.useLocal
        val useCloud = eng.useCloud
        val run = Run(ctx, settings, useLocal, useCloud, query(ctx.step.target))
        ctx.note("AI 복구 시작 ${eng.desc}, 찾는 것: '${run.query}'")
        val deadline = System.currentTimeMillis() + MAX_RECOVERY_MS

        val block = blockedMatcher(service)
        val blockedSeen = mutableSetOf<String>()
        for (round in 1..MAX_ROUNDS) {
            ctx.checkpoint()
            if (System.currentTimeMillis() > deadline) return RecoveryOutcome(false, "AI 복구가 ${MAX_RECOVERY_MS / 1000}초를 넘어 멈춤")
            val snap = waitForApp(ctx.service, ctx.expectedPackage, ctx.checkpoint) ?: return RecoveryOutcome(false, "레시피의 앱(${ctx.expectedPackage})이 화면 앞에 없어 AI 복구를 멈춤")

            // 갇힘 방지: 다른 화면으로 갔다가 앞에서 본 화면으로 돌아왔으면 맴도는 중
            val sig = ScreenPrint.of(snap)
            val prev = run.visited.lastOrNull()
            if (prev != null && !prev.sameScreen(sig) && run.visited.dropLast(1).any { it.sameScreen(sig) }) {
                return RecoveryOutcome(false, "AI가 같은 화면들을 오가며 맴돌아 멈춤 (눌러 본 것: ${run.tried.joinToString()})")
            }
            run.visited += sig
            ctx.note("[$round] 지금 화면: ${sig.name}")

            // 앞 라운드에서 가로막던 화면을 치웠더니 원래 요소가 보이는 경우
            snap.find(ctx.step.target)?.let { e ->
                ctx.note("원래 요소가 나타남: ${e.toLine()}")
                if (!service.tap(e)) return RecoveryOutcome(false, "원래 요소 누르기 실패")
                ctx.aiTapped(sig.hint(), ctx.step.target)
                learnDismissed(run)
                return RecoveryOutcome(
                    true,
                    if (run.dismissed.isEmpty()) "기다리거나 넘겨서 원래 요소를 찾아 누름" else "가로막던 화면(${run.dismissed.joinToString()})을 닫고 원래 요소를 누름",
                )
            }

            val cands = candidates(snap, block, blockedSeen, ctx.note).filter { it.label.isEmpty() || it.label !in run.excluded }
            val labeled = cands.count { it.label.isNotEmpty() }
            val step = if (labeled >= MIN_LABELED) readableScreen(run, round, snap, cands) else unreadableScreen(run, round, snap, cands)
            when (step) {
                is Step.Done -> return step.outcome
                Step.Next -> Unit
            }
        }
        return RecoveryOutcome(false, "AI가 ${MAX_ROUNDS}번 시도했지만 찾지 못함")
    }

    /**
     * 레시피의 앱이 앞에 있을 때의 화면. 다른 앱(홈 화면 등)이 앞이면 잠깐 기다리고, 그래도 아니면 null.
     * AI가 다른 앱을 누르면 안 된다: 홈 화면에서 Gemma가 바탕화면을 누른 적이 있다 (QA.md I4).
     * 기다리는 동안 checkpoint가 "사용자가 다른 앱을 씀"으로 실행을 멈출 수 있다
     */
    private suspend fun waitForApp(
        service: io.nyangmeong.smartroutine.service.RoutineAccessibilityService, want: String?, checkpoint: suspend () -> Unit,
    ): ScreenSnapshot? {
        val until = System.currentTimeMillis() + 3_000
        while (true) {
            val snap = ScreenReader.snapshot(service)
            if (want == null || snap.foregroundPackage == want) return snap
            if (System.currentTimeMillis() > until) return null
            delay(500)
            checkpoint()
        }
    }

    // ── 1. 접근성으로 읽히는 화면 ──

    private suspend fun readableScreen(run: Run, round: Int, snap: ScreenSnapshot, cands: List<Cand>): Step {
        val ctx = run.ctx
        if (run.useLocal) {
            // 글자 없는 요소는 로컬에 주지 않는다: 'FrameLayout, 가운데'만으로는 무엇인지 몰라 엉뚱한 카드를 고른다 (QA.md I4).
            // 스크린샷을 보는 클라우드만 고를 수 있다
            val pool = cands.filter { it.label.isNotEmpty() }.take(MAX_CHOICES)
            val prompt = localPrompt(run, snap, pool)
            // 잘못 고를 때 원인을 볼 수 있게 프롬프트를 남긴다 (runs/ 폴더, 실행마다 라운드별)
            io.nyangmeong.smartroutine.runner.RunStorage.saveText(ctx.service.applicationContext, "runs", "${io.nyangmeong.smartroutine.runner.RunStorage.timestamp()}_${ctx.recipe.id}_gemma_r$round.txt", prompt)
            val t = System.currentTimeMillis()
            val answer = try {
                GemmaLocal.generate(ctx.service, prompt, null, 6, ctx.note, "e[0-9]+|none")
            } catch (e: CancellationException) {
                throw e // 중지·제한 시간 초과는 오류로 삼키지 않는다
            } catch (e: Exception) {
                ctx.note("[$round] 로컬 Gemma 오류: ${e.message}")
                null
            }
            if (answer != null) {
                ctx.note("[$round] 로컬 Gemma (${GemmaLocal.backendName}, ${System.currentTimeMillis() - t}ms): $answer")
                val pick = pool.firstOrNull { it.key == answer }
                if (pick != null) return tapAndJudge(run, snap, pick, "로컬 AI")
                if (answer != "none") ctx.note("목록에 없는 답 '$answer'")
            }
            if (!run.useCloud) {
                return Step.Done(RecoveryOutcome(false, "로컬 AI가 누를 요소를 찾지 못함" + if (run.settings.cloudReady) "" else " (클라우드 키를 넣으면 클라우드도 시도)"))
            }
        }
        return cloudRound(run, round, snap, cands, image = null)
    }

    /**
     * 고른 요소를 누르고 결과로 판단한다.
     * - 화면이 그대로 → 잘못 고름. 빼고 다시
     * - 원래 요소가 나타남 → 가로막던 화면이었음. 다음 라운드에서 원래 요소를 누름
     * - 그 밖 → 찾던 요소였음. 끝 (맞았는지는 레시피의 다음 단계·확인 단계가 검증하고, 실행이 성공할 때만 저장)
     */
    private suspend fun tapAndJudge(run: Run, before: ScreenSnapshot, pick: Cand, who: String): Step {
        val ctx = run.ctx
        val what = "'${pick.label.ifEmpty { pick.element.className.substringAfterLast('.') }}'"
        val tappedAt = System.currentTimeMillis()
        if (!ctx.service.tap(pick.element)) return Step.Done(RecoveryOutcome(false, "$who 가 고른 $what 누르기 실패"))
        run.tried += what
        delay(1500)
        val after = ScreenReader.snapshot(ctx.service)
        if (after.foregroundPackage != before.foregroundPackage && after.foregroundPackage != null && after.foregroundPackage != "com.android.systemui") {
            run.excluded += pick.label
            if (after.foregroundPackage == homePackage(ctx)) {
                // 홈 화면에서 뒤로가기는 소용없다. 다음 라운드가 앱이 돌아오길 기다리거나 멈춘다
                ctx.note("$what 을(를) 누른 뒤 홈 화면이 됨 (앱이 닫혔거나 사용자가 홈을 누름)")
                return Step.Next
            }
            // 광고·외부 링크 등으로 다른 앱이 열림 → 되돌아가고 그 요소는 뺀다
            ctx.note("$what 을(를) 누르니 다른 앱(${after.foregroundPackage})이 열림 → 뒤로 가고 빼고 다시")
            ctx.service.back()
            delay(1500)
            return Step.Next
        }
        if (signature(after) == signature(before)) {
            ctx.note("$what 을(를) 눌러도 화면이 그대로 → 잘못 고름, 빼고 다시")
            run.excluded += pick.label
            return Step.Next
        }
        if (after.find(ctx.step.target) != null) {
            ctx.note("$what 을(를) 누르니 원래 요소가 나타남 → 가로막던 화면이었음")
            if (pick.label.isNotEmpty()) run.dismissed += pick.label
            return Step.Next
        }
        // ←·뒤로는 이동일 뿐 찾던 것이 아니다. 되돌아간 화면에 다음 단계 요소가 원래 있으면 성공으로 잘못 볼 수 있어 따로 다룬다
        if (pick.label.trim() in ScreenHint.BACK_LABELS && !ctx.step.target.matchesText(pick.label)) {
            ctx.note("$what 은(는) 뒤로 가기라 찾던 것이 아님 → 그 화면에서 다시 찾음")
            run.excluded += pick.label
            return Step.Next
        }
        if (pick.label.trim() in DISMISS_WORDS && !ctx.step.target.matchesText(pick.label)) {
            ctx.note("$what 은(는) 가로막던 안내를 닫는 버튼 → 닫고 원래 요소를 다시 찾음")
            run.dismissed += pick.label
            // 이 복구가 실패하고 목표 복구가 이어 가도 닫기는 남긴다 (뒤 단계가 확인되면 저장). 안 남기면 다음 실행에서
            // 팝업이 목표 복구로 배운 블록의 조건('내 페이지')을 가려 블록을 건너뛴다 (QA.md T)
            if (pick.label.length <= LABEL_MAX) ctx.learn(Improvement.InsertDismiss(ctx.path, pick.label, "${stepNo(ctx)}단계 앞에 추가: '${pick.label}' 보이면 누르기"))
            return Step.Next
        }
        // 화면이 바뀌었다고 찾던 것이라는 보장은 없다 (Gemma가 옆 탭 '발견'을 고른 적 있음, QA.md I5).
        // 다음 단계의 요소가 나타나는지 미리 보고, 안 나타나면 되돌아가서 다시 고른다
        val ahead = lookAhead(ctx, tappedAt, before)
        if (ahead == false) {
            ctx.note("$what 을(를) 눌렀지만 다음 단계의 요소가 안 나타남 → 잘못 고름, 되돌아가서 다시")
            if (pick.label.isNotEmpty()) run.excluded += pick.label
            return if (goBack(ctx, ScreenPrint.of(before))) Step.Next
            else Step.Done(RecoveryOutcome(false, "$who 가 고른 $what 이(가) 틀렸고, 원래 화면으로 돌아가지 못함"))
        }
        // 확인할 뒤 단계가 없으면(마지막 단계 등) 글자가 비슷할 때만 찾던 것으로 본다. 아니면 목표 복구가 목표를 보고 이어 간다
        if (ahead == null && !similar(pick.label, run.query)) {
            ctx.note("$what 을(를) 눌러 화면이 바뀌었지만, 뒤에 확인할 단계가 없고 '${run.query}' 와(과) 글자가 달라 찾던 것인지 모름")
            return Step.Done(RecoveryOutcome(false, "$who 가 고른 $what 이(가) 찾던 것인지 확인할 수 없음"))
        }
        learnTarget(ctx, pick.labelEl, before)?.let { ctx.aiTapped(ScreenPrint.of(before).hint(), it) }
        learnDismissed(run)
        return Step.Done(RecoveryOutcome(true, "$who 가 $what 을(를) 찾아 누름" + if (ahead == true) " (다음 단계 요소 확인됨)" else ""))
    }

    /**
     * 다음 단계(누르기·확인)의 요소가 몇 초 안에 나타나는지. 확인할 수 없는 단계(대기, 조건 블록 등)면 null.
     * 다음 단계가 스크롤하며 찾는 단계면 기다리는 뒤쪽 절반 동안 조금 넘겨 본다
     */
    private suspend fun lookAhead(ctx: RecoveryContext, since: Long, before: ScreenSnapshot): Boolean? {
        val (sel, scroll) = when (val n = ctx.nextStep) {
            is RecipeStep.Tap -> if (n.optional) return null else n.target to n.scroll
            is RecipeStep.Verify -> n.target to false
            else -> return null
        }
        // 누르기 전에도 보이던 것(하단 탭 '홈' 같은)은 증거가 못 된다: 아무거나 눌러도 보이므로 확인할 수 없음으로 본다
        if (before.find(sel) != null) {
            ctx.note("다음 단계 요소가 누르기 전에도 보였음 → 새로 나타났는지로 확인할 수 없음")
            return null
        }
        val until = System.currentTimeMillis() + LOOK_AHEAD_MS
        var scrolls = 0
        while (true) {
            ctx.checkpoint()
            val snap = ScreenReader.snapshot(ctx.service)
            if (snap.find(sel) != null) return true
            if (ctx.service.eventTextsSince(since).any { sel.matchesText(it.text) }) return true
            val left = until - System.currentTimeMillis()
            if (left <= 0) return false
            if (scroll && scrolls < 3 && left < LOOK_AHEAD_MS / 2) {
                ctx.service.scroll(snap.mainScrollable(), forward = true)
                scrolls++
            }
            delay(400)
        }
    }

    /**
     * [start] 화면(지문 기준)으로 돌아간다.
     * 1. 같은 액티비티 안에서 탭만 바뀌었으면 원래 선택돼 있던 탭을 다시 누른다.
     *    탭 전환은 뒤로가기 기록에 없어서 뒤로가기를 누르면 앱이 닫힌다 (갤스 '발견' 탭, QA.md I5)
     * 2. 아니면 뒤로가기를 한 번씩 누르며 확인한다. 앱이 닫히면 바로 멈춘다 (홈 화면에서 더 누르지 않게)
     */
    private suspend fun goBack(ctx: RecoveryContext, start: ScreenPrint): Boolean {
        fun here() = ScreenPrint.of(ScreenReader.snapshot(ctx.service))
        val now = here()
        if (start.selected.isNotEmpty() && now.pkg == start.pkg && now.activity == start.activity) {
            val snap = ScreenReader.snapshot(ctx.service)
            for (tab in start.selected) {
                val e = snap.elements.firstOrNull { (it.text.trim() == tab || it.desc.trim() == tab) && !it.selected } ?: continue
                ctx.service.tap(e)
                delay(1200)
                if (here().sameScreen(start)) {
                    ctx.note("원래 탭 '$tab' 을(를) 다시 눌러 원래 화면(${start.name})으로 돌아옴")
                    return true
                }
            }
        }
        repeat(3) { i ->
            ctx.service.back()
            delay(1200)
            val p = here()
            if (p.pkg != start.pkg) {
                ctx.note("뒤로가기로 앱을 벗어남(${p.pkg}) → 더 누르지 않음")
                return false
            }
            if (p.sameScreen(start)) {
                ctx.note("뒤로 ${i + 1}번 → 원래 화면(${start.name})으로 돌아옴")
                return true
            }
        }
        ctx.note("뒤로 3번 했지만 원래 화면(${start.name})이 아님")
        return false
    }

    // ── 2. 접근성으로 읽히지 않는 화면 (게임 등) ──

    private suspend fun unreadableScreen(run: Run, round: Int, snap: ScreenSnapshot, cands: List<Cand>): Step {
        val ctx = run.ctx
        val shot = ctx.screenshot() ?: return Step.Done(RecoveryOutcome(false, "글자 없는 화면인데 스크린샷 실패"))
        // 빠르고 정확해야 하므로 클라우드 먼저
        if (run.useCloud) return cloudRound(run, round, snap, cands, image = shot)

        val img = GemmaLocal.gridImage(shot, GRID_COLS, GRID_ROWS)
        val prompt = "휴대폰 화면 스크린샷이다. 빨간 선으로 가로 $GRID_COLS 칸, 세로 $GRID_ROWS 칸으로 나누고 각 칸 왼쪽 위에 노란 번호를 붙였다. " +
            "레시피의 지금 단계는 '${run.query.ifBlank { ctx.step.label }}' 을(를) 누르는 것이다. 몇 번 칸을 눌러야 하나? 칸 번호 숫자만 답하라. 알맞은 곳이 없으면 0."
        val t = System.currentTimeMillis()
        val answer = try {
            GemmaLocal.generate(ctx.service, prompt, img, 4, ctx.note, "[0-9]{1,2}")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return Step.Done(RecoveryOutcome(false, "로컬 Gemma 오류: ${e.message}"))
        }
        ctx.note("[$round] 로컬 Gemma 스크린샷 (${System.currentTimeMillis() - t}ms): 칸 $answer")
        val n = answer.toIntOrNull()?.takeIf { it in 1..GRID_COLS * GRID_ROWS }
            ?: return Step.Done(RecoveryOutcome(false, "로컬 AI가 화면에서 누를 곳을 찾지 못함 (게임처럼 빠른 처리가 필요하면 클라우드 키 권장)"))
        val (x, y) = cellCenter(n - 1, shot.width, shot.height)
        if (!ctx.service.tapAt(x, y)) return Step.Done(RecoveryOutcome(false, "칸 $n 누르기 실패"))
        return Step.Done(RecoveryOutcome(true, "로컬 AI가 스크린샷에서 칸 $n 을(를) 골라 누름 (정확도 낮음, 레시피에 저장 안 함)"))
    }

    // ── 클라우드 (Gemini Decision) ──

    private suspend fun cloudRound(run: Run, round: Int, snap: ScreenSnapshot, cands: List<Cand>, image: android.graphics.Bitmap?): Step {
        val ctx = run.ctx
        val service = ctx.service
        val useGrid = image != null && cands.count { it.label.isNotEmpty() } < MIN_LABELED
        val img = image ?: if (run.settings.sendScreenshot) ctx.screenshot() else null
        val targetChoices = if (useGrid) gridChoices() else cands.take(MAX_CHOICES * 2).map { Choice(it.key, describe(it, snap)) } +
            Choice("none", "알맞은 요소가 없음")
        if (targetChoices.size < 2) return Step.Done(RecoveryOutcome(false, "화면에 고를 요소가 없음"))

        val answers = try {
            CloudDecider.decide(
                run.settings, situation(run, snap, cands, useGrid), img,
                listOf(
                    CloudDecider.Question("action", "레시피 단계를 계속하려면 지금 무엇을 해야 하나?", ACTIONS),
                    CloudDecider.Question(
                        "tap",
                        if (useGrid) "찾던 것 또는 가로막는 화면을 닫을 버튼이 스크린샷의 어느 칸에 있나?"
                        else "action이 target이면 찾던 요소, obstacle이면 가로막는 화면을 닫거나 확인·동의할 요소는?",
                        targetChoices,
                    ),
                ),
            )
        } catch (e: AiException) {
            return Step.Done(RecoveryOutcome(false, e.message ?: "클라우드 오류"))
        }
        val action = answers.getValue("action")
        val tap = answers.getValue("tap")
        val names = if (useGrid) emptyMap() else cands.associate { it.key to "'${it.label.ifEmpty { it.element.className.substringAfterLast('.') }}'" }
        ctx.note("[$round] 클라우드: 상황 ${action.top(2)} / 누를 곳 ${tap.top(3, names)}${if (img != null) " (스크린샷 포함)" else ""}")
        if (action.probability < CLOUD_ACT) return Step.Done(RecoveryOutcome(false, "클라우드 AI가 상황을 확신하지 못함 (${action.top(2)})"))

        when (action.selected) {
            "target", "obstacle" -> {
                if (tap.selected == "none" || tap.probability < CLOUD_ACT) {
                    return Step.Done(RecoveryOutcome(false, "클라우드 AI가 누를 곳을 확신하지 못함 (${tap.top(2, names)})"))
                }
                if (useGrid) {
                    val m = Regex("g(\\d+)_(\\d+)").matchEntire(tap.selected) ?: return Step.Done(RecoveryOutcome(false, "잘못된 칸 '${tap.selected}'"))
                    val shot = image!!
                    val (x, y) = cellCenter(m.groupValues[1].toInt() * GRID_COLS + m.groupValues[2].toInt(), shot.width, shot.height)
                    if (!service.tapAt(x, y)) return Step.Done(RecoveryOutcome(false, "칸 ${tap.selected} 누르기 실패"))
                    if (action.selected == "obstacle") {
                        delay(1500)
                        return Step.Next
                    }
                    return Step.Done(RecoveryOutcome(true, "클라우드 AI가 스크린샷에서 칸 ${tap.selected} 을(를) 골라 누름 (레시피에 저장 안 함)"))
                }
                val pick = cands.firstOrNull { it.key == tap.selected } ?: return Step.Done(RecoveryOutcome(false, "잘못된 선택 '${tap.selected}'"))
                // 종류는 누른 결과로 다시 확인한다 (클라우드 판단과 다르면 결과를 믿음)
                val r = tapAndJudge(run, snap, pick, "클라우드 AI")
                if (r is Step.Done && r.outcome.handled && (action.probability < CLOUD_LEARN || tap.probability < CLOUD_LEARN)) {
                    ctx.note("클라우드 확신이 낮아(${"%.2f".format(tap.probability)}) 레시피 개선 후보는 실행 결과에만 의존")
                }
                return r
            }
            "scroll" -> {
                service.scroll(snap.mainScrollable(), forward = true)
                delay(800)
            }
            "back" -> {
                // 시스템 뒤로는 앱 첫 화면이면 앱을 닫는다 (YouTube 홈에서 닫혀 실행이 "사용자가 다른 앱으로" 중단됨, QA.md T).
                // 화면의 ←가 있으면 그것을, 팝업이면 시스템 뒤로, 아니면 목표 복구에 넘긴다
                val up = snap.elements.firstOrNull { it.desc.trim() in ScreenHint.BACK_LABELS && it.clickable }
                when {
                    up != null -> service.tap(up)
                    snap.popup -> service.back()
                    else -> return Step.Done(RecoveryOutcome(false, "클라우드 AI는 뒤로 가자고 했지만 ←가 없어 앱이 닫힐 수 있음 → 목표 복구로"))
                }
                delay(1500)
            }
            "wait" -> delay(2000)
            else -> return Step.Done(RecoveryOutcome(false, "클라우드 AI 판단: 이 화면에서는 해결할 수 없음"))
        }
        return Step.Next
    }

    // ── 목표 복구: 레시피대로 안 될 때 목표를 보고 직접 누르며 간다 ──

    private const val MAX_GOAL_TAPS = 6
    private const val MAX_GOAL_ASKS = 12

    /** 목표 복구에서 한 화면을 아래로(위로) 넘기는 최대 횟수, 가로 목록 하나를 옆으로 넘기는 최대 횟수, 기다리기 최대 횟수 */
    private const val MAX_GOAL_SCROLLS = 3
    private const val MAX_GOAL_SWIPES = 3

    /** AI에게 보여 줄 가로 목록 수 (큰 것부터) */
    private const val MAX_SIDE_LISTS = 3
    private const val MAX_GOAL_WAITS = 2

    /**
     * 목표 복구에서 요소 말고 고를 수 있는 행동 (PokeClaw 에이전트의 system_key·scroll·wait 참고).
     * 쓸 수 있을 때만 보여 준다: 뒤로는 앱이 닫히지 않을 때, 넘기기는 넘길 목록이 있을 때, 위로 넘기기는 그 화면을 아래로 넘긴 뒤,
     * 옆으로 넘기기(`swipe_1`…)는 가로 목록이 있을 때 목록마다 (설명은 화면마다 만든다: [sideAction])
     */
    private val GOAL_ACTIONS = linkedMapOf(
        "back" to "뒤로 가기 (막다른 곳이거나 엉뚱한 화면일 때)",
        "scroll" to "아래로 넘겨 더 보기 (찾는 것이 화면 아래쪽에 있을 듯할 때)",
        "scroll_up" to "위로 넘겨 다시 보기 (아래로 넘기다 찾는 것을 지나쳤을 듯할 때)",
        "wait" to "기다리기 (화면을 불러오는 중일 때)",
    )

    /** 가로 목록 하나를 옆으로 넘기는 행동의 설명: 안에 보이는 글자로 어느 목록인지 알려 준다 */
    private fun sideAction(snap: ScreenSnapshot, list: UiElement): String {
        if (snap.isPage(list)) return "옆 페이지로 넘기기: 화면 전체가 다음 탭 페이지로 바뀐다 (지금 탭이 아니라 옆 탭에 있을 듯할 때만)"
        val labels = snap.labelsIn(list)
        val which = if (labels.isEmpty()) "가로 목록(위에서 ${list.bounds.top}px)" else labels.joinToString("·") { "'$it'" } + "이(가) 있는 가로 목록"
        return "옆으로 넘기기: $which 의 다음 항목 보기 (찾는 것이 카드 줄·배너 안 오른쪽에 숨어 있을 듯할 때)"
    }
    private const val MAX_GOAL_MS = 120_000L

    /** 목표 복구에서 막다른 곳이라 되돌아가는 최대 횟수 */
    private const val MAX_GOAL_BACKS = 2

    /** 목표 복구에서 클라우드 답이 갈렸을 때 가장 높은 것을 누를 최소 확률 (none이 거의 0일 때) */
    private const val GOAL_SPLIT = 0.3f

    /**
     * 목표 문장과 지금 화면을 주고 "목표를 이루려면 지금 무엇을 누를까?"를 되풀이한다.
     * 누를 때마다: 확인 글자가 나오면 도착, 레시피 단계 요소가 보이면 그 단계로 복귀, 화면이 그대로면 그 요소는 빼고 다시.
     * 화면을 바꾼 누르기는 상태 머신에 넣도록 알린다(잘못 간 길도 지도로는 맞는 정보).
     * 다른 앱이 열리면 뒤로 돌아오고 그 요소는 뺀다. 결제·구매·삭제 같은 버튼은 후보에 없다
     */
    override suspend fun reachGoal(ctx: GoalContext): GoalOutcome {
        val service = ctx.service
        val (eng, why) = engines(service, ctx.recipe)
        if (eng == null) return GoalOutcome.Failed(why!!)
        ctx.note("목표 복구 시작 ${eng.desc}: ${ctx.situation}")
        val deadline = System.currentTimeMillis() + MAX_GOAL_MS
        val taps = mutableListOf<String>()
        val noEffect = mutableSetOf<String>()
        // 화면(구조)마다 이미 누른 것: 같은 화면에서 같은 것을 또 누르지 않는다 (YouTube 홈에서 '홈'을 세 번 누름, QA.md T)
        val triedOn = mutableListOf<Pair<ScreenHint, String>>()
        val block = blockedMatcher(service)
        val blockedSeen = mutableSetOf<String>()
        var asks = 0
        var backs = 0
        var waits = 0
        // 행동마다 결과 (PokeClaw처럼 누른 뒤 새로 보인 것을 알려 줘서 AI가 길이 맞는지 판단하게)
        val history = mutableListOf<String>()
        val scrolledOn = mutableListOf<ScreenHint>()
        val scrolledUpOn = mutableListOf<ScreenHint>()
        // 가로 목록마다 넘긴 횟수 (화면 구조 + 목록 안 글자로 가름)
        val swiped = mutableListOf<Pair<ScreenHint, List<String>>>()
        // 시작할 때 이미 보이던 앞 단계 요소는 "새로 나타남"이 아니다
        val startSnap = ScreenReader.snapshot(service)
        val seenAtStart = ctx.resume.filter { !it.ahead && startSnap.find(it.target) != null }.map { it.index }.toSet()

        /** 레시피 경로로 돌아올 단계 (요소가 보이거나, 움직인 뒤 그 단계 화면에 옴). 무조건 목표까지 가지 않고 경로에 닿으면 레시피에 맡긴다 */
        fun resumeOn(snap: ScreenSnapshot): Pair<ResumePoint, String>? {
            val moved = history.isNotEmpty()
            ctx.resume.firstOrNull { it.ahead && snap.find(it.target) != null }?.let { return it to "요소가 보임" }
            if (moved) ctx.resume.firstOrNull { !it.ahead && it.index !in seenAtStart && snap.find(it.target) != null }
                ?.let { return it to "앞 단계 요소가 다시 나타남" }
            if (moved) {
                val here = ScreenPrint.of(snap).hint()
                // 제목이나 선택된 탭이 있는 화면만: 액티비티만으로는 같은 앱의 다른 화면·팝업도 같게 나온다
                // (YouTube '셔플' 단계 화면이 '팝업 창'(제목·탭 없음)이라 재생목록 카드 ⋮ 메뉴를 그 화면으로 봄, QA.md T)
                ctx.resume.firstOrNull { p ->
                    val h = p.screen
                    p.ahead && h != null && h.activity != null && (h.heading != null || h.selected.isNotEmpty()) && h.sameScreen(here)
                }
                    ?.let { return it to "그 단계 화면(${it.screen!!.name})에 옴" }
            }
            return null
        }

        /**
         * 막다른 곳(누를 게 없음, AI가 못 고름)이면 한 걸음 되돌아가서 다른 것을 고르게 한다. 방금 누른 것은 그 화면에서 다시 안 누른다([triedOn]).
         * YouTube 재생목록 카드의 ⋮ 메뉴가 '삭제·수정'뿐이라 멈춘 적 있음 (QA.md T). 팝업이면 시스템 뒤로, 아니면 ←, 없으면 시스템 뒤로
         */
        suspend fun backOut(snap: ScreenSnapshot, why: String): Boolean {
            // 들어온 길이 없으면 팝업일 때만 (앱 첫 화면에서 시스템 뒤로는 앱을 닫는다)
            if ((taps.isEmpty() && !snap.popup) || backs >= MAX_GOAL_BACKS) return false
            val up = snap.elements.firstOrNull { it.clickable && it.desc.trim() in ScreenHint.BACK_LABELS }
            val from = taps.lastOrNull()?.let { "'$it' 전으로" } ?: "팝업을 닫고"
            ctx.note("$why → $from 되돌아가서 다른 길")
            if (!snap.popup && up != null) service.tap(up) else service.back()
            delay(1500)
            ctx.acted(snap, "back", ScreenReader.snapshot(service))
            backs++
            history += "$why → 뒤로 → ${ScreenPrint.of(ScreenReader.snapshot(service)).name}"
            if (taps.isNotEmpty()) taps.removeAt(taps.lastIndex)
            return true
        }

        while (true) {
            ctx.checkpoint()
            ctx.reached()?.let { return GoalOutcome.Reached("목표 도착 ($it)" + path(taps), taps.toList()) }
            val snap = waitForApp(service, ctx.expectedPackage, ctx.checkpoint)
                ?: return GoalOutcome.Failed("레시피의 앱(${ctx.expectedPackage})이 화면 앞에 없어 멈춤" + path(taps))
            resumeOn(snap)?.let { (p, why) -> return GoalOutcome.Resume("레시피 ${p.index + 1}단계로 복귀: $why" + path(taps), p.index, taps.toList()) }
            ctx.takeover?.invoke(snap, history.isNotEmpty())?.let { return GoalOutcome.Resume(it + path(taps), -1, taps.toList()) }
            if (taps.size >= MAX_GOAL_TAPS || asks >= MAX_GOAL_ASKS) return GoalOutcome.Failed("${taps.size}번 눌렀지만 목표에 닿지 못함" + path(taps))
            if (System.currentTimeMillis() > deadline) return GoalOutcome.Failed("${MAX_GOAL_MS / 1000}초를 넘어 멈춤" + path(taps))

            val here = ScreenPrint.of(snap).hint()
            val selectedTabs = here.selected.map(ScreenHint::normTab).toSet()
            val cands = candidates(snap, block, blockedSeen, ctx.note).filter { c ->
                c.label.isNotEmpty() && c.label !in noEffect &&
                    // 이미 선택된 탭은 눌러도 그 화면 그대로 (내용만 새로 고침)
                    !c.element.selected && ScreenHint.normTab(c.label) !in selectedTabs &&
                    triedOn.none { (h, l) -> l == c.label && h.sameScreen(here) }
            }
            if (cands.size < MIN_LABELED) {
                if (backOut(snap, "누를 만한 것이 거의 없는 화면")) continue
                return GoalOutcome.Failed("글자 있는 요소가 거의 없는 화면이라 목표 복구를 못 함 (게임 화면은 아직)" + path(taps))
            }
            asks++
            val up = snap.elements.firstOrNull { it.clickable && it.desc.trim() in ScreenHint.BACK_LABELS }
            val sideLists = snap.horizontalScrollables().take(MAX_SIDE_LISTS)
                .filter { l -> swiped.count { (h, ls) -> h.sameScreen(here) && ls == snap.labelsIn(l) } < MAX_GOAL_SWIPES }
            val sideKeys = sideLists.mapIndexed { i, l -> "swipe_${i + 1}" to l }.toMap()
            val actions = buildMap {
                // 앱 첫 화면에서 시스템 뒤로는 앱을 닫으므로: 팝업이거나 ←가 있거나 이미 들어온 길이 있을 때만
                if (snap.popup || up != null || taps.isNotEmpty()) put("back", GOAL_ACTIONS.getValue("back"))
                val main = snap.mainScrollable()
                if (main != null && scrolledOn.count { it.sameScreen(here) } < MAX_GOAL_SCROLLS) put("scroll", GOAL_ACTIONS.getValue("scroll"))
                // 위로는 이 화면을 아래로 넘긴 뒤에만 (처음부터 위로 넘길 것은 없다)
                if (main != null && scrolledOn.any { it.sameScreen(here) } && scrolledUpOn.count { it.sameScreen(here) } < MAX_GOAL_SCROLLS) put("scroll_up", GOAL_ACTIONS.getValue("scroll_up"))
                sideKeys.forEach { (k, l) -> put(k, sideAction(snap, l)) }
                if (waits < MAX_GOAL_WAITS) put("wait", GOAL_ACTIONS.getValue("wait"))
            }
            val pick = when (val p = goalPick(ctx, eng, snap, cands, history, noEffect, asks, actions)) {
                null -> {
                    if (backOut(snap, "AI가 이 화면에서 고를 것이 없다고 함")) continue
                    return GoalOutcome.Failed("AI가 목표로 갈 요소를 고르지 못함" + path(taps))
                }
                // 확인 단계가 없는 레시피만: AI가 다 됐다고 판단 (검증할 글자가 없어 덜 확실함)
                Pick.Done -> return GoalOutcome.Reached("AI가 목표를 이뤘다고 판단 (확인 단계가 없어 검증 못 함)" + path(taps), taps.toList())
                is Pick.Act -> {
                    when (p.name) {
                        "back" -> {
                            ctx.note("[목표 $asks] AI: 뒤로")
                            if (!snap.popup && up != null) service.tap(up) else service.back()
                            delay(1500)
                            ctx.acted(snap, "back", ScreenReader.snapshot(service))
                            // 뒤로 간 길은 배울 길에서 뺀다
                            if (taps.isNotEmpty()) taps.removeAt(taps.lastIndex)
                        }
                        "scroll" -> {
                            ctx.note("[목표 $asks] AI: 아래로 넘김")
                            scrolledOn += here
                            service.scroll(snap.mainScrollable(), forward = true)
                            delay(1000)
                            ctx.acted(snap, "scroll", ScreenReader.snapshot(service))
                        }
                        "scroll_up" -> {
                            ctx.note("[목표 $asks] AI: 위로 넘김")
                            scrolledUpOn += here
                            service.scroll(snap.mainScrollable(), forward = false)
                            delay(1000)
                            ctx.acted(snap, "scroll", ScreenReader.snapshot(service))
                        }
                        in sideKeys -> {
                            val list = sideKeys.getValue(p.name)
                            val labels = snap.labelsIn(list)
                            ctx.note("[목표 $asks] AI: 옆으로 넘김 (${labels.joinToString("·").ifEmpty { list.toLine() }})")
                            swiped += here to labels
                            if (!service.swipeSideways(list, next = true)) ctx.note("옆으로 넘기기 실패")
                            delay(1000)
                            ctx.acted(snap, "scroll", ScreenReader.snapshot(service))
                        }
                        else -> {
                            ctx.note("[목표 $asks] AI: 기다림")
                            waits++
                            delay(3000)
                        }
                    }
                    val now = ScreenReader.snapshot(service)
                    history += "${actions.getValue(p.name).substringBefore(" (")} → ${ScreenPrint.of(now).name}" + newOn(snap, now)
                    continue
                }
                is Pick.Tap -> p.c
            }
            val before = ScreenPrint.of(snap)
            val beforeSig = signature(snap)
            ctx.note("[목표 $asks] '${pick.label}' 누름 (화면 ${before.name})")
            triedOn += here to pick.label
            if (!service.tap(pick.element)) return GoalOutcome.Failed("'${pick.label}' 누르기 실패" + path(taps))
            delay(2000)
            val after = ScreenReader.snapshot(service)
            if (after.foregroundPackage != snap.foregroundPackage && after.foregroundPackage != null && after.foregroundPackage != "com.android.systemui") {
                ctx.note("'${pick.label}' 을(를) 누르니 다른 앱(${after.foregroundPackage})이 열림 → 뒤로 가고 빼고 다시")
                noEffect += pick.label
                service.back()
                delay(1500)
                continue
            }
            val reachedNow = ctx.reached()
            if (signature(after) == beforeSig && reachedNow == null) {
                ctx.note("'${pick.label}' 을(를) 눌러도 화면이 그대로 → 빼고 다시")
                noEffect += pick.label
                continue
            }
            history += "'${pick.label}' 누름 → ${ScreenPrint.of(after).name}" + newOn(snap, after)
            taps += pick.label
            ctx.moved(before.hint(), pick.label, ScreenPrint.of(after).hint())
            ctx.acted(snap, pick.label, after)
            if (reachedNow != null) return GoalOutcome.Reached("목표 도착 ($reachedNow)" + path(taps), taps.toList())
        }
    }

    private fun path(taps: List<String>) = if (taps.isEmpty()) "" else " — AI가 누른 길: ${taps.joinToString(" → ")}"

    /** AI의 답: 누를 요소, 또는 "다 됐다" (확인 단계가 없는 레시피에서만) */
    /** 행동 뒤 새로 보인 글자 (짧은 것만 6개까지) */
    private fun newOn(before: ScreenSnapshot, after: ScreenSnapshot): String {
        val old = before.elements.map(::labelOf).toSet()
        val added = after.elements.map(::labelOf).filter { it.isNotEmpty() && it.length <= 20 && it !in old }.distinct().take(6)
        return if (added.isEmpty()) " (새로 보인 것 없음)" else " (새로 보임: ${added.joinToString(", ")})"
    }

    private sealed class Pick {
        class Tap(val c: Cand) : Pick()
        /** 요소 말고 행동 ([GOAL_ACTIONS], 옆으로 넘기기 `swipe_N`) */
        class Act(val name: String) : Pick()
        object Done : Pick()
    }

    private suspend fun goalPick(
        ctx: GoalContext, eng: Engines, snap: ScreenSnapshot, cands: List<Cand>, history: List<String>, noEffect: Set<String>, ask: Int,
        actions: Map<String, String>,
    ): Pick? {
        val canFinish = ctx.allowDone
        val pool = cands.take(MAX_CHOICES)
        val text = buildString {
            append("너는 휴대폰 자동화 도우미다. 레시피 '").append(ctx.recipe.name).append("' 실행 중이다.\n")
            append("레시피 목표: ").append(ctx.recipe.goal.ifBlank { ctx.recipe.name }).append('\n')
            append("레시피 흐름:\n").append(ctx.flow).append('\n')
            append(ctx.situation).append('\n')
            ctx.verify?.let { append("성공하면 화면에 나오는 글자: ").append(query(it)).append('\n') }
            append("지금 화면: ").append(ScreenPrint.of(snap).name).append('\n')
            if (history.isNotEmpty()) {
                append("지금까지 한 것과 결과:\n")
                history.forEachIndexed { k, h -> append(k + 1).append(". ").append(h).append('\n') }
            }
            if (noEffect.isNotEmpty()) append("눌러도 변화 없던 것: ").append(noEffect.joinToString()).append('\n')
            append("현재 화면 요소:\n")
            pool.forEach { append(it.key).append(": ").append(describe(it, snap)).append('\n') }
            if (actions.isNotEmpty()) {
                append("요소 말고 할 수 있는 행동:\n")
                actions.forEach { (k, d) -> append(k).append(": ").append(d).append('\n') }
            }
        }
        val ask1 = "\n레시피 흐름과 목표, 지금까지의 결과를 보고, 막힌 단계의 요소가 있을 화면으로 가거나 목표를 이루려면 지금 할 것 하나만 답하라 (요소 번호 또는 행동 이름). " +
            "막힌 요소가 어느 화면에 있을지 목표와 녹화 때 화면으로 추론해서 그쪽으로 간다. 이미 선택된 탭이나 지금 화면을 다시 여는 것은 고르지 않는다. 이벤트 참여·동의·확인이 필요하면 그것을 고른다. " +
            (if (canFinish) "목표가 이미 이뤄졌으면 done. " else "") + "알맞은 것이 없으면 none."
        // 목표 복구는 여러 단계를 내다봐야 해서 작은 로컬 모델(Gemma E2B)이 약하다: 자동이면 클라우드 먼저, 클라우드 오류일 때만 로컬
        // (S25: Gemma는 이미 선택된 '홈'을 반복하거나 '만들기'를 골랐고, 같은 질문에 클라우드는 내 페이지 → 재생목록 → 셔플로 감, QA.md T)
        if (eng.useCloud) {
            when (val c = goalCloud(ctx, eng, snap, pool, text, canFinish, ask, actions)) {
                GoalAnswer.Error -> if (!eng.useLocal) return null
                is GoalAnswer.Got -> return c.pick
            }
        }
        return goalLocal(ctx, pool, text + ask1, canFinish, ask, actions)
    }

    private sealed class GoalAnswer {
        class Got(val pick: Pick?) : GoalAnswer()
        object Error : GoalAnswer()
    }

    private suspend fun goalLocal(ctx: GoalContext, pool: List<Cand>, prompt: String, canFinish: Boolean, ask: Int, actions: Map<String, String>): Pick? {
        io.nyangmeong.smartroutine.runner.RunStorage.saveText(
            service(ctx), "runs", "${io.nyangmeong.smartroutine.runner.RunStorage.timestamp()}_${ctx.recipe.id}_goal_r$ask.txt", prompt,
        )
        val t = System.currentTimeMillis()
        val answer = try {
            GemmaLocal.generate(ctx.service, prompt, null, 6, ctx.note, (listOf("e[0-9]+", "none") + actions.keys + (if (canFinish) listOf("done") else emptyList())).joinToString("|"))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ctx.note("[목표 $ask] 로컬 Gemma 오류: ${e.message}")
            null
        }
        if (answer != null) {
            ctx.note("[목표 $ask] 로컬 Gemma (${System.currentTimeMillis() - t}ms): $answer")
            if (answer == "done" && canFinish) return Pick.Done
            if (answer in actions) return Pick.Act(answer)
            pool.firstOrNull { it.key == answer }?.let { return Pick.Tap(it) }
        }
        return null
    }

    private suspend fun goalCloud(
        ctx: GoalContext, eng: Engines, snap: ScreenSnapshot, pool: List<Cand>, text: String, canFinish: Boolean, ask: Int,
        actions: Map<String, String>,
    ): GoalAnswer {
        val img = if (eng.settings.sendScreenshot) ctx.screenshot() else null
        val choices = pool.map { Choice(it.key, describe(it, snap)) } + actions.map { (k, d) -> Choice(k, d) } + Choice("none", "할 것이 없음") +
            (if (canFinish) listOf(Choice("done", "목표가 이미 이뤄졌다")) else emptyList())
        val a = try {
            CloudDecider.decide(eng.settings, text, img, listOf(CloudDecider.Question("tap", "목표를 이루려면 지금 무엇을 해야 하나? (요소를 누르거나 행동)", choices))).getValue("tap")
        } catch (e: AiException) {
            ctx.note("[목표 $ask] 클라우드 오류: ${e.message}" + if (eng.useLocal) " → 로컬로" else "")
            return GoalAnswer.Error
        }
        val names = pool.associate { it.key to "'${it.label}'" }
        ctx.note("[목표 $ask] 클라우드: ${a.top(3, names)}${if (img != null) " (스크린샷 포함)" else ""}")
        // 목표로 가는 길은 여럿일 수 있다 (재생목록 카드 0.45 / 그 카드의 ⋮ 0.49, 둘 다 맞는 길, QA.md T).
        // "누를 게 없다"가 거의 0이면 반을 못 넘어도 가장 높은 것을 누른다. 틀리면 다음 질문에서 고친다
        val noneP = a.probabilities["none"] ?: 0f
        if (a.selected == "none" || (a.probability < CLOUD_ACT && !(a.probability >= GOAL_SPLIT && noneP <= 0.1f))) return GoalAnswer.Got(null)
        if (a.selected == "done" && canFinish) return GoalAnswer.Got(Pick.Done)
        if (a.selected in actions) return GoalAnswer.Got(Pick.Act(a.selected))
        return GoalAnswer.Got(pool.firstOrNull { it.key == a.selected }?.let { Pick.Tap(it) })
    }

    private fun service(ctx: GoalContext) = ctx.service.applicationContext

    // ── 공통 ──

    /** 설정 탭 "AI가 누르지 않는 버튼" ([BlockedWords]) */
    private fun blockedMatcher(context: android.content.Context) = BlockedWords.Matcher(AiSettings.load(context).blocked)

    /**
     * 글자가 있거나 누를 수 있는 요소. 같은 글자는 하나만 (WebView는 같은 글자가 겹겹이 나온다).
     * 누르지 않을 버튼([block])은 빼고, 처음 뺀 글자는 실행 기록에 남긴다([shown]에 모음)
     */
    private fun candidates(snap: ScreenSnapshot, block: BlockedWords.Matcher, shown: MutableSet<String>, note: (String) -> Unit): List<Cand> {
        val seen = HashSet<String>()
        return snap.elements.mapNotNull { e ->
            if (e.bounds.isEmpty) return@mapNotNull null
            var label = labelOf(e)
            var labelEl = e
            if (label.isEmpty() && e.clickable) {
                snap.elements.firstOrNull { it.index > e.index && e.bounds.contains(it.bounds) && labelOf(it).isNotEmpty() }?.let {
                    label = labelOf(it)
                    labelEl = it
                }
            }
            if (label.isEmpty() && !e.clickable) return@mapNotNull null
            block.hit(label)?.let { w ->
                if (shown.add(label)) note("AI 선택지에서 뺌: '$label' (누르지 않는 버튼 '$w')")
                return@mapNotNull null
            }
            if (!seen.add(label.ifEmpty { "#${e.index}" })) return@mapNotNull null
            Cand("e${e.index}", e, label, labelEl, e.clickable || hasClickableParent(e))
        }
    }

    /** 글자 요소 자체는 못 눌러도 부모가 누를 수 있으면 누를 수 있는 것 (탭은 부모 ACTION_CLICK으로 누른다) */
    private fun hasClickableParent(e: UiElement): Boolean {
        var n = runCatching { e.node.parent }.getOrNull()
        repeat(4) {
            if (n == null) return false
            if (n!!.isClickable) return true
            n = runCatching { n!!.parent }.getOrNull()
        }
        return false
    }

    /**
     * 녹화 때 화면과 지금 화면이 다를 때만 알려 준다 (같으면 군더더기: 현재 화면 이름만 넣었을 때
     * Gemma가 탭을 고르는 쪽으로 쏠린 적이 있어 꼭 필요할 때만, QA.md I5)
     */
    private fun screenContext(ctx: RecoveryContext, snap: ScreenSnapshot): String? {
        val h = ctx.step.screen ?: return null
        val now = ScreenPrint.of(snap)
        if (now.matches(h)) return null
        return "주의: 이 단계는 원래 '${h.name}' 화면에서 하는 것인데, 지금은 '${now.name}' 화면이다. 원래 화면으로 가는 요소가 있으면 그것을 고른다."
    }

    private fun homePackage(ctx: RecoveryContext): String? = runCatching {
        ctx.service.packageManager.resolveActivity(
            android.content.Intent(android.content.Intent.ACTION_MAIN).addCategory(android.content.Intent.CATEGORY_HOME), 0,
        )?.activityInfo?.packageName
    }.getOrNull()

    /** 화면이 바뀌었는지 비교용: 앱과 보이는 글자들 */
    private fun signature(snap: ScreenSnapshot) =
        snap.foregroundPackage + "|" + snap.elements.map { "${labelOf(it)}@${it.bounds.top / 50}" }.filter { !it.startsWith("@") }.sorted().joinToString("|")

    private fun labelOf(e: UiElement) = e.text.ifBlank { e.desc }.trim().replace('\n', ' ').take(80)

    private fun describe(c: Cand, snap: ScreenSnapshot): String = buildString {
        val e = c.element
        append(e.className.substringAfterLast('.'))
        if (c.label.isNotEmpty()) append(" '").append(c.label).append('\'')
        else if (e.resourceId.isNotEmpty()) append(" id=").append(e.resourceId.substringAfter(":id/"))
        if (c.clickable) append(" (누를 수 있음)")
        val h = snap.elements.maxOfOrNull { it.bounds.bottom }?.takeIf { it > 0 }
        if (h != null) {
            val y = e.bounds.centerY().toFloat() / h
            append(if (y < 0.2f) ", 위쪽" else if (y < 0.8f) ", 가운데" else ", 아래쪽")
        }
    }

    /** 레시피 조건의 글자들 */
    private fun query(s: Selector) = (s.textAny + s.textContains).distinct().joinToString(" / ")

    private fun localPrompt(run: Run, snap: ScreenSnapshot, pool: List<Cand>) = buildString {
        val ctx = run.ctx
        append("너는 휴대폰 자동화 도우미다. 레시피 '").append(ctx.recipe.name).append("' 실행 중이다.\n")
        if (ctx.recipe.goal.isNotBlank()) append("레시피 목표: ").append(ctx.recipe.goal).append('\n')
        append("지금 단계는 '").append(run.query.ifBlank { ctx.step.target.toString() }).append("' 을(를) 누르는 것인데, 그 글자를 화면에서 찾지 못했다.\n")
        screenContext(ctx, snap)?.let { append(it).append('\n') }
        ctx.nextStep?.let { append("다음 단계: ").append(it.label).append('\n') }
        if (run.tried.isNotEmpty()) append("이미 눌러 본 것: ").append(run.tried.joinToString()).append('\n')
        append("현재 화면 요소:\n")
        pool.forEach { append(it.key).append(": ").append(describe(it, snap)).append('\n') }
        append("\n지금 눌러야 할 요소 번호 하나만 답하라. 찾던 것과 같은 역할의 요소가 있으면 그것을, ")
        append("팝업·동의·안내가 가로막고 있으면 그것을 닫거나 확인·동의할 요소를 고른다. 알맞은 것이 없으면 none.")
    }

    private fun situation(run: Run, snap: ScreenSnapshot, cands: List<Cand>, grid: Boolean) = buildString {
        val ctx = run.ctx
        append("휴대폰 앱 자동화 레시피 '").append(ctx.recipe.name).append("' 실행 중.\n")
        if (ctx.recipe.goal.isNotBlank()) append("목표: ").append(ctx.recipe.goal).append('\n')
        append("지금 단계: '").append(run.query.ifBlank { ctx.step.target.toString() }).append("' 요소를 누르기. 그런데 화면에서 찾지 못했다.\n")
        screenContext(ctx, snap)?.let { append(it).append('\n') }
        ctx.nextStep?.let { append("다음 단계: ").append(it.label).append('\n') }
        if (run.tried.isNotEmpty()) append("이미 눌러 본 것: ").append(run.tried.joinToString()).append('\n')
        append("현재 앱: ").append(snap.foregroundPackage).append(", 화면: ").append(ScreenPrint.of(snap).name).append('\n')
        if (grid) {
            append("화면에 글자 정보가 거의 없어 스크린샷을 함께 보낸다. 스크린샷을 가로 $GRID_COLS × 세로 $GRID_ROWS 칸으로 나눠 생각한다.\n")
        } else {
            append("화면 요소 목록:\n")
            cands.take(MAX_CHOICES * 2).forEach { append(it.key).append(": ").append(describe(it, snap)).append('\n') }
        }
    }

    private fun gridChoices(): List<Choice> = buildList {
        for (r in 0 until GRID_ROWS) for (c in 0 until GRID_COLS) {
            add(Choice("g${r}_$c", "위에서 ${r + 1}번째 줄(전체 $GRID_ROWS 줄), 왼쪽에서 ${c + 1}번째 칸(전체 $GRID_COLS 칸)"))
        }
    }

    /** [cell]은 0부터, 왼쪽 위에서 오른쪽으로 */
    private fun cellCenter(cell: Int, w: Int, h: Int): Pair<Float, Float> {
        val r = cell / GRID_COLS
        val c = cell % GRID_COLS
        return (c + 0.5f) * w / GRID_COLS to (r + 0.5f) * h / GRID_ROWS
    }

    /** 찾던 요소를 다음부터 바로 찾을 수 있게 조건에 그 글자를 더한다 (다시 찾아봐서 같은 요소가 나올 때만) */
    /** 저장할 새 찾기 조건 (만들 수 없으면 null) */
    private fun learnTarget(ctx: RecoveryContext, e: UiElement, snap: ScreenSnapshot): Selector? {
        val old = ctx.step.target
        val label = labelOf(e)
        var sel = when {
            label.isNotEmpty() && label.length <= LABEL_MAX -> Selector(textAny = (old.textAny + label).distinct())
            label.isNotEmpty() -> Selector(textContains = (old.textContains + label.take(20)).distinct())
            e.resourceId.isNotEmpty() && Selector.isStableId(e.resourceId) -> Selector(resourceId = e.resourceId)
            else -> {
                ctx.note("레시피 개선 건너뜀: 고른 요소에 글자도 고정 id도 없음")
                return null
            }
        }
        val idx = snap.findAll(sel).indexOf(e)
        if (idx < 0) {
            ctx.note("레시피 개선 건너뜀: 새 조건으로 같은 요소가 다시 찾아지지 않음 ($sel)")
            return null
        }
        if (idx > 0) sel = sel.copy(index = idx)
        ctx.learn(Improvement.UpdateTarget(ctx.path, sel, "${stepNo(ctx)}단계 찾기 조건: $old → $sel"))
        return sel
    }

    private fun learnDismissed(run: Run) {
        run.dismissed.distinct().filter { it.length <= LABEL_MAX }.forEach {
            run.ctx.learn(Improvement.InsertDismiss(run.ctx.path, it, "${stepNo(run.ctx)}단계 앞에 추가: '$it' 보이면 누르기"))
        }
    }

    /**
     * 글자가 비슷한지: 띄어쓰기 무시하고 한쪽이 다른 쪽을 품을 때만 ('셔플' ↔ '셔플 재생').
     * 글자가 몇 개 겹치는 것만으로는 안 된다 (짧은 한글은 우연히 겹침). [b]는 "A / B" 처럼 여러 개일 수 있다
     */
    private fun similar(a: String, b: String): Boolean {
        val x = a.filterNot(Char::isWhitespace).lowercase()
        if (x.isEmpty()) return false
        return b.split(" / ").map { it.filterNot(Char::isWhitespace).lowercase() }.any { y -> y.isNotEmpty() && (x.contains(y) || y.contains(x)) }
    }

    private fun stepNo(ctx: RecoveryContext) = ctx.path.joinToString(".") { (it + 1).toString() }
}
