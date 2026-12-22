package io.nyangmeong.smartroutine.ai

import io.nyangmeong.smartroutine.recipe.AiMode
import io.nyangmeong.smartroutine.recipe.Selector
import io.nyangmeong.smartroutine.runner.RecoveryContext
import io.nyangmeong.smartroutine.runner.RecoveryOutcome
import io.nyangmeong.smartroutine.runner.StepRecovery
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
 * 결제·구매·삭제처럼 되돌릴 수 없는 버튼은 선택지에서 뺀다.
 */
object AiRecovery : StepRecovery {
    private const val MAX_ROUNDS = 4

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

    private val DANGEROUS = listOf(
        "결제", "구매", "삭제", "탈퇴", "해지", "송금", "주문", "제거", "초기화",
        "pay", "buy", "purchase", "delete", "uninstall", "remove", "order", "reset",
    )

    private val ACTIONS = listOf(
        Choice("target", "찾던 요소가 화면에 있다 (글자가 조금 다르거나 같은 역할의 버튼 포함)"),
        Choice("obstacle", "팝업·안내·동의·광고·업데이트 같은 다른 화면이 가로막고 있어 먼저 닫기/확인/동의를 눌러야 한다"),
        Choice("scroll", "찾는 요소가 화면 아래쪽에 숨어 있어 아래로 넘겨야 한다"),
        Choice("back", "엉뚱한 화면이라 뒤로 가야 한다"),
        Choice("wait", "화면이 아직 불러오는 중이다"),
        Choice("give_up", "이 화면에서는 해결할 수 없다"),
    )

    private class Cand(val key: String, val element: UiElement, val label: String)

    /** 한 번의 복구 동안 쌓이는 상태 */
    private class Run(val ctx: RecoveryContext, val settings: AiSettings.Values, val useLocal: Boolean, val useCloud: Boolean, val query: String) {
        /** 라운드마다 본 화면. 바뀐 화면이 앞에서 본 화면으로 돌아오면 맴도는 것 (A→B→A) */
        val visited = mutableListOf<String>()

        /** 눌러서 치운 화면의 글자 (실행이 성공하면 "보이면 누르기"로 레시피에 추가) */
        val dismissed = mutableListOf<String>()

        /** 이미 눌러 본 요소 (같은 것을 또 누르며 맴돌지 않게 AI에게 알려준다) */
        val tried = mutableListOf<String>()

        /**
         * 고르지 못하게 뺄 글자: 레시피의 다른 단계가 누르는 것(예: 이미 누른 '혜택' 탭)과, 눌러도 화면이 안 바뀐 것.
         * 작은 모델은 목표 문장에 나온 글자(혜택)를 고르기 쉽다: QA.md G1
         */
        val excluded: MutableSet<String> = ctx.recipe.steps
            .filterIsInstance<io.nyangmeong.smartroutine.recipe.Step.Tap>()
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

    override suspend fun recover(ctx: RecoveryContext): RecoveryOutcome {
        val service = ctx.service
        val settings = AiSettings.load(service)
        if (!settings.enabled) return RecoveryOutcome(false, "AI 복구 꺼짐 (앱 설정)")
        val mode = ctx.recipe.ai ?: settings.mode
        val modeFrom = if (ctx.recipe.ai != null) "레시피 설정" else "앱 기본값"
        if (mode == AiMode.OFF) return RecoveryOutcome(false, "AI 복구 꺼짐 (레시피 설정)")
        val localReady = GemmaLocal.isReady(service)
        val useLocal = mode != AiMode.CLOUD && localReady
        val useCloud = mode != AiMode.LOCAL && settings.cloudReady
        if (!useLocal && !useCloud) {
            return RecoveryOutcome(
                false,
                when (mode) {
                    AiMode.LOCAL -> "AI 복구 불가: 로컬만 쓰도록 설정됐는데($modeFrom) 로컬 모델이 없음"
                    AiMode.CLOUD -> "AI 복구 불가: 클라우드만 쓰도록 설정됐는데($modeFrom) API 키가 없음"
                    else -> "AI 복구 불가: 로컬 모델도 클라우드 키도 없음 (메인 화면 'AI 복구'에서 설정)"
                },
            )
        }
        val run = Run(ctx, settings, useLocal, useCloud, query(ctx.step.target))
        ctx.note("AI 복구 시작 [${mode.label}, $modeFrom] (로컬=${if (useLocal) "Gemma" else "안 씀"}, 클라우드=${if (useCloud) settings.cloudModel else "안 씀"}), 찾는 것: '${run.query}'")
        val deadline = System.currentTimeMillis() + MAX_RECOVERY_MS

        for (round in 1..MAX_ROUNDS) {
            ctx.checkpoint()
            if (System.currentTimeMillis() > deadline) return RecoveryOutcome(false, "AI 복구가 ${MAX_RECOVERY_MS / 1000}초를 넘어 멈춤")
            val snap = ScreenReader.snapshot(service)

            // 갇힘 방지: 다른 화면으로 갔다가 앞에서 본 화면으로 돌아왔으면 맴도는 중
            val sig = signature(snap)
            if (sig != run.visited.lastOrNull() && sig in run.visited) {
                return RecoveryOutcome(false, "AI가 같은 화면들을 오가며 맴돌아 멈춤 (눌러 본 것: ${run.tried.joinToString()})")
            }
            run.visited += sig

            // 앞 라운드에서 가로막던 화면을 치웠더니 원래 요소가 보이는 경우
            snap.find(ctx.step.target)?.let { e ->
                ctx.note("원래 요소가 나타남: ${e.toLine()}")
                if (!service.tap(e)) return RecoveryOutcome(false, "원래 요소 누르기 실패")
                learnDismissed(run)
                return RecoveryOutcome(
                    true,
                    if (run.dismissed.isEmpty()) "기다리거나 넘겨서 원래 요소를 찾아 누름" else "가로막던 화면(${run.dismissed.joinToString()})을 닫고 원래 요소를 누름",
                )
            }

            val cands = candidates(snap).filter { it.label.isEmpty() || it.label !in run.excluded }
            val labeled = cands.count { it.label.isNotEmpty() }
            val step = if (labeled >= MIN_LABELED) readableScreen(run, round, snap, cands) else unreadableScreen(run, round, snap, cands)
            when (step) {
                is Step.Done -> return step.outcome
                Step.Next -> Unit
            }
        }
        return RecoveryOutcome(false, "AI가 ${MAX_ROUNDS}번 시도했지만 찾지 못함")
    }

    // ── 1. 접근성으로 읽히는 화면 ──

    private suspend fun readableScreen(run: Run, round: Int, snap: ScreenSnapshot, cands: List<Cand>): Step {
        val ctx = run.ctx
        if (run.useLocal) {
            val pool = cands.take(MAX_CHOICES)
            val prompt = localPrompt(run, snap, pool)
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
        if (!ctx.service.tap(pick.element)) return Step.Done(RecoveryOutcome(false, "$who 가 고른 $what 누르기 실패"))
        run.tried += what
        delay(1500)
        val after = ScreenReader.snapshot(ctx.service)
        if (after.foregroundPackage != before.foregroundPackage && after.foregroundPackage != null && after.foregroundPackage != "com.android.systemui") {
            // 광고·외부 링크 등으로 다른 앱이 열림 → 되돌아가고 그 요소는 뺀다
            ctx.note("$what 을(를) 누르니 다른 앱(${after.foregroundPackage})이 열림 → 뒤로 가고 빼고 다시")
            ctx.service.back()
            delay(1500)
            run.excluded += pick.label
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
        learnTarget(ctx, pick.element, before)
        learnDismissed(run)
        return Step.Done(RecoveryOutcome(true, "$who 가 $what 을(를) 찾아 누름"))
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
                service.back()
                delay(1500)
            }
            "wait" -> delay(2000)
            else -> return Step.Done(RecoveryOutcome(false, "클라우드 AI 판단: 이 화면에서는 해결할 수 없음"))
        }
        return Step.Next
    }

    // ── 공통 ──

    /** 글자가 있거나 누를 수 있는 요소. 같은 글자는 하나만 (WebView는 같은 글자가 겹겹이 나온다). 위험한 버튼은 뺀다 */
    private fun candidates(snap: ScreenSnapshot): List<Cand> {
        val seen = HashSet<String>()
        return snap.elements.mapNotNull { e ->
            if (e.bounds.isEmpty) return@mapNotNull null
            val label = labelOf(e)
            if (label.isEmpty() && !e.clickable) return@mapNotNull null
            val lower = label.lowercase()
            if (DANGEROUS.any { lower.contains(it) }) return@mapNotNull null
            if (!seen.add(label.ifEmpty { "#${e.index}" })) return@mapNotNull null
            Cand("e${e.index}", e, label)
        }
    }

    /** 화면이 바뀌었는지 비교용: 앱과 보이는 글자들 */
    private fun signature(snap: ScreenSnapshot) =
        snap.foregroundPackage + "|" + snap.elements.map { "${labelOf(it)}@${it.bounds.top / 50}" }.filter { !it.startsWith("@") }.sorted().joinToString("|")

    private fun labelOf(e: UiElement) = e.text.ifBlank { e.desc }.trim().replace('\n', ' ').take(80)

    private fun describe(c: Cand, snap: ScreenSnapshot): String = buildString {
        val e = c.element
        append(e.className.substringAfterLast('.'))
        if (c.label.isNotEmpty()) append(" '").append(c.label).append('\'')
        else if (e.resourceId.isNotEmpty()) append(" id=").append(e.resourceId.substringAfter(":id/"))
        if (e.clickable) append(" (누를 수 있음)")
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
        ctx.nextStep?.let { append("다음 단계: ").append(it.label).append('\n') }
        if (run.tried.isNotEmpty()) append("이미 눌러 본 것: ").append(run.tried.joinToString()).append('\n')
        append("현재 앱: ").append(snap.foregroundPackage).append('\n')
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
    private fun learnTarget(ctx: RecoveryContext, e: UiElement, snap: ScreenSnapshot) {
        val old = ctx.step.target
        val label = labelOf(e)
        var sel = when {
            label.isNotEmpty() && label.length <= LABEL_MAX -> Selector(textAny = (old.textAny + label).distinct())
            label.isNotEmpty() -> Selector(textContains = (old.textContains + label.take(20)).distinct())
            e.resourceId.isNotEmpty() && Selector.isStableId(e.resourceId) -> Selector(resourceId = e.resourceId)
            else -> {
                ctx.note("레시피 개선 건너뜀: 고른 요소에 글자도 고정 id도 없음")
                return
            }
        }
        val idx = snap.findAll(sel).indexOf(e)
        if (idx < 0) {
            ctx.note("레시피 개선 건너뜀: 새 조건으로 같은 요소가 다시 찾아지지 않음 ($sel)")
            return
        }
        if (idx > 0) sel = sel.copy(index = idx)
        ctx.learn(Improvement.UpdateTarget(ctx.path, sel, "${stepNo(ctx)}단계 찾기 조건: $old → $sel"))
    }

    private fun learnDismissed(run: Run) {
        run.dismissed.distinct().filter { it.length <= LABEL_MAX }.forEach {
            run.ctx.learn(Improvement.InsertDismiss(run.ctx.path, it, "${stepNo(run.ctx)}단계 앞에 추가: '$it' 보이면 누르기"))
        }
    }

    private fun stepNo(ctx: RecoveryContext) = ctx.path.joinToString(".") { (it + 1).toString() }
}
