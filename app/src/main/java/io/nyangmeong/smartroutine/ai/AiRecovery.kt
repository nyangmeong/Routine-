package io.nyangmeong.smartroutine.ai

import io.nyangmeong.smartroutine.recipe.AiMode
import io.nyangmeong.smartroutine.recipe.Machine
import io.nyangmeong.smartroutine.recipe.ScreenHint
import io.nyangmeong.smartroutine.recipe.Selector
import io.nyangmeong.smartroutine.runner.GoalContext
import io.nyangmeong.smartroutine.runner.GoalOutcome
import io.nyangmeong.smartroutine.runner.GoalRecovery
import io.nyangmeong.smartroutine.screen.ScreenPrint
import io.nyangmeong.smartroutine.screen.ScreenReader
import io.nyangmeong.smartroutine.screen.ScreenSnapshot
import io.nyangmeong.smartroutine.screen.UiElement
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay

/**
 * AI 목표 복구: 상태 머신의 길로 갈 수 없을 때 레시피 목표와 지금 화면을 주고 "지금 무엇을 할까?"를 되풀이한다.
 * 화면 요소 목록에서 번호 하나(또는 뒤로·넘기기·기다리기)만 답하게 해 작은 모델로도 안정적이게 한다.
 * 클라우드(Gemini Decision) 먼저, 키가 없거나 오류면 로컬 Gemma. 상태 머신이 이어받을 화면에 오면 멈춘다.
 *
 * 결제·구매·삭제·설치처럼 되돌릴 수 없는 버튼은 선택지에서 뺀다 (설정 탭 "AI가 누르지 않는 버튼", [BlockedWords]).
 * 글자 요소가 없는 화면(게임)은 아직 못 다룬다.
 */
object AiRecovery : GoalRecovery {
    /** 클라우드: 이 확률 이상일 때만 행동 */
    private const val CLOUD_ACT = 0.5f

    private const val MAX_CHOICES = 80

    /**
     * AI에게 보여 줄 요소. [element]는 누를 것, [labelEl]은 글자를 가진 것(레시피에 배울 것).
     * 글자 없는 누름 칸(카드 FrameLayout)은 안쪽 글자를 이름으로 삼는다: 그래야 작은 모델이
     * "누를 수 없는 '출석체크'"보다 "누를 수 있는 '발견' 탭"을 고르는 일이 없다 (QA.md I5)
     */
    private class Cand(val key: String, val element: UiElement, val label: String, val labelEl: UiElement, val clickable: Boolean)

    /** 이 레시피에 쓸 AI (앱 설정 + 레시피 설정). 쓸 수 없으면 이유 */
    internal class Engines(val settings: AiSettings.Values, val useLocal: Boolean, val useCloud: Boolean, val desc: String)

    internal fun engines(context: android.content.Context, recipe: Machine): Pair<Engines?, String?> {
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

    // ── 목표 복구: 레시피대로 안 될 때 목표를 보고 직접 누르며 간다 ──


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

    /** 목표 복구에서 막다른 곳이라 되돌아가는 최대 횟수 */
    private const val MAX_GOAL_BACKS = 2

    /** 목표 복구에서 클라우드 답이 갈렸을 때 가장 높은 것을 누를 최소 확률 (none이 거의 0일 때) */
    private const val GOAL_SPLIT = 0.3f

    /**
     * 목표 문장과 지금 화면을 주고 "목표를 이루려면 지금 무엇을 누를까?"를 되풀이한다.
     * 누를 때마다: 끝 상태가 보이면 도착, 상태 머신이 이어받을 화면이면 넘김, 화면이 그대로면 그 요소는 빼고 다시.
     * 행동마다 [GoalContext.acted]로 알려 상태 머신이 찾은 길을 배운다.
     * 다른 앱이 열리면 뒤로 돌아오고 그 요소는 뺀다. 결제·구매·삭제 같은 버튼은 후보에 없다
     */
    override suspend fun reachGoal(ctx: GoalContext): GoalOutcome {
        val service = ctx.service
        val (eng, why) = engines(service, ctx.machine)
        if (eng == null) return GoalOutcome.Failed(why!!)
        ctx.note("목표 복구 시작 ${eng.desc}: ${ctx.situation}")
        // 한 번 부를 때 제한 (레시피 limits: aiTaps·aiAsks·aiMs)
        val maxTaps = ctx.machine.limit("aiTaps").toInt()
        val maxAsks = ctx.machine.limit("aiAsks").toInt()
        val maxMs = ctx.machine.limit("aiMs")
        val deadline = System.currentTimeMillis() + maxMs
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
            ctx.takeover?.invoke(snap, history.isNotEmpty())?.let { return GoalOutcome.Resume(it + path(taps)) }
            if (taps.size >= maxTaps || asks >= maxAsks) return GoalOutcome.Failed("${taps.size}번 눌렀지만 목표에 닿지 못함" + path(taps))
            if (System.currentTimeMillis() > deadline) return GoalOutcome.Failed("${maxMs / 1000}초를 넘어 멈춤" + path(taps))

            val here = ScreenPrint.of(snap).hint()
            val selectedTabs = here.selected.map(ScreenHint::normTab).toSet()
            val cands = candidates(snap, block, blockedSeen, ctx.note).filter { c ->
                c.label.isNotEmpty() && c.label !in noEffect &&
                    // 이미 선택된 탭은 눌러도 그 화면 그대로 (내용만 새로 고침)
                    !c.element.selected && ScreenHint.normTab(c.label) !in selectedTabs &&
                    triedOn.none { (h, l) -> l == c.label && h.sameScreen(here) }
            }
            // 누를 수 있는 글자 요소가 하나도 없을 때만 (게임 화면). 버튼 둘뿐인 팝업("오늘 다시 보지 않기 / 닫기")도 물어본다 (QA.md AI1)
            if (cands.none { it.clickable }) {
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
                            ctx.acted(snap, io.nyangmeong.smartroutine.recipe.Learner.SWIPE, ScreenReader.snapshot(service))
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
            append("너는 휴대폰 자동화 도우미다. 레시피 '").append(ctx.machine.name).append("' 실행 중이다.\n")
            append("레시피 목표: ").append(ctx.machine.goal.ifBlank { ctx.machine.name }).append('\n')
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
            "막힌 요소가 어느 화면에 있을지 목표와 녹화 때 화면으로 추론해서 그쪽으로 간다. 이미 선택된 탭이나 지금 화면을 다시 여는 것은 고르지 않는다. 이벤트 참여·동의·확인이 필요하면 그것을 고른다. 광고·안내 팝업이 화면을 가리고 있으면 넘기거나 기다리지 말고 먼저 닫는다. " +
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
            service(ctx), "runs", "${io.nyangmeong.smartroutine.runner.RunStorage.timestamp()}_${ctx.machine.id}_goal_r$ask.txt", prompt,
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
            CloudDecider.decide(eng.settings, text, img, listOf(CloudDecider.Question("tap", "목표를 이루려면 지금 무엇을 해야 하나? (요소를 누르거나 행동. 광고·안내 팝업이 화면을 가리면 먼저 닫기)", choices))).getValue("tap")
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
            val cur = n ?: return false
            if (cur.isClickable) return true
            n = runCatching { cur.parent }.getOrNull()
        }
        return false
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
        if (c.clickable) append(" (누를 수 있음)")
        val h = snap.elements.maxOfOrNull { it.bounds.bottom }?.takeIf { it > 0 }
        if (h != null) {
            val y = e.bounds.centerY().toFloat() / h
            append(if (y < 0.2f) ", 위쪽" else if (y < 0.8f) ", 가운데" else ", 아래쪽")
        }
    }

    /** 레시피 조건의 글자들 */
    private fun query(s: Selector) = (s.textAny + s.textContains).distinct().joinToString(" / ")
}
