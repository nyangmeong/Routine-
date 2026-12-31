package io.nyangmeong.smartroutine.runner

import io.nyangmeong.smartroutine.SrLog
import io.nyangmeong.smartroutine.ai.AiSettings
import io.nyangmeong.smartroutine.ai.ScreenJudge
import io.nyangmeong.smartroutine.recipe.Action
import io.nyangmeong.smartroutine.recipe.Learner
import io.nyangmeong.smartroutine.recipe.RecipeRepository
import io.nyangmeong.smartroutine.recipe.SeenScreen
import io.nyangmeong.smartroutine.recipe.SigFeatures
import io.nyangmeong.smartroutine.recipe.TraceStep
import io.nyangmeong.smartroutine.recipe.FinalKind
import io.nyangmeong.smartroutine.recipe.FrameMatch
import io.nyangmeong.smartroutine.recipe.MState
import io.nyangmeong.smartroutine.recipe.Machine
import io.nyangmeong.smartroutine.recipe.MachineJson
import io.nyangmeong.smartroutine.recipe.Planner
import io.nyangmeong.smartroutine.recipe.Recognizer
import io.nyangmeong.smartroutine.recipe.ScreenModel
import io.nyangmeong.smartroutine.recipe.ScreenSamples
import io.nyangmeong.smartroutine.recipe.ScreenStore
import io.nyangmeong.smartroutine.recipe.ScreenHint
import io.nyangmeong.smartroutine.recipe.ScreenView
import io.nyangmeong.smartroutine.recipe.Selector
import io.nyangmeong.smartroutine.recipe.Stabilizer
import io.nyangmeong.smartroutine.recipe.Then
import io.nyangmeong.smartroutine.recipe.Transition
import io.nyangmeong.smartroutine.screen.ScreenPrint
import io.nyangmeong.smartroutine.screen.ScreenReader
import io.nyangmeong.smartroutine.screen.ScreenSnapshot
import io.nyangmeong.smartroutine.screen.UiElement
import io.nyangmeong.smartroutine.screen.isHorizontal
import io.nyangmeong.smartroutine.service.RoutineAccessibilityService
import kotlinx.coroutines.CancellationException
import org.json.JSONObject
import kotlinx.coroutines.delay
import android.graphics.Bitmap
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 상태 머신(v3) 실행.
 *
 * 한 바퀴: 지금 상태 → [Planner]가 고른 전이 하나 실행 → then·settleMs → `to`가 인식될 때까지 기다림.
 * - 진행 상태(조건 없음)는 화면으로 알 수 없어, 다음에 누를 요소가 보이거나 갈 곳이 그것뿐이면 들어간 것으로 본다
 * - 요소를 못 찾은 전이는 그 상태에서 빼고 다시 고른다. 같은 전이 [Machine.limit] sameTransition번 넘으면 어디서든 뺀다
 * - 모르는 상태이거나 길이 없으면 `@any` 전이, 그다음 AI: AI는 상태 머신이 이어받을 수 있는 상태에 오면 멈춘다
 * - 성공하면 배운다: AI가 찾은 길, 전이 사용 기록, 화면 특징. v3 파일일 때만 저장
 */
internal class MachineExecution(
    service: RoutineAccessibilityService,
    private val src: RecipeRepository.MachineSource,
    source: String,
) : RunBase(service, src.machine.id, src.machine.name, src.machine.notify, source) {
    val m: Machine = src.machine
    private val rec = Recognizer(m)
    private val planner = Planner(m)
    private val stab = Stabilizer(m.limit("recognizeMs"))

    private var current = Machine.START
    private var passed = 0
    private var executed = 0
    private val uses = HashMap<String, Int>()
    private val exclude = HashSet<String>()
    private val failedAt = HashSet<Pair<String, String>>()

    /** 끝 상태를 못 봤지만 반응으로 추정한 성공 */
    private var assumed: String? = null

    private val fails = HashMap<String, Int>()
    private var aiRuns = 0

    /** AI가 지나간 길과, 그때 요소를 못 찾았던 이정표 (배우기) */
    private val traces = mutableListOf<Pair<List<TraceStep>, Transition?>>()

    /** 확실한 방문의 화면 특징 (sig 세기) */
    private val visits = HashMap<String, MutableList<SigFeatures.Seen>>()
    /** 차례로 누르기 지도: 찾기 조건의 id → (화면 → (몇 번째 → 결과 화면)). 파일의 `_eachMap`에서 읽고, 성공하면 저장 */
    private val eachMaps = HashMap<String, HashMap<String, HashMap<Int, String>>>()

    override fun intro() {
        note("목표: ${m.goal}")
        note("상태 머신 실행 (v3): 상태 ${m.allStates.size}개, 전이 ${m.transitions.size}개")
        note("이정표: " + planner.milestones.joinToString(" → ") { "[${it.id}] ${describe(it)}" }.ifEmpty { "없음" })
        if (m.judge == "ai") note("참고: judge=ai(AI 판단)는 아직 지원 안 함")
    }

    override suspend fun body(): String {
        if (m.transitions.none { Machine.START in it.from }) {
            note("@start에서 나가는 전이가 없어 지금 화면부터 인식")
            current = recognizeOrFail(emptyList(), Transition.DEFAULT_ARRIVE, "시작 화면")
        }
        while (true) {
            waitIfPaused()
            when (val n = planner.next(current, passed, exclude, failedAt)) {
                is Planner.Next.Finished -> return finished(n.state)
                is Planner.Next.NoPath -> {
                    val why = "${name(current)}에서 목표(${n.goal.joinToString { name(it) }})로 가는 길이 없음" + failedText()
                    if (!tryAny() && !switchTab(n.goal) && !revealChild() && !skipOptional() && !ai(noPathSituation(n.goal))) throw StepFailed(why + (lastAiFail?.let { " / AI: $it" } ?: ""))
                }
                is Planner.Next.Run -> step(n.t, n.milestone, n.path)
            }
        }
    }

    private fun finished(s: MState): String {
        val how = "전이 ${executed}번, ${elapsedSec()}초"
        return when (s.final) {
            FinalKind.FAIL -> throw StepFailed(s.message ?: "끝 상태 '${s.name}'(실패)에 도착")
            FinalKind.ALREADY -> "이미 완료 ('${s.name}', $how)"
            else -> assumed?.let { "완료 (추정: $it, $how)" } ?: "완료 ('${s.name}', $how)"
        }
    }

    /** 전이 하나: 동작 → then → settleMs → 도착 확인 */
    private suspend fun step(t: Transition, milestone: Boolean, path: List<Transition>) {
        if (++executed > m.limit("maxTransitions")) throw StepFailed("전이를 ${m.limit("maxTransitions")}번 넘게 실행함 (갇힘)")
        val n = (uses[t.id] ?: 0) + 1
        if (n > m.limit("sameTransition")) {
            note("[${t.id}] 같은 전이를 ${n - 1}번 해서 이번 실행에서는 더 안 씀")
            exclude += t.id
            return
        }
        uses[t.id] = n
        val head = if (milestone) "이정표 ${passed + 1}/${planner.milestones.size}" else "길 " + path.joinToString(" → ") { it.id }
        note("── [${t.id}] ${describe(t)}  (${name(current)} → ${t.to?.joinToString { name(it) } ?: "모름"}, $head)")
        val before = snapshot()
        switchedTo = null
        learnHere = m.state(current)?.let { it.isProgress && it.final == null } == true
        foundView = null
        if (!act(t)) {
            switchedTo?.let { s ->
                // 이 전이의 요소는 가려져 있었다: 그 자식 상태에서는 다시 쓰지 않고, 자식의 전이(광고 닫기 등)부터
                failedAt += t.id to s
                uses[t.id] = n - 1
                executed--
                current = s
                switchedTo = null
                return
            }
            failedAt += t.id to current
            fails[t.id] = (fails[t.id] ?: 0) + 1
            return
        }
        // 진행 상태(템플릿으로 넣은 단계 뒤의 모르는 화면)에서 다음 동작이 됐으면 그 화면이 그 상태다: 성공하면 배운다
        // 요소를 기다려 찾은 뒤의 화면이 더 정확하다 (전이 직후의 화면은 아직 덜 그려졌을 수 있음)
        if (learnHere) progressViews[current] = ScreenView.of(foundView ?: before)
        for (x in t.then) then(x)
        delay(t.settleMs)
        if (milestone) passed++
        arrive(t, before)
    }

    /** 진행 상태에서 다음 동작을 한 화면 (성공하면 [Learner.learnProgress]로 그 상태의 조건·특징이 됨) */
    private val progressViews = LinkedHashMap<String, ScreenView>()

    /** [act]가 요소를 찾은 순간의 화면 (진행 상태를 배울 때 씀) */
    private var foundView: ScreenSnapshot? = null
    private var learnHere = false

    /** 요소를 기다리다 화면이 바뀐 자식 상태 ([interruptFind]). [step]이 실패로 치지 않고 거기서 다시 고른다 */
    private var switchedTo: String? = null

    /** 보통 누르기의 요소를 기다릴 때만 켠다 (차례로 누르기는 일부러 자식 상태를 오가므로 끔) */
    private var watchSwitch = false

    /**
     * 요소를 기다리는 동안 화면이 지금 상태의 자식 상태로 바뀌었고, 그 자식에서 나가는 전이의 요소가 보이면 기다리지 않는다.
     * 예: 앱이 뜬 뒤 1~2초 늦게 광고가 덮음(앱 화면 안의 뷰라 '스토어'로 도착한 뒤에 뜸). AI가 한 번 닫으면 광고 화면을 '스토어'의 자식과
     * '닫기' 전이로 배우므로([Learner]), 다음부터는 '혜택'을 10초 기다리지 않고 바로 '닫기'를 누른다 (QA.md AI5)
     */
    override fun interruptFind(snap: ScreenSnapshot): Boolean {
        if (!watchSwitch) return false
        val k = rec.recognize(ScreenView.of(snap), finals = false) as? Recognizer.Result.Known ?: return false
        val s = k.state.path
        if (s == current || !Machine.within(s, current)) return false
        val out = m.transitions.firstOrNull { t ->
            s in t.from && t.id !in exclude && (t.id to s) !in failedAt &&
                (t.action as? Action.Tap)?.target?.let { snap.find(it) != null } == true
        } ?: return false
        note("화면이 ${name(s)}(으)로 바뀜: [${out.id}] ${describe(out)}가 보여 기다리지 않음")
        switchedTo = s
        return true
    }

    /** 동작. 요소를 못 찾았거나 누르기가 안 되면 false (이 상태에서 이 전이를 빼고 다시 고른다) */
    private suspend fun act(t: Transition): Boolean {
        when (val a = t.action) {
            is Action.Tap -> {
                if (a.target.image != null) {
                    val p = findImage(t, a.target) ?: return false
                    if (!service.tapAt(p.first, p.second)) {
                        note("[${t.id}] 누르기 실패 (그림 자리)")
                        return false
                    }
                    return true
                }
                if (t.tryEach) return tryEach(t, a.target)
                val el = findFor(t, a.target) ?: return false
                note("찾음: ${el.toLine()}")
                if (learnHere) foundView = snapshot()
                if (!service.tap(el)) {
                    note("[${t.id}] 누르기 실패")
                    return false
                }
            }
            is Action.LongPress -> {
                if (a.target.image != null) {
                    val p = findImage(t, a.target) ?: return false
                    if (!service.longPressAt(p.first, p.second)) {
                        note("[${t.id}] 길게 누르기 실패 (그림 자리)")
                        return false
                    }
                    return true
                }
                val el = findFor(t, a.target) ?: return false
                note("찾음: ${el.toLine()}")
                if (learnHere) foundView = snapshot()
                if (!service.longPress(el)) {
                    note("[${t.id}] 길게 누르기 실패")
                    return false
                }
            }
            is Action.Input -> {
                val el = (a.into?.let { findFor(t, it) } ?: findInputField(t.timeoutMs)) ?: run {
                    if (a.into == null) note("[${t.id}] 글자를 넣을 입력칸이 화면에 없음")
                    return false
                }
                note("입력칸: ${el.toLine()}")
                if (learnHere) foundView = snapshot()
                if (!service.setText(el, a.text, a.enter)) {
                    note("[${t.id}] 글자 넣기 실패 (이 입력칸은 접근성으로 글자를 받지 않음)")
                    return false
                }
            }
            is Action.Drag -> {
                val from = findFor(t, a.from) ?: return false
                val to = ScreenReader.snapshot(service).find(a.to) ?: run {
                    note("[${t.id}] 끌어다 놓을 자리를 못 찾음: ${a.to}")
                    return false
                }
                if (!service.drag(from, to)) {
                    note("[${t.id}] 끌기 실패")
                    return false
                }
            }
            is Action.Launch -> {
                val launch = suspend {
                    if (service.expandPip(a.packageName)) {
                        note("${a.packageName}이(가) 화면 속 화면(PiP)으로 떠 있어 펼친 뒤 실행")
                        delay(1_000)
                    }
                    service.launchApp(a.packageName, a.fresh).onFailure { throw StepFailed("앱 실행 실패 (${a.packageName}): ${it.message}") }
                }
                launch()
                awaitForeground(a.packageName, maxOf(t.timeoutMs, LAUNCH_MS), "앱 실행: ${a.packageName}") { launch() }
            }
            is Action.Open -> {
                val pkg = service.openUrl(a.url, a.packageName).getOrElse { throw StepFailed("링크 열기 실패: ${it.message}") }
                awaitForeground(pkg, maxOf(t.timeoutMs, LAUNCH_MS), "링크 열기: ${a.url}")
            }
            Action.Back -> if (!service.back()) throw StepFailed("뒤로가기 실패")
            Action.Home -> if (!service.home()) throw StepFailed("홈 이동 실패")
            is Action.Scroll -> {
                val snap = ScreenReader.snapshot(service)
                val list = listFor(snap, a.dir.horizontal, a.within)
                val ok = if (a.dir.horizontal) list?.let { service.swipeSideways(it, a.dir.forward) } ?: false
                else service.scroll(list, a.dir.forward)
                if (!ok) {
                    note("[${t.id}] 넘기기 실패" + if (list == null) " (넘길 목록이 없음)" else "")
                    return false
                }
            }
            is Action.Wait -> delay(a.ms)
        }
        return true
    }

    /**
     * 누르기·길게 누르기의 요소 찾기: 기다리며(`scrollToFind`면 아래로 넘기며), 그래도 없고 `swipeToFind`면 가로 목록을 넘기며.
     * 기다리는 동안 배운 자식 상태로 바뀌면([interruptFind]) 조용히 null
     */
    private suspend fun findFor(t: Transition, target: Selector): UiElement? {
        watchSwitch = true
        val el = try { findWithRetry(target, t.timeoutMs, t.scrollToFind) } finally { watchSwitch = false }
        if (el != null || switchedTo != null) return el
        if (t.swipeToFind) swipeFind(target)?.let { return it }
        note("[${t.id}] 요소를 못 찾음: $target → 이 상태에서는 빼고 다시 고름")
        return null
    }

    /**
     * 그림으로 찾기: 스크린샷에서 [target]의 그림을 찾아 누를 화면 좌표. 기다리며(`scrollToFind`면 아래로 넘기며) 다시 본다.
     * 그림은 녹화 때 절반 크기 사진에서 잘랐으므로 스크린샷도 절반으로 줄여 비교한다
     */
    private suspend fun findImage(t: Transition, target: Selector): Pair<Float, Float>? {
        val name = target.image ?: return null
        val f = RecipeRepository.userRecipeDir(service)?.let { java.io.File(it, "img/${m.id}/$name") }
        val tplBmp = f?.takeIf { it.exists() }?.let { android.graphics.BitmapFactory.decodeFile(it.path) } ?: run {
            note("[${t.id}] 그림 파일 없음: img/${m.id}/$name")
            return null
        }
        val tpl = io.nyangmeong.smartroutine.screen.ImageMatch.fromArgb(
            IntArray(tplBmp.width * tplBmp.height).also { tplBmp.getPixels(it, 0, tplBmp.width, 0, 0, tplBmp.width, tplBmp.height) }, tplBmp.width, tplBmp.height,
        )
        tplBmp.recycle()
        val deadline = System.currentTimeMillis() + t.timeoutMs
        var scrolls = 0
        var best = -1.0
        // 애매한 점수(화면이 아직 자리 잡는 중일 수 있음)면 바로 누르지 않고 잠깐 더 보며 더 나은 자리를 기다린다
        var maybe: Pair<Float, Float>? = null
        var maybeScore = 0.0
        var maybeUntil = 0L
        while (System.currentTimeMillis() < deadline) {
            waitIfPaused()
            val shot = service.screenshot()
            if (shot != null) {
                val half = android.graphics.Bitmap.createScaledBitmap(shot, shot.width / 2, shot.height / 2, true)
                if (half !== shot) shot.recycle()
                val img = io.nyangmeong.smartroutine.screen.ImageMatch.fromArgb(
                    IntArray(half.width * half.height).also { half.getPixels(it, 0, half.width, 0, 0, half.width, half.height) }, half.width, half.height,
                )
                half.recycle()
                // 실행 팝업 자리는 빼고 찾는다 (사진은 절반 크기)
                val avoid = service.overlay.bounds?.let { b -> io.nyangmeong.smartroutine.screen.ImageMatch.Box(b.left / 2, b.top / 2, b.width() / 2 + 1, b.height() / 2 + 1) }
                val hit = io.nyangmeong.smartroutine.screen.ImageMatch.find(img, tpl, avoid = avoid)
                if (hit != null) best = maxOf(best, hit.score)
                if (hit != null && hit.score >= IMAGE_MIN_SCORE) {
                    val ax = target.imageAt?.get(0)?.toFloat() ?: (tpl.w.toFloat())
                    val ay = target.imageAt?.get(1)?.toFloat() ?: (tpl.h.toFloat())
                    val x = hit.x * 2 + ax
                    val y = hit.y * 2 + ay
                    if (hit.score >= IMAGE_SURE_SCORE) {
                        note("그림 '$name' 찾음: (${x.toInt()},${y.toInt()}) 점수 ${"%.2f".format(hit.score)}")
                        return x to y
                    }
                    if (hit.score > maybeScore) {
                        maybe = x to y
                        maybeScore = hit.score
                    }
                    if (maybeUntil == 0L) maybeUntil = System.currentTimeMillis() + IMAGE_SETTLE_MS
                }
                maybe?.takeIf { System.currentTimeMillis() >= maybeUntil }?.let { (x, y) ->
                    note("그림 '$name' 찾음 (애매해서 ${IMAGE_SETTLE_MS}ms 더 봄): (${x.toInt()},${y.toInt()}) 점수 ${"%.2f".format(maybeScore)}")
                    return x to y
                }
            }
            if (t.scrollToFind && scrolls < 5 && maybe == null) {
                service.scroll(snapshot().mainScrollable(), forward = true)
                scrolls++
                delay(600)
            } else {
                delay(if (maybe != null) 200 else 400)
            }
        }
        maybe?.let { (x, y) ->
            note("그림 '$name' 찾음 (시간 끝, 가장 나은 자리): (${x.toInt()},${y.toInt()}) 점수 ${"%.2f".format(maybeScore)}")
            return x to y
        }
        note("[${t.id}] 그림 '$name'을(를) 못 찾음 (가장 높은 점수 ${"%.2f".format(best)}, 기준 $IMAGE_MIN_SCORE)")
        return null
    }

    /** 가로 목록(카드 줄·배너, 탭 페이지는 뒤로)을 하나씩 옆으로 넘기며 [target]을 찾는다. 목록마다 끝까지(최대 [SWIPE_FIND_MAX]번) */
    private suspend fun swipeFind(target: Selector): UiElement? {
        val lists = ScreenReader.snapshot(service).horizontalScrollables().take(3)
        if (lists.isEmpty()) return null
        note("'${label(target)}'이(가) 안 보여 가로 목록 ${lists.size}개를 옆으로 넘기며 찾음")
        for ((i, l0) in lists.withIndex()) {
            var last: String? = null
            for (k in 1..SWIPE_FIND_MAX) {
                waitIfPaused()
                val snap = snapshot()
                // 넘길 때마다 목록 요소를 다시 읽는다 (같은 자리·크기의 것)
                val l = snap.horizontalScrollables().firstOrNull { it.bounds == l0.bounds } ?: break
                val sig = snap.labelsIn(l, 6).joinToString("|")
                if (sig == last) break // 끝에 닿음
                last = sig
                if (!service.swipeSideways(l, next = true)) break
                delay(700)
                snapshot().find(target)?.let {
                    note("가로 목록 ${i + 1}을(를) ${k}번 넘겨서 찾음: ${it.toLine()}")
                    return it
                }
            }
        }
        return null
    }

    /** 넘길 목록: [within] 요소를 품은 가장 작은 목록, 없으면 세로는 가장 큰 세로 목록, 가로는 탭 페이지 → 가장 큰 가로 목록 */
    private fun listFor(snap: ScreenSnapshot, horizontal: Boolean, within: Selector?): UiElement? {
        val lists = if (horizontal) snap.horizontalScrollables() else snap.elements.filter { it.scrollable && !isHorizontal(it) }
        within?.let { sel ->
            val el = snap.find(sel)
            if (el == null) note("넘길 목록 안의 '${label(sel)}'이(가) 안 보여 기본 목록을 넘김")
            el?.let { e -> lists.filter { it.bounds.contains(e.bounds) }.minByOrNull { it.bounds.width().toLong() * it.bounds.height() } }?.let { return it }
        }
        return if (horizontal) lists.firstOrNull { snap.isPage(it) } ?: lists.firstOrNull() else snap.mainScrollable()
    }

    /** 글자를 넣을 칸: 지금 입력 중인 칸, 없으면 화면의 첫 입력칸 (나타날 때까지 기다림) */
    private suspend fun findInputField(timeoutMs: Long): UiElement? {
        var deadline = System.currentTimeMillis() + timeoutMs
        while (true) {
            deadline += waitIfPaused()
            val snap = snapshot()
            val edits = snap.elements.filter { it.editable }
            (edits.firstOrNull { it.focused } ?: edits.firstOrNull())?.let { return it }
            if (System.currentTimeMillis() > deadline) return null
            delay(POLL_MS)
        }
    }

    /**
     * 차례로 누르기 ([Transition.tryEach]): 맞는 요소를 눌러 `to` 상태가 보일 때까지.
     * 누를 때마다 목록이 움직일 수 있어(HoYoLAB: 고른 게임이 늘 둘째 자리) 매번 화면을 다시 읽는다.
     * (지금 화면, 몇 번째) → 결과 화면을 지도로 기억한다(전에 성공한 실행의 지도도 `_eachMap`에서 읽음).
     * 지도에 목표 화면까지 길이 있으면 그 길로, 없으면 지금 화면에서 안 눌러 본 자리, 그것도 없으면 안 눌러 본 자리가 남은 화면으로.
     * 화면 구별은 `to` 상태의 seen에 있는 id의 글자(게임 이름), 없으면 인식 결과와 위쪽 글자 몇 개
     */
    private suspend fun tryEach(t: Transition, target: Selector): Boolean {
        val to = t.to.orEmpty()
        if (findWithRetry(target, t.timeoutMs, t.scrollToFind) == null) {
            note("[${t.id}] 요소를 못 찾음: $target → 이 상태에서는 빼고 다시 고름")
            return false
        }
        val toStates = to.mapNotNull(m::state)
        val keyId = toStates.flatMap { it.conds.seen }.firstNotNullOfOrNull { it.resourceId }
        val goal = toStates.flatMap { it.conds.seen }.firstOrNull { it.resourceId == keyId }?.textAny?.firstOrNull()
        fun identity(s: ScreenSnapshot): String {
            keyId?.let { id -> s.findAll(Selector(resourceId = id)).singleOrNull()?.let { e -> return e.text.ifBlank { e.desc }.trim() } }
            return recognize(s, to).key + "|" + s.meaningful().filter { !it.clickable }.sortedBy { it.bounds.top }.take(4).joinToString { it.text.ifBlank { it.desc } }
        }
        // 도착: 인식이 `to` 안이거나, `to` 상태의 seen이 다 보임(끝 상태는 마지막 이정표 전엔 인식에서 빠지므로)
        fun arrived(s: ScreenSnapshot): String? {
            (recognize(s, to) as? Recognizer.Result.Known)?.state?.path?.takeIf { p -> to.any { Machine.within(p, it) } }?.let { return it }
            return toStates.firstOrNull { st -> st.conds.seen.isNotEmpty() && st.conds.seen.all { s.find(it) != null } }?.path
        }
        val edges = eachMap(target)
        val sizes = HashMap<String, Int>()
        /** 지도에서 [from]부터 [want]인 화면까지 가장 짧은 길의 첫 자리 (자기 자신으로 가는 자리는 안 씀) */
        fun firstStep(from: String, firstMax: Int, want: (String) -> Boolean): Int? {
            val prev = HashMap<String, Pair<String, Int>>()
            val queue = ArrayDeque(listOf(from))
            val seen = hashSetOf(from)
            while (queue.isNotEmpty()) {
                val n = queue.removeFirst()
                if (n != from && want(n)) {
                    var cur = n
                    while (prev[cur]!!.first != from) cur = prev[cur]!!.first
                    return prev[cur]!!.second
                }
                for ((k, r) in edges[n].orEmpty().toSortedMap()) {
                    if (r == n || r in seen || (n == from && k >= firstMax)) continue
                    seen += r
                    prev[r] = n to k
                    queue.addLast(r)
                }
            }
            return null
        }
        var snap = snapshot()
        arrived(snap)?.let {
            note("차례로 누르기: 이미 ${name(it)}")
            return true
        }
        var cur = identity(snap)
        note("차례로 누르기: '${label(target)}' 중 ${to.joinToString { name(it) }}이(가) 나올 때까지 (지도에 아는 화면 ${edges.size}개)")
        for (attempt in 1..TRY_EACH_MAX) {
            val els = snap.findAll(target)
            sizes[cur] = els.size
            val done = edges.getOrPut(cur) { HashMap() }
            val known = goal?.let { g -> firstStep(cur, els.size) { it == g } }
            val k = known
                // 처음엔 녹화한 자리(index)부터: 하단 탭처럼 자리가 안 움직이면 한 번에 된다
                ?: (if (attempt == 1 && target.index in els.indices) target.index else null)
                ?: els.indices.firstOrNull { it !in done }
                ?: firstStep(cur, els.size) { n -> (edges[n]?.size ?: 0) < (sizes[n] ?: Int.MAX_VALUE) }
            if (k == null || k >= els.size) {
                note("[${t.id}] 차례로 누르기: 보이는 자리를 다 눌러 봄 (${attempt - 1}번, 화면 ${edges.size}개)")
                return false
            }
            val el = els[k]
            note("차례로 누르기 $attempt: '$cur'에서 ${k + 1}번째${if (known != null) " (지도)" else ""} ${el.toLine()}")
            if (!service.tap(el)) {
                note("[${t.id}] 누르기 실패")
                return false
            }
            delay(t.settleMs)
            snap = snapshot()
            val next = identity(snap)
            done[k] = next
            arrived(snap)?.let {
                note("차례로 누르기: ${attempt}번 만에 ${name(it)}")
                return true
            }
            cur = next
        }
        note("[${t.id}] 차례로 ${TRY_EACH_MAX}번 눌렀지만 ${to.joinToString { name(it) }}이(가) 안 나옴")
        return false
    }

    /** 찾기 조건 [target]의 차례로 누르기 지도. 처음 부르면 같은 조건의 전이들에 저장된 `_eachMap`을 합쳐 읽는다 */
    private fun eachMap(target: Selector): HashMap<String, HashMap<Int, String>> {
        val key = target.resourceId ?: target.toString()
        return eachMaps.getOrPut(key) {
            val map = HashMap<String, HashMap<Int, String>>()
            for (t in m.transitions) {
                if (!t.tryEach || (t.action as? Action.Tap)?.target?.resourceId != target.resourceId) continue
                val o = t.extra[EACH_MAP] as? JSONObject ?: continue
                for (from in o.keys()) {
                    val ks = o.optJSONObject(from) ?: continue
                    for (k in ks.keys()) k.toIntOrNull()?.let { map.getOrPut(from) { HashMap() }[it] = ks.getString(k) }
                }
            }
            map
        }
    }

    private suspend fun then(x: Then) {
        when (x) {
            is Then.Wait -> delay(x.ms)
            is Then.Screenshot -> {
                val bmp = captureScreenshot() ?: throw StepFailed("스크린샷 실패")
                val f = RunStorage.savePng(service.applicationContext, "runs", "${ts}_${runId}_step.png", bmp)
                note("스크린샷 저장: ${f?.name}")
            }
            is Then.WaitAppUpdated -> {
                val pm = service.packageManager
                var deadline = System.currentTimeMillis() + x.timeoutMs
                while (true) {
                    deadline += waitIfPaused()
                    val updatedAt = runCatching { pm.getPackageInfo(x.packageName, 0).lastUpdateTime }.getOrNull()
                    if (updatedAt != null && updatedAt >= startedAt) {
                        note("업데이트 설치 확인 (${elapsedSec()}초 경과)")
                        break
                    }
                    if (System.currentTimeMillis() > deadline) throw StepFailed("${x.timeoutMs / 1000}초 안에 업데이트가 끝나지 않음 (${x.packageName})")
                    delay(2_000)
                }
                delay(1_500)
            }
        }
    }

    /**
     * 도착 확인. `to`의 상태가 인식되면 그 상태로.
     * - 진행 상태: 그 상태에서 다음에 누를 요소가 보이거나, `to`가 진행 상태뿐이면 들어간 것으로
     * - 끝 상태로 가는 `assume` 전이: 끝 상태를 못 봐도 화면이 반응했으면 추정 성공
     * - 예상 밖의 아는 상태(출발 상태가 아님)면 기록하고 그 상태에서 계속
     */
    private suspend fun arrive(t: Transition, before: ScreenSnapshot) {
        val to = t.to.orEmpty()
        if (to.isEmpty()) {
            current = recognizeOrFail(emptyList(), t.arriveMs, "[${t.id}] 뒤 화면")
            return
        }
        val states = to.mapNotNull(m::state)
        // 조건 없는 끝 상태(확인 글자 없이 녹화한 레시피): 녹화 때 끝 화면의 특징(sig)이 있으면 화면을 비교해 알아보고,
        // 없거나(예전 파일) 끝까지 안 맞으면 반응이 있을 때 추정 성공
        val bareFinal = states.firstOrNull { it.isBareFinal }
        val progress = states.filter { it.isProgress && it.final == null }.map { it.path }
        if (bareFinal == null && progress.size == to.size) {
            current = progress.first()
            note("진행 상태 ${name(current)} (화면으로 알 수 없는 상태)")
            return
        }
        // 출발 상태가 곧 도착 상태(같은 탭 안에서 목록 → 상세 등)면 화면이 반응하기 전에는 도착으로 보지 않는다
        val selfLoop = to.any { Machine.within(current, it) }
        var moved = false
        val probes = progress.associateWith { probe(it) }
        stab.reset()
        val arriveStart = System.currentTimeMillis()
        var deadline = System.currentTimeMillis() + t.arriveMs
        var last: Recognizer.Result = Recognizer.Result.Unknown
        var snap = before
        while (true) {
            deadline += waitIfPaused()
            snap = snapshot()
            if (!moved && reacted(t, before, snap)) moved = true
            val r = recognizeSure(snap, to)
            deadline += judgeTime()
            last = r
            val ok = stab.feed(r, System.currentTimeMillis())
            if (ok is Recognizer.Result.Known) {
                val s = ok.state
                when {
                    s.final != null -> {
                        visit(s, snap)
                        return enter(s, "도착 (" + evidence(s, snap) + ")")
                    }
                    to.any { Machine.within(s.path, it) } -> if (!selfLoop || moved) {
                        visit(s, snap)
                        return enter(s, "도착")
                    }
                    // 예상 상태의 부모인데 이미 다른 탭이 선택돼 있음(앱이 마지막 탭으로 켜짐): 기다려도 안 바뀌니 부모로 두고 탭 바꾸기에 맡김
                    to.any { Machine.within(it, s.path) } && System.currentTimeMillis() - arriveStart >= OTHER_TAB_WAIT_MS && otherTabOpen(to, s.path, snap) -> {
                        visit(s, snap)
                        return enter(s, "도착했지만 다른 탭이 열려 있음 (지금 탭 ${ScreenView.of(snap).selected})")
                    }
                    // 예상 상태의 부모: 페이지는 왔고 안의 글자가 아직 안 뜸 → 더 기다림
                    to.any { Machine.within(it, s.path) } -> Unit
                    // 조건 없는 끝 상태로 가는 전이: 아는 화면이 보여도 반응으로 끝을 판단한다
                    bareFinal == null && t.from.none { Machine.within(s.path, it) } -> return enter(s, "예상 밖 도착 (예상: ${to.joinToString { name(it) }})")
                }
            }
            if (bareFinal != null && bareFinal.sig == null && moved) return assume(t, bareFinal)
            // 끝 화면이 지나온 화면과 같은 탭이면 목록 내용이 바뀌어 전체 비교 점수가 낮다: 화면이 반응했고 구조(id)가 끝 화면과 같으면 도착
            // 같은 액티비티의 탭끼리는 공통 id가 많으므로, 누르기 전 화면에 없던 끝 화면 id만 본다
            if (bareFinal?.sig != null && moved) {
                val wasThere = SigFeatures.of(ScreenView.of(before), SigFeatures.SALT).toSet()
                val distinct = bareFinal.sig.f.keys.filter { it.startsWith("id:") && it !in wasThere }
                if (distinct.size >= 2) {
                    val now = SigFeatures.of(ScreenView.of(snap), SigFeatures.SALT).toSet()
                    val sc = distinct.count { it in now }.toFloat() / distinct.size
                    if (sc >= BARE_FINAL_IDS) {
                        visit(bareFinal, snap)
                        return enter(bareFinal, "도착 (끝 화면 구조: 누르기 전에 없던 id ${distinct.size}개 중 ${(sc * 100).toInt()}%)")
                    }
                }
            }
            for ((p, sel) in probes) {
                if (sel != null && snap.find(sel) != null) {
                    current = p
                    note("진행 상태 ${name(p)} (다음에 누를 '${label(sel)}' 보임)")
                    return
                }
            }
            if (System.currentTimeMillis() > deadline) break
            delay(POLL_MS)
        }
        if (bareFinal != null) {
            if (moved) {
                note("끝 화면이 녹화 때와 달라 화면 비교로는 확인 못 함")
                return assume(t, bareFinal)
            }
            // 켜고 끄는 버튼(셔플 등)은 눌러도 화면이 거의 안 바뀐다: AI에게 목표를 이뤘는지 보게 한다
            note("${describe(t)} 뒤 화면 반응을 못 봄 → AI 판단")
            if (ai("${describe(t)} 을(를) 했는데 화면이 거의 안 바뀌었다. 목표가 이뤄졌는지 보고, 안 됐으면 이룬다.")) return
            throw StepFailed("${describe(t)} 뒤 화면이 반응하지 않음 (끝을 확인할 글자가 없는 레시피라 반응으로만 판단)" + (lastAiFail?.let { " / AI: $it" } ?: ""))
        }
        val finalTo = states.firstOrNull { it.final == FinalKind.SUCCESS || it.final == FinalKind.ALREADY }
        if (t.assume && finalTo != null && moved) return assume(t, finalTo)
        if (progress.isNotEmpty()) {
            current = progress.first()
            note("${t.arriveMs}ms 안에 다른 도착 상태가 안 보여 진행 상태 ${name(current)}로 봄")
            return
        }
        if (last is Recognizer.Result.Known) {
            if (selfLoop && !moved) note("참고: ${describe(t)} 뒤 화면이 그대로임")
            return enter(last.state, "확정 전이지만 시간이 다 돼 그 상태로")
        }
        note("[${t.id}] 뒤 화면을 알아보지 못함: ${resultText(last)}, 지금 ${ScreenPrint.of(snap).name}")
        if (tryAny()) return
        if (ai("${describe(t)} 뒤 레시피가 모르는 화면이 나왔다 (예상: ${to.joinToString { name(it) }}). 레시피가 아는 화면으로 가거나 목표를 직접 이룬다.")) return
        throw StepFailed("${describe(t)} 뒤 화면을 알아보지 못함 (예상: ${to.joinToString { name(it) }}, 지금: ${ScreenPrint.of(snap).name}, ${resultText(last)})")
    }

    /** 끝 상태의 증거: 화면에 보인 요소, 또는 최근에 본 글자. 조건 없는 끝 상태는 녹화 때 끝 화면과 비슷한 정도 */
    private fun evidence(s: MState, snap: ScreenSnapshot): String {
        if (s.isBareFinal && s.sig != null) {
            val sc = rec.score(s, SigFeatures.of(ScreenView.of(snap), SigFeatures.SALT).toSet())
            return "끝 화면과 비슷함 ${(sc * 100).toInt()}%"
        }
        return s.conds.seen.joinToString(", ") { sel ->
            snap.find(sel)?.let { "보임: " + it.text.ifBlank { it.desc } } ?: recentMatch(sel, s.recentMs) ?: "?"
        }.ifEmpty { "조건 맞음" }
    }

    private fun assume(t: Transition, f: MState) {
        assumed = "완료 표시를 못 봤지만 ${describe(t)} 뒤 화면이 반응함"
        note("추정 성공: $assumed")
        current = f.path
    }

    private fun enter(s: MState, why: String) {
        current = s.path
        note("$why: ${name(s.path)}")
    }

    /** 진행 상태 [p]에서 다음에 할 전이가 누르기면 그 요소 (보이면 그 상태에 온 것) */
    private fun probe(p: String): Selector? =
        ((planner.next(p, passed, exclude, failedAt) as? Planner.Next.Run)?.t?.action as? Action.Tap)?.target

    /** 반응: 누른 요소가 사라졌거나, 화면 지문이 바뀜 */
    private fun reacted(t: Transition, before: ScreenSnapshot, after: ScreenSnapshot): Boolean {
        val tap = t.action as? Action.Tap
        if (tap != null && before.find(tap.target) != null && after.find(tap.target) == null) return true
        return !ScreenPrint.of(before).sameScreen(ScreenPrint.of(after))
    }

    /** 화면이 확정될 때까지 인식. 모르면 `@any`를 해 보고, 그래도 모르면 실패 */
    private suspend fun recognizeOrFail(expected: List<String>, timeoutMs: Long, what: String): String {
        repeat(2) { attempt ->
            stab.reset()
            var deadline = System.currentTimeMillis() + timeoutMs
            var last: Recognizer.Result = Recognizer.Result.Unknown
            while (System.currentTimeMillis() <= deadline) {
                deadline += waitIfPaused()
                val r = recognizeSure(snapshot(), expected)
                deadline += judgeTime()
                last = r
                val ok = stab.feed(r, System.currentTimeMillis())
                if (ok is Recognizer.Result.Known) {
                    note("$what: ${name(ok.state.path)}")
                    return ok.state.path
                }
                delay(POLL_MS)
            }
            note("$what 알아보지 못함: ${resultText(last)}")
            if (attempt == 0 && !tryAny()) {
                if (ai("$what 을(를) 레시피가 모른다. 레시피가 아는 화면으로 가거나 목표를 직접 이룬다.")) return current
                throw StepFailed("$what 알아보지 못함 (${resultText(last)}, 지금 ${ScreenPrint.of(ScreenReader.snapshot(service)).name})")
            }
        }
        throw StepFailed("$what 알아보지 못함 (@any 전이 뒤에도)")
    }

    /** 넘겨야 보일 수 있는 자식 상태 (`seen`으로 가르는 것. 팝업은 넘긴다고 나오지 않는다) */
    private fun hiddenKids(path: String) =
        m.allStates.filter { it.path != path && Machine.within(it.path, path) && it.conds.seen.isNotEmpty() && it.conds.popup != true }

    /** 이번 AI가 출발 상태를 떠났다가 왔는지 ([takeoverAt]) */
    private var aiLeftStart = false

    /** [revealChild]를 이미 해 본 상태 (상태마다 한 번, AI가 화면을 바꾼 뒤엔 다시) */
    private val revealed = HashSet<String>()

    /**
     * 아는 상태에서 길이 없을 때, AI 전에: 화면을 아래로 넘기며 그 상태의 자식 상태(`seen` 요소)가 나오는지 본다.
     * 긴 웹 페이지처럼 자식을 가르는 버튼이 첫 화면 아래에 있으면 인식은 넘기지 않으므로 부모로만 알아본다
     * (갤스 출석 페이지의 '출석체크하기'). 자식이 인식되면 거기서 다시 길을 고른다
     */
    private suspend fun revealChild(): Boolean {
        val cur = m.state(current) ?: return false
        val kids = hiddenKids(cur.path)
        if (kids.isEmpty() || !revealed.add(cur.path)) return false
        val expected = kids.map { it.path }
        note("${name(current)}의 자식 상태(${expected.joinToString { name(it) }})를 찾아 화면을 넘겨 봄")
        repeat(REVEAL_SCROLLS) { i ->
            waitIfPaused()
            if (!service.scroll(ScreenReader.snapshot(service).mainScrollable(), true)) {
                note("더 넘길 수 없음 (${i}번 넘김)")
                return false
            }
            delay(REVEAL_SETTLE_MS)
            val r = recognize(snapshot(), expected)
            val path = (r as? Recognizer.Result.Known)?.state?.path
            if (path != null && path != cur.path && Machine.within(path, cur.path)) {
                note("넘겨서 찾음 (${i + 1}번): ${name(path)}")
                current = path
                // 넘긴 화면이 아직 움직이는 중에 누르면 웹 페이지는 누르기를 버리기도 한다 (갤럭시 스토어 '출석체크하기')
                delay(REVEAL_STOP_MS)
                return true
            }
        }
        note("${REVEAL_SCROLLS}번 넘겨도 자식 상태가 안 보임")
        return false
    }

    /** 이번 실행에서 건너뛴 이정표 (사용 기록의 skips) */
    private val skipped = mutableListOf<String>()

    /**
     * 가끔만 나오는 화면의 이정표 건너뛰기 (AI 전에). 지금 이정표의 출발 상태가 지금 상태의 자식(녹화 때만 뜬 안내·팝업 등)인데
     * 그 화면이 안 나왔고(넘겨서 찾기도 실패), 뒤 이정표로는 길이 있으면 그 이정표로 넘어간다.
     * 마지막 이정표는 건너뛰지 않는다(목표 그 자체). 출발 상태가 지금 상태 자신이면(요소만 없음) 건너뛰지 않고 AI에게
     */
    private fun skipOptional(): Boolean {
        val ms = planner.milestones.getOrNull(passed) ?: return false
        if (passed + 1 >= planner.milestones.size) return false
        if (ms.from.none { it != current && it != Machine.START && it != Machine.ANY && Machine.within(it, current) }) return false
        for (p in passed + 1 until planner.milestones.size) {
            if (planner.next(current, p, exclude, failedAt) !is Planner.Next.Run) continue
            val skippedNow = planner.milestones.subList(passed, p)
            note("이정표 건너뜀: " + skippedNow.joinToString { "[${it.id}] ${describe(it)}" } +
                " (${ms.from.joinToString { name(it) }} 화면이 안 나옴. 녹화 때만 나온 화면일 수 있음)")
            skipped += skippedNow.map { it.id }
            passed = p
            return true
        }
        return false
    }

    private var tabSwitches = 0

    /** 예상 상태(부모 [parent] 아래)마다 탭 조건이 있고, 지금 선택된 탭이 그중 어느 것과도 겹치지 않음 */
    private fun otherTabOpen(to: List<String>, parent: String, snap: ScreenSnapshot): Boolean {
        val have = ScreenView.of(snap).selected.toSet()
        if (have.isEmpty()) return false
        return to.filter { Machine.within(it, parent) && it != parent }.all { p ->
            val want = generateSequence(m.state(p)) { st -> st.parentPath?.takeIf { it != parent }?.let(m::state) }
                .flatMap { it.conds.selected }.map(ScreenHint::normTab).toSet()
            want.isNotEmpty() && (want intersect have).isEmpty()
        }
    }

    /**
     * 길이 없는데 목표 상태가 지금과 '선택된 탭'으로만 다르면(앱이 녹화 때와 다른 탭으로 열림 등) 그 탭을 눌러 간다.
     * 지금 화면에서 선택된 탭과 같은 줄에 있는, 목표 탭 이름의 요소를 누른다. 실행마다 [TAB_SWITCH_MAX]번까지
     */
    private suspend fun switchTab(goal: Set<String>): Boolean {
        if (tabSwitches >= TAB_SWITCH_MAX) return false
        val snap = snapshot()
        val v = ScreenView.of(snap)
        val tabs = snap.elements.filter { it.selected && io.nyangmeong.smartroutine.screen.ScreenPrint.isTabSelection(it.className) }
        if (tabs.isEmpty()) return false
        for (g in goal) {
            // 목표나 그 위 상태 중 탭 조건이 있고 지금 그 안에 있지 않은 것
            val tabState = generateSequence(m.state(g)) { it.parentPath?.let(m::state) }
                .firstOrNull { it.conds.selected.isNotEmpty() && !Machine.within(current, it.path) } ?: continue
            if (!rec.hardMatch(tabState.copy(conds = tabState.conds.copy(selected = emptyList())), tabState.conds.app ?: m.app, v)) continue
            val want = tabState.conds.selected.map(ScreenHint::normTab).toSet()
            val have = v.selected.toSet()
            for (label in want - have) {
                // 선택된 탭과 같은 줄(세로 가운데가 그 높이 안)에 있는 같은 이름의 요소
                val el = snap.elements.firstOrNull { e ->
                    ScreenHint.normTab(e.text.ifBlank { e.desc }.trim()) == label &&
                        tabs.any { t -> e.bounds.centerY() in t.bounds.top..t.bounds.bottom || t.bounds.centerY() in e.bounds.top..e.bounds.bottom }
                } ?: continue
                tabSwitches++
                note("탭 바꾸기: '$label' 누름 (지금 탭 ${v.selected}, 가야 할 ${name(tabState.path)})")
                if (!service.tap(el)) continue
                delay(Transition.DEFAULT_SETTLE)
                current = recognizeOrFailOnce(listOf(tabState.path), Transition.DEFAULT_ARRIVE) ?: current
                return true
            }
        }
        return false
    }

    /** 모르는 상태에서 `@any` 전이: 누를 요소가 지금 보이는 것 하나 */
    private suspend fun tryAny(): Boolean {
        val snap = ScreenReader.snapshot(service)
        val t = m.transitions.firstOrNull { t ->
            Machine.ANY in t.from && t.id !in exclude && (t.id to current) !in failedAt &&
                (t.action as? Action.Tap)?.target?.let { snap.find(it) != null } != false
        } ?: return false
        note("@any 전이 시도: [${t.id}] ${describe(t)}")
        if (++executed > m.limit("maxTransitions")) throw StepFailed("전이를 ${m.limit("maxTransitions")}번 넘게 실행함 (갇힘)")
        val n = (uses[t.id] ?: 0) + 1
        if (n > m.limit("sameTransition")) {
            exclude += t.id
            return false
        }
        uses[t.id] = n
        if (!act(t)) {
            failedAt += t.id to current
            fails[t.id] = (fails[t.id] ?: 0) + 1
            return false
        }
        for (x in t.then) then(x)
        delay(t.settleMs)
        val to = t.to.orEmpty()
        current = recognizeOrFailOnce(to, t.arriveMs) ?: current
        return true
    }

    private suspend fun recognizeOrFailOnce(expected: List<String>, timeoutMs: Long): String? {
        stab.reset()
        var deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() <= deadline) {
            val r = recognizeSure(snapshot(), expected)
            deadline += judgeTime()
            val ok = stab.feed(r, System.currentTimeMillis())
            if (ok is Recognizer.Result.Known) return ok.state.path.also { note("인식: ${name(it)}") }
            delay(POLL_MS)
        }
        return null
    }

    private fun recognize(snap: ScreenSnapshot, expected: List<String>): Recognizer.Result =
        rec.recognize(ScreenView.of(snap), expected, finals = passed >= planner.milestones.size) { sel, ms -> recentMatch(sel, ms) != null }

    /** [recognize]가 애매하면 그림으로 가려 본다 ([byImage]) */
    private suspend fun recognizeSure(snap: ScreenSnapshot, expected: List<String>): Recognizer.Result {
        val r = recognize(snap, expected)
        return if (r is Recognizer.Result.Ambiguous) byImage(r, snap) else r
    }

    /** 화면 이름 → 그림 비교용 표본 (실행 동안 한 번 읽음) */
    private val matchSamples = HashMap<String, List<FrameMatch.Sample>>()

    /** 마지막 그림 판정: 애매한 후보 묶음+화면, 시각, 결과. 같으면 [IMAGE_REUSE_MS] 동안 다시 찍지 않음 */
    private var lastImage: Triple<String, Long, Recognizer.Result>? = null

    /**
     * 애매함(같은 깊이 후보 여럿)을 그림으로 가른다: 후보마다 화면 표본 사진과 지금 화면을 틀 영역에서 비교([FrameMatch]).
     * 가장 비슷한 것이 기준 이상이고 둘째와 차이가 나면 그 상태. 후보 중 표본 사진이 없는 것이 있으면 못 가름(그대로 애매함)
     */
    private suspend fun byImage(r: Recognizer.Result.Ambiguous, snap: ScreenSnapshot): Recognizer.Result {
        // 같은 후보 묶음이라도 화면 특징이 바뀌었으면 다시 찍는다
        val key = r.key + "|" + SigFeatures.of(ScreenView.of(snap), SigFeatures.SALT).sorted().hashCode()
        val now = System.currentTimeMillis()
        lastImage?.let { (k, at, res) -> if (k == key && now - at < IMAGE_REUSE_MS) return res }
        val ctx = service.applicationContext
        val byState = r.states.associateWith { s ->
            val app = ScreenModel.appOf(m, s)
            val sk = sampleKeys[s.path]
            if (app == null || sk == null) emptyList() else matchSamples.getOrPut("$app/$sk") { ScreenSamples.forMatch(ctx, app, sk) }
        }
        val missing = byState.filterValues { it.isEmpty() }.keys
        if (missing.isNotEmpty()) {
            lastImage = Triple(key, now, r)
            if (noSampleNoted.add(r.key)) note("애매함을 그림으로 못 가름: 화면 표본 사진 없음 (${missing.joinToString { name(it.path) }})")
            return r
        }
        val shot = captureScreenshot()
        if (shot == null) {
            lastImage = Triple(key, now, r)
            note("애매함을 그림으로 못 가름: 스크린샷 실패")
            return r
        }
        val cur = FrameMatch.grid(ScreenSamples.lum(shot))
        val scores = FrameMatch.scores(cur, byState.mapKeys { it.key.path })
        val picked = FrameMatch.pick(scores)
        val text = scores.entries.sortedByDescending { it.value }.joinToString { "${name(it.key)} ${"%.2f".format(it.value)}" }
        var res: Recognizer.Result = picked?.let { p -> m.state(p)?.let { Recognizer.Result.Known(it, scores.getValue(p)) } } ?: r
        note(if (res is Recognizer.Result.Known) "애매함을 그림으로 가름: ${name(res.state.path)} ($text)" else "애매함을 그림으로 못 가름 ($text)")
        if (res !is Recognizer.Result.Known) res = byJudge(r, snap, shot)
        lastImage = Triple(key, System.currentTimeMillis(), res)
        return res
    }

    /** 표본이 없어 못 가른다고 이미 적은 애매함 (같은 말을 되풀이하지 않게) */
    private val noSampleNoted = HashSet<String>()

    /** 이번 실행에서 AI 화면 판정을 부른 횟수 */
    private var judges = 0

    /** AI 판정에 쓴 시간 (기다리는 쪽이 제한 시간에 더한다, [judgeTime]) */
    private var judgeSpentMs = 0L

    /** 지난번 이후 AI 판정에 쓴 시간을 돌려주고 비운다 */
    private fun judgeTime(): Long = judgeSpentMs.also { judgeSpentMs = 0 }

    /**
     * 그림 비교로도 못 가른 애매함을 AI에게 묻는다 ([ScreenJudge]). 실행당 [JUDGE_MAX]번.
     * 답한 상태는 지금 화면을 그 화면의 표본으로 남겨(성공하면 씀) 다음엔 그림 비교로 가를 수 있게 한다
     */
    private suspend fun byJudge(r: Recognizer.Result.Ambiguous, snap: ScreenSnapshot, shot: Bitmap): Recognizer.Result {
        if (judges >= JUDGE_MAX) return r
        val ctx = service.applicationContext
        val opts = r.states.mapNotNull { s ->
            val app = ScreenModel.appOf(m, s) ?: return@mapNotNull null
            val sk = sampleKeys[s.path] ?: return@mapNotNull null
            ScreenSamples.latestPhoto(ctx, app, sk)?.let { s to it }
        }
        if (opts.size != r.states.size) return r
        judges++
        val t = System.currentTimeMillis()
        val a = ScreenJudge.judge(ctx, m, shot, opts.map { (s, b) -> s.path to b }, ::note)
        judgeSpentMs += System.currentTimeMillis() - t
        return when (a) {
            is ScreenJudge.Answer.Picked -> {
                val s = opts[a.index].first
                note("애매함을 AI로 가름 (${a.how}): ${name(s.path)}")
                val app = ScreenModel.appOf(m, s)
                if (app != null && sampleKeys[s.path] != null && samples.none { it.path == s.path }) {
                    samples += Sample(s.path, app, snap.activity, snap.popup, ScreenSamples.nodes(snap), shot, shot.width, shot.height)
                }
                Recognizer.Result.Known(s, 1f)
            }
            is ScreenJudge.Answer.NoPick -> {
                note("애매함을 AI로도 못 가름: ${a.why}")
                r
            }
        }
    }

    /** 화면을 읽고 기록 (본 글자, 사용자 전환, 화면 이력·맴돎) */
    private fun snapshot(): ScreenSnapshot {
        val snap = ScreenReader.snapshot(service)
        remember(snap)
        checkUserLeft(snap.foregroundPackage)
        track(snap)
        return snap
    }

    private fun name(path: String) = if (path == Machine.START || path == Machine.ANY) path else "'$path'"

    private fun resultText(r: Recognizer.Result) = when (r) {
        is Recognizer.Result.Known -> "인식 ${r.state.path}"
        is Recognizer.Result.Ambiguous -> "애매함: " + r.states.joinToString(", ") { it.path }
        Recognizer.Result.Unknown -> "아는 상태 아님"
    }

    private fun failedText() =
        if (failedAt.isEmpty() && exclude.isEmpty()) "" else " (못 쓴 전이: " + (failedAt.map { "${it.first}@${it.second}" } + exclude).joinToString(", ") + ")"

    private fun label(s: Selector) = s.textAny.firstOrNull() ?: s.textContains.firstOrNull() ?: s.resourceId?.substringAfter(":id/") ?: s.className ?: "?"

    private fun describe(t: Transition): String = when (val a = t.action) {
        is Action.Tap -> "'${label(a.target)}' 누르기"
        is Action.Launch -> "앱 실행 ${a.packageName}"
        is Action.Open -> "링크 열기"
        Action.Back -> "뒤로"
        Action.Home -> "홈"
        is Action.Scroll -> when (a.dir) {
            Action.Scroll.Dir.DOWN -> "아래로 넘기기"
            Action.Scroll.Dir.UP -> "위로 넘기기"
            Action.Scroll.Dir.NEXT -> "옆으로 넘기기"
            Action.Scroll.Dir.PREV -> "옆으로 (이전) 넘기기"
        }
        is Action.Wait -> "${a.ms}ms 기다림"
        is Action.Input -> "글자 넣기 (${a.text.length}자)" + if (a.enter) " + 완료 키" else ""
        is Action.LongPress -> "'${label(a.target)}' 길게 누르기"
        is Action.Drag -> "'${label(a.from)}'을(를) '${label(a.to)}'(으)로 끌기"
    }

    // ── AI ──

    private var lastAiFail: String? = null

    /** takeover가 고른 상태와 되돌린 이정표 수 */
    private var handoff: Pair<String, Int>? = null

    private fun noPathSituation(goal: Set<String>): String {
        val ms = planner.milestones.getOrNull(passed)
        val what = ms?.let { "다음 할 일은 ${describe(it)} (${it.from.joinToString { f -> name(f) }} 화면에서)" } ?: "남은 것은 끝 상태(${goal.joinToString { name(it) }})를 보는 것"
        return "지금 상태는 ${name(current)}. $what 인데 레시피의 길로는 갈 수 없다" + failedText() +
            ". 그 요소가 있는 화면으로 가거나 목표를 직접 이룬다. 레시피의 요소 글자는 녹화 때 것이라 지금은 다를 수 있다(개수·날짜 등)."
    }

    /** AI에게 줄 레시피 흐름: 이정표마다 했음/지금/남음 */
    private fun flowText(): String = buildString {
        planner.milestones.forEachIndexed { k, t ->
            append(k + 1).append(". ").append(describe(t)).append(" (").append(
                when {
                    k < passed -> "했음"
                    k == passed -> "지금 할 차례"
                    else -> "남음"
                }
            ).append(")\n")
        }
        append("레시피가 아는 화면: ").append(m.allStates.filter { !it.isProgress }.joinToString { it.path })
    }

    /**
     * AI가 목표를 보고 직접 누르며 간다(목표 복구와 같은 엔진). 상태 머신이 이어받을 수 있는 상태(거기서 목표로 가는 길이 있음)에 오면 멈추고,
     * 끝 상태에 닿으면 끝. 이어받으면 true. 실행당 [Machine.limit] aiRuns번까지
     */
    private suspend fun ai(situation: String): Boolean {
        val r = RecipeRunner.recovery ?: return false
        if (aiRuns >= m.limit("aiRuns")) {
            lastAiFail = "이번 실행에서 AI를 이미 ${aiRuns}번 부름"
            note("AI: $lastAiFail")
            return false
        }
        aiRuns++
        aiLeftStart = false
        val start = current
        val startView = ScreenView.of(ScreenReader.snapshot(service))
        retryStart = false
        val trace = mutableListOf<TraceStep>()
        var reachedFinal: String? = null
        handoff = null
        val ms = planner.milestones.getOrNull(passed)?.takeIf { (it.id to current) in failedAt }
        // 끝을 확인할 글자가 없는 레시피(조건 없는 끝 상태)는 AI가 "다 됐다"고 판단해 끝낼 수 있다
        val bare = m.allStates.firstOrNull { it.final == FinalKind.SUCCESS && it.isBareFinal }
        val ctx = GoalContext(
            service = service,
            machine = m,
            situation = situation,
            verify = m.allStates.firstOrNull { it.final == FinalKind.SUCCESS }?.conds?.seen?.firstOrNull(),
            flow = flowText(),
            note = ::note,
            checkpoint = {
                waitIfPaused()
                checkUserLeft(ScreenReader.snapshot(service).foregroundPackage)
            },
            screenshot = ::captureScreenshot,
            reached = reached@{
                val snap = ScreenReader.snapshot(service)
                remember(snap)
                // AI가 움직인 뒤에는 이정표를 다 안 지났어도 끝 상태를 본다 (AI가 이정표 일을 대신 했을 수 있다)
                // 조건 없는 끝 상태는 화면 비교뿐이라 이정표를 다 지난 뒤에만 (지나가는 화면과 헷갈림)
                val k = rec.recognize(
                    ScreenView.of(snap), finals = trace.isNotEmpty() || passed >= planner.milestones.size,
                    bareFinals = passed >= planner.milestones.size,
                ) { sel, ms2 -> recentMatch(sel, ms2) != null }
                val f = (k as? Recognizer.Result.Known)?.state?.takeIf { it.final != null } ?: return@reached null
                reachedFinal = f.path
                "끝 상태 ${name(f.path)}: " + evidence(f, snap)
            },
            expectedPackage = expectedPackage,
            takeover = { snap, moved -> takeoverAt(snap, moved, start, startView) },
            acted = { b, a, af ->
                trace += TraceStep(seenOf(b, if (trace.isEmpty()) start else null), a, seenOf(af, null))
                // 같은 화면들을 3번 넘게 오가면 실패 (AI가 맴돎)
                track(af, scrolled = a == Learner.SCROLL || a == Learner.SWIPE)
            },
            allowDone = bare != null,
        )
        note("AI 부름 (${aiRuns}/${m.limit("aiRuns")}): $situation")
        val out = try {
            r.reachGoal(ctx)
        } catch (e: CancellationException) {
            throw e
        } catch (e: StepFailed) {
            throw e
        } catch (e: Exception) {
            SrLog.e(TAG, "[$runId] AI 중 오류", e)
            GoalOutcome.Failed("AI 오류: ${e.javaClass.simpleName}: ${e.message}")
        }
        note("AI 결과: ${out.message}")
        when (out) {
            is GoalOutcome.Reached -> {
                if (reachedFinal == null && bare != null) {
                    assumed = "AI 판단: 목표를 이뤘다고 봄 (끝을 확인할 글자가 없는 레시피)"
                    note(assumed!!)
                    traces += trace.toList() to ms
                    current = bare.path
                    return true
                }
                val f = reachedFinal ?: return false.also { lastAiFail = "AI가 끝났다고 했지만 끝 상태를 확인하지 못함" }
                traces += trace.toList() to ms
                current = f
                return true
            }
            is GoalOutcome.Resume -> {
                val (state, p) = handoff ?: return false.also { lastAiFail = "이어받을 상태를 잃음" }
                if (p < passed) note("이정표를 ${p + 1}번째로 되돌림 (앞 이정표의 화면으로 돌아옴)")
                passed = p
                traces += trace.toList() to ms
                current = state
                // AI가 같은 자리에서 다시 막히지 않게: 그 상태에서 실패했던 전이는 다시 해 볼 수 있다 (화면이 바뀌었을 수 있음)
                // 출발 상태로 돌아왔어도 화면이 크게 바뀌었으면(가린 광고를 닫음) 거기서 실패한 전이도 다시
                failedAt.removeAll { it.second == state && (state != start || retryStart) }
                // AI가 움직였으면 페이지 내용이 바뀌었을 수 있다 (이벤트 참여 뒤에야 아래에 '출석체크하기'가 생김): 넘겨 찾기를 다시 할 수 있게
                if (trace.isNotEmpty()) revealed.clear()
                return true
            }
            is GoalOutcome.Failed -> {
                lastAiFail = out.message
                return false
            }
        }
    }

    /** AI가 출발 상태로 돌아왔는데 화면이 크게 바뀌어(가린 것을 치움) 거기서 실패한 전이를 다시 해 볼 때 */
    private var retryStart = false

    /** AI가 본 화면에서 상태 머신이 이어받을 수 있으면 그 이유 */
    private fun takeoverAt(snap: ScreenSnapshot, moved: Boolean, start: String, startView: ScreenView): String? {
        val view = ScreenView.of(snap)
        val k = rec.recognize(view, finals = false) as? Recognizer.Result.Known ?: return null
        val s = k.state.path
        if (!moved && s == start) return null
        if (s != start) aiLeftStart = true
        // AI가 다른 화면에 다녀와(이벤트 참여·동의 등) 출발 상태로 돌아옴: 페이지 내용이 바뀌었을 수 있다.
        // 넘겨야 보이는 자식이 있는 상태면 상태 머신이 넘겨 찾기부터 다시 한다 (참여 뒤 아래에 생긴 '출석체크하기')
        if (moved && s == start && aiLeftStart && hiddenKids(s).isNotEmpty()) {
            handoff = s to passed
            return "다른 화면에 다녀와 ${name(s)}으로 돌아옴 (넘겨서 다시 찾아봄)"
        }
        retryStart = moved && s == start &&
            ScreenPrint.jaccard(SigFeatures.frame(startView, SigFeatures.SALT).toSet(), SigFeatures.frame(view, SigFeatures.SALT).toSet()) < Learner.OVERLAY_JACCARD
        val failedAt = if (retryStart) this.failedAt.filterNot { it.second == s }.toSet() else this.failedAt
        // AI가 지금 이정표의 일을 대신 해서 그 도착 상태에 옴 (바뀐 버튼 글자를 누름 등) → 그 이정표는 지난 것으로
        val cur = planner.milestones.getOrNull(passed)
        val p0 = if (moved && cur != null && cur.to.orEmpty().any { Machine.within(s, it) } && !planner.isAt(s, cur.from)) passed + 1 else passed
        if (planner.next(s, p0, exclude, failedAt).let { it is Planner.Next.Run || it is Planner.Next.Finished }) {
            handoff = s to p0
            return "상태 머신이 ${name(s)}에서 이어받음" + if (p0 > passed) " (AI가 이정표 ${describe(cur!!)}를 대신 함)" else ""
        }
        // 뒤 이정표의 요소가 보임: 그 이정표로 (AI 중에 길에 다시 닿음).
        // 화면 구조가 같아 상태로는 못 가르는 곳(YouTube 재생목록 화면 = 내 페이지)에서 AI가 앞 일을 대신 했을 때
        if (moved) for (p in passed + 1 until planner.milestones.size) {
            val mk = planner.milestones[p]
            val tap = mk.action as? Action.Tap ?: continue
            val from = mk.from.firstOrNull { it != Machine.START && it != Machine.ANY } ?: continue
            if ((mk.id to from) !in failedAt && snap.find(tap.target) != null) {
                handoff = from to p
                return "뒤 이정표 ${describe(mk)}의 요소가 보임"
            }
        }
        // 앞 이정표의 출발 화면으로 돌아옴 (동의 뒤 '출석체크하기'가 다시 보임): 그 이정표부터 다시
        if (moved) for (p in passed - 1 downTo 0) {
            val mk = planner.milestones[p]
            if (planner.isAt(s, mk.from) && (mk.id to s) !in failedAt) {
                handoff = s to p
                return "앞 이정표 ${describe(mk)}의 화면 ${name(s)}으로 돌아옴"
            }
        }
        return null
    }

    private fun seenOf(snap: ScreenSnapshot, fallback: String?): SeenScreen {
        val v = ScreenView.of(snap)
        val k = (rec.recognize(v, finals = true) as? Recognizer.Result.Known)?.state?.path
        val state = k ?: fallback?.takeIf { it != Machine.START }
        return SeenScreen(state, v, ScreenPrint.of(snap).name)
    }

    // ── 배우기 ──

    /** 확실한 방문: 예상한 도착 상태가 인식됨. 특징은 sig가 있는 상태만 센다. 표본이 모자란 화면이면 트리·사진을 모아 둔다(성공하면 씀) */
    private suspend fun visit(s: MState, snap: ScreenSnapshot) {
        // 표본은 sig 없는 상태(내장 레시피처럼 조건으로만 알아보는 화면)도 남긴다: 애매할 때 그림으로 가르는 데 쓴다
        if (s.sig != null) visits.getOrPut(s.path) { mutableListOf() } += SigFeatures.Seen.of(ScreenView.of(snap), SigFeatures.SALT)
        sample(s, snap)
    }

    private class Sample(val path: String, val app: String, val activity: String?, val popup: Boolean, val nodes: List<ScreenSamples.Node>, val photo: Bitmap?, val w: Int, val h: Int)

    private val samples = mutableListOf<Sample>()

    /** 실행 시작 때의 상태 경로 → 화면 모델의 화면 이름 */
    private val sampleKeys: Map<String, String> by lazy { ScreenSamples.keys(service.applicationContext, m) }

    private suspend fun sample(s: MState, snap: ScreenSnapshot) {
        if (samples.any { it.path == s.path }) return
        val app = ScreenModel.appOf(m, s) ?: return
        val key = sampleKeys[s.path] ?: return
        if (!ScreenSamples.wanted(service.applicationContext, app, key)) return
        val photo = captureScreenshot()
        if (photo == null) note("화면 표본: 사진을 찍지 못해 트리만 (${name(s.path)})")
        val dm = service.resources.displayMetrics
        samples += Sample(s.path, app, snap.activity, snap.popup, ScreenSamples.nodes(snap), photo, photo?.width ?: dm.widthPixels, photo?.height ?: dm.heightPixels)
    }

    /** 모아 둔 표본을 화면 모델의 화면 이름으로 쓴다. 저장 뒤 이름이 바뀌었으면 users로 다시 찾음 */
    private fun writeSamples() {
        if (samples.isEmpty()) return
        val ctx = service.applicationContext
        val keys = runCatching { ScreenSamples.keys(ctx, m) }.getOrElse { sampleKeys }
        val done = mutableListOf<String>()
        for (x in samples) {
            val key = keys[x.path] ?: sampleKeys[x.path] ?: continue
            try {
                done += ScreenSamples.write(ctx, x.app, key, x.activity, x.popup, x.nodes, x.photo, x.w, x.h)
            } catch (e: IOException) {
                SrLog.e(TAG, "[$runId] 화면 표본 저장 실패: $key", e)
                note("화면 표본 저장 실패: ${e.message}")
                Notifier.info(ctx, "화면 표본 저장 실패: ${m.name}", e.message ?: e.javaClass.simpleName)
            }
        }
        if (done.isNotEmpty()) note("화면 표본 저장: " + done.joinToString())
    }

    override fun afterSuccess() {
        saveLearned()
        writeSamples()
    }

    private fun saveLearned() {
        var mm = m
        val changes = mutableListOf<String>()
        // 끝을 확인하지 못한 성공(추정)에서는 AI가 찾은 길을 배우지 않는다: 엉뚱한 곳을 눌러 화면만 바뀐 것일 수 있다
        if (assumed != null && traces.isNotEmpty()) {
            note("끝을 확인하지 못한 성공이라 AI가 찾은 길은 배우지 않음 ($assumed)")
            traces.clear()
        }
        for ((trace, ms) in traces) {
            val r = Learner.learnPath(mm, trace, SigFeatures.SALT, ms)
            mm = r.machine
            changes += r.changes
        }
        val learnedPath = mm != m
        if (learnedPath && !AiSettings.load(service.applicationContext).autoImprove) {
            note("레시피 자동 개선 꺼짐: AI가 찾은 길을 저장하지 않음 (${changes.joinToString("; ")})")
            mm = m
        }
        mm = Learner.stats(mm, uses, fails, SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date()), skipped)
        mm = Learner.sigsSeen(mm, visits)
        // 템플릿으로 넣은 단계 뒤의 모르는 화면, 확인 글자 없는 끝(`완료`): 이번에 본 화면으로 채운다 (녹화가 상태를 만드는 것과 같이).
        // 추정 성공이어도: 진행 상태 화면은 다음 동작의 요소를 찾은 화면이고, 끝 화면은 사람이 정한 길의 끝이다
        val learnedStates = mutableListOf<String>()
        for ((path, v) in progressViews) {
            val next = Learner.learnProgress(mm, path, v, SigFeatures.SALT)
            if (next != mm) learnedStates += path
            mm = next
        }
        m.state(current)?.takeIf { it.isBareFinal && it.sig == null }?.let { end ->
            val next = Learner.learnProgress(mm, end.path, ScreenView.of(snapshot()), SigFeatures.SALT)
            if (next != mm) learnedStates += end.path
            mm = next
        }
        if (learnedStates.isNotEmpty()) note("모르던 화면을 배움: " + learnedStates.joinToString { name(it) })
        // 차례로 누르기 지도: 같은 찾기 조건의 전이마다
        if (eachMaps.isNotEmpty()) mm = mm.copy(transitions = mm.transitions.map { t ->
            val map = (t.action as? Action.Tap)?.target?.takeIf { t.tryEach }?.let { eachMaps[it.resourceId ?: it.toString()] }
            if (map.isNullOrEmpty()) t else t.copy(extra = t.extra + (EACH_MAP to JSONObject().apply {
                map.toSortedMap().forEach { (from, ks) -> put(from, JSONObject().apply { ks.toSortedMap().forEach { (k, r) -> put(k.toString(), r) } }) }
            }))
        })
        if (changes.isNotEmpty()) note("배운 것: " + changes.joinToString("; "))
        if (visits.isNotEmpty()) note("화면 특징을 센 상태: " + visits.keys.joinToString { name(it) })
        val file = src.file
        if (file == null) {
            // 내장 레시피: 사용 기록·특징만으로는 사본을 만들지 않는다(앱 업데이트로 바뀐 내장본을 가리지 않게).
            // AI가 찾은 길은 사용자 폴더에 같은 id로 저장해 다음부터 쓴다
            if (!learnedPath) {
                // 화면 특징은 앱별 화면 모델에 저장한다(내장 레시피 파일은 그대로). 사용 기록은 남기지 않는다
                runCatching { ScreenStore.store(service.applicationContext, mm, ScreenModel.Mode.UPDATE).models.map { it.pkg } }.fold(
                    onSuccess = { apps ->
                        note(if (apps.isEmpty()) "내장 레시피: 저장할 화면 특징 없음 (사용 기록은 저장하지 않음)" else "내장 레시피: 화면 특징을 화면 모델에 저장 (${apps.joinToString()})")
                    },
                    onFailure = {
                        SrLog.e(TAG, "[$runId] 화면 모델 저장 실패", it)
                        note("화면 모델 저장 실패: ${it.message}")
                        Notifier.info(service.applicationContext, "화면 특징 저장 실패: ${m.name}", it.message ?: it.javaClass.simpleName)
                    },
                )
                return
            }
            runCatching { RecipeRepository.save(service.applicationContext, m.id, MachineJson.write(mm), backup = false) }.fold(
                onSuccess = {
                    note("내장 레시피를 사용자 폴더에 저장 (AI가 찾은 길): ${it.name}")
                    Notifier.info(service.applicationContext, "레시피를 고쳤습니다: ${m.name}", changes.joinToString("\n"))
                },
                onFailure = {
                    SrLog.e(TAG, "[$runId] 내장 레시피 저장 실패", it)
                    note("레시피 저장 실패: ${it.message}")
                    Notifier.info(service.applicationContext, "레시피 저장 실패: ${m.name}", it.message ?: it.javaClass.simpleName)
                },
            )
            return
        }
        RecipeRepository.saveMachine(service.applicationContext, file, mm).fold(
            onSuccess = {
                note("레시피에 저장 (사용 기록" + (if (learnedPath) ", AI가 찾은 길" else "") + (if (visits.isNotEmpty() || learnedStates.isNotEmpty()) ", 화면 특징" else "") + ")")
                if (learnedPath) Notifier.info(service.applicationContext, "레시피를 고쳤습니다: ${m.name}", changes.joinToString("\n"))
            },
            onFailure = {
                SrLog.e(TAG, "[$runId] 레시피 저장 실패", it)
                note("레시피 저장 실패: ${it.message}")
                Notifier.info(service.applicationContext, "레시피 저장 실패: ${m.name}", it.message ?: it.javaClass.simpleName)
            },
        )
    }

    companion object {
        /** 실행당 AI 화면 판정 횟수 */
        private const val JUDGE_MAX = 2

        /** 같은 애매함의 그림 판정을 다시 쓰는 시간 (스크린샷은 1초에 1장) */
        private const val IMAGE_REUSE_MS = 3_000L

        /** 앱 실행·링크 열기는 첫 화면까지 오래 걸릴 수 있다 */
        private const val LAUNCH_MS = 15_000L

        /** 자식 상태를 찾아 넘기는 최대 번수와, 넘긴 뒤 기다림 */
        private const val REVEAL_SCROLLS = 4
        private const val REVEAL_SETTLE_MS = 800L
        private const val REVEAL_STOP_MS = 1_000L
        /** 차례로 누르기 최대 횟수 (HoYoLAB 게임 10개쯤: 끝에서 끝까지 두 번 가도 됨) */
        private const val TRY_EACH_MAX = 30
        /** 옆으로 넘기며 찾기: 가로 목록 하나를 넘기는 최대 번수 */
        private const val SWIPE_FIND_MAX = 8
        /** 실행 한 번에 탭 바꾸기 최대 번수 */
        private const val TAB_SWITCH_MAX = 3
        /** 예상 탭의 부모 화면에 다른 탭이 열려 있을 때 앱이 탭을 스스로 바꾸길 기다리는 시간(켜질 때 잠깐 예전 탭이 보임) */
        private const val OTHER_TAB_WAIT_MS = 3_000L
        /** 조건 없는 끝 상태를 화면 구조(id)만으로 알아보는 기준 */
        private const val BARE_FINAL_IDS = 0.9f
        /** 그림 찾기 점수(정규화 상관) 기준 */
        private const val IMAGE_MIN_SCORE = 0.8
        /** 이 점수 이상이면 바로 누름. 그 아래(애매)면 [IMAGE_SETTLE_MS] 더 보고 가장 나은 자리 */
        private const val IMAGE_SURE_SCORE = 0.9
        private const val IMAGE_SETTLE_MS = 1_000L
        /** 차례로 누르기 지도를 저장하는 전이 키 (화면 → 몇 번째(0부터) → 결과 화면) */
        private const val EACH_MAP = "_eachMap"
    }
}
