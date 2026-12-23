package io.nyangmeong.smartroutine.recorder

import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Rect
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import io.nyangmeong.smartroutine.SrLog
import io.nyangmeong.smartroutine.entry.ShortcutPublisher
import io.nyangmeong.smartroutine.recipe.Action.Scroll.Dir
import io.nyangmeong.smartroutine.recipe.MachineJson
import io.nyangmeong.smartroutine.recipe.RecipeRepository
import io.nyangmeong.smartroutine.recipe.RecordToV3
import io.nyangmeong.smartroutine.recipe.ScreenView
import io.nyangmeong.smartroutine.recipe.Selector
import io.nyangmeong.smartroutine.runner.Notifier
import io.nyangmeong.smartroutine.runner.RecipeRunner
import io.nyangmeong.smartroutine.screen.ScreenPrint
import io.nyangmeong.smartroutine.screen.ScreenReader
import io.nyangmeong.smartroutine.screen.ScreenSnapshot
import io.nyangmeong.smartroutine.screen.UiElement
import io.nyangmeong.smartroutine.service.RoutineAccessibilityService
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 녹화 모드: 사용자가 직접 한 번 하면 그대로 레시피를 만든다. 저장은 v3 상태 머신 ([RecordToV3], 명세 10장).
 *
 * - 앱이 앞으로 오면 → launch 전이
 * - 무언가를 누르면(TYPE_VIEW_CLICKED) → 누른 요소의 글자/설명/id로 tap 전이. 누르기 직전 화면이 출발 상태, 다음 동작 직전 화면이 도착 상태.
 *   누르기 전에 스크롤했으면 scrollToFind
 * - 마지막으로 누른 뒤 새로 나타난 글자(잠깐 뜨는 완료 팝업 등) → 끝 상태(recentMs) 후보
 * - 누르기 기록 없이 화면이 바뀌면 무엇을 눌렀는지 화면 아래 카드로 묻는다. YouTube는 ⋮ 메뉴 항목과 ← 버튼이
 *   클릭 이벤트를 보내지 않는다. 후보는 바뀌기 전 화면에서 사라진 버튼들
 * - 휴대폰 뒤로가기(제스처·버튼)는 접근성 이벤트가 없다 (키를 받으려면 모든 키 입력을 보는 권한이 필요해 쓰지 않음).
 *   그래서 앞에서 본 화면으로 돌아가면 카드의 맨 앞에 '뒤로'를 둬서 고르게 한다 → back 단계
 *
 * - 넘겨서 화면(탭 페이지)이 바뀌면 카드에 넘기기 항목이 나온다. 가로 목록(카드 줄)을 넘긴 뒤 누르면 그 누르기에 swipeToFind
 * - 글자를 치면(TYPE_VIEW_TEXT_CHANGED) 마지막 글자로 input 전이(비밀번호 칸은 기록하지 않음). 길게 누르면 longPress
 * - 같은 글자의 버튼이 여럿이면(카드마다 '받기') 그 카드 안의 한 번만 나오는 글자를 near로
 *
 * 한 번 녹화로는 알 수 없는 것(가끔만 나오는 동의 화면, 업데이트 안내)은 AI가 찾은 길을 배우거나 편집 화면에서 보완한다.
 * 글자도 id도 없는 요소(게임 화면 등)는 className만 남기고 "_note"로 표시한다.
 */
class RecipeRecorder(private val service: RoutineAccessibilityService) {
    private companion object {
        const val TAG = "Recorder"
        const val POLL_MS = 400L
        const val LABEL_MAX = 30
        /** 공백 없이 영문·숫자·_-. 로만 되어 있고 _나 숫자가 섞인 글자 (예: Main_04, img-2, btn_ok.png) */
        val FILE_LIKE = Regex("(?=.*[_0-9])[A-Za-z0-9_.-]{3,40}")
        const val VERIFY_WINDOW_MS = 8_000L
        /** 기록한 누르기·앱 열기 뒤 이 시간 안의 화면 변화는 그 누르기 결과(로딩 등)로 본다 */
        const val QUIET_MS = 3_000L
        const val ASKED_NOTE = "녹화 때 클릭 신호가 없어 직접 고른 항목"
        const val BACK_CHOICE = "뒤로 (휴대폰 뒤로가기)"
        const val ENTER_CHOICE = "키보드의 완료·검색 키"
        /** 넘기기 항목 (카드) → 방향 */
        val SWIPE_CHOICES = linkedMapOf(
            "옆으로 넘김 (다음 페이지)" to io.nyangmeong.smartroutine.recipe.Action.Scroll.Dir.NEXT,
            "옆으로 넘김 (이전 페이지)" to io.nyangmeong.smartroutine.recipe.Action.Scroll.Dir.PREV,
            "아래로 넘김" to io.nyangmeong.smartroutine.recipe.Action.Scroll.Dir.DOWN,
            "위로 넘김" to io.nyangmeong.smartroutine.recipe.Action.Scroll.Dir.UP,
        )
        /** 넘긴 뒤 이 시간 안에 화면이 바뀌면 넘겨서 바뀐 것일 수 있다 */
        const val SWIPE_RECENT_MS = 4_000L
    }

    private sealed class Rec {
        data class Launch(val pkg: String) : Rec()
        data class Tap(
            val target: Selector, val scroll: Boolean, val note: String?, val desc: String, val before: RecordToV3.Screen?,
            /** 글자 없는 같은 id 요소 중 하나: 실행 때 도착할 때까지 차례로 */
            val tryEach: Boolean = false,
            /** 누르기 전에 가로 목록을 넘김 */
            val swipe: Boolean = false,
            val long: Boolean = false,
        ) : Rec()
        /** 휴대폰 뒤로가기 (카드에서 고름) */
        data class Back(val before: RecordToV3.Screen?) : Rec()
        /** 넘겨서 화면이 바뀜 (카드에서 고름) */
        data class Swipe(val dir: io.nyangmeong.smartroutine.recipe.Action.Scroll.Dir, val before: RecordToV3.Screen?) : Rec()
        /** 글자 넣기 (치는 동안 마지막 글자로 고쳐 씀) */
        data class Input(val text: String, val into: Selector?, val enter: Boolean, val before: RecordToV3.Screen?) : Rec()
    }

    private fun recScreen(snap: ScreenSnapshot) = RecordToV3.Screen(ScreenView.of(snap), ScreenPrint.of(snap).hint().name)

    @Volatile
    var active = false
        private set

    private val lock = Any()
    private val steps = mutableListOf<Rec>()
    private var currentPkg: String? = null
    private var startedAt = 0L
    private var lastTapAt = 0L
    private var scrolledSinceTap = false
    /** 마지막 기록 뒤 사용자가 가로 목록을 넘김 */
    private var swipedSinceTap = false
    /** 마지막으로 넘긴 시각(벽시계)과 방향 (카드에서 맨 앞에 둘 넘기기 항목) */
    private var lastSwipeAt = 0L
    private var lastSwipeDir: io.nyangmeong.smartroutine.recipe.Action.Scroll.Dir? = null
    /** 지금 글자를 넣고 있는 input 기록의 자리와 칸 (다른 칸이면 새 기록) */
    private var inputAt = -1
    private var inputField: String? = null
    private var passwordNoted = false
    private var lastSnapshot: ScreenSnapshot? = null

    /** 최근 화면들과 다 읽은 시각(uptime). 누른 순간보다 먼저 읽은 것을 "누르기 직전 화면"으로 고른다 */
    private class Timed(val snap: ScreenSnapshot, val doneAt: Long)
    private val history = ArrayDeque<Timed>()
    private var lastClickUptime = 0L
    private var tapCount = 0

    /** 클릭 기록 없이 바뀐 화면을 찾기 위한 앞 화면, 마지막 기록 시각(벽시계) */
    private var prevSnap: ScreenSnapshot? = null
    private var lastRecordAt = 0L
    private var asking = false
    /** 녹화 중 지나온 화면(구조)들. 앞에서 본 화면으로 돌아가면 뒤로가기였을 수 있다 */
    private val visitedScreens = ArrayDeque<io.nyangmeong.smartroutine.recipe.ScreenHint>()

    /** 팝업이 처음 보였을 때의 누르기 수. 닫힐 때 그대로면 팝업 안 누르기가 기록 안 된 것 */
    private var tapsAtPopup = -1
    /** 버튼이 제대로 보였던 마지막 팝업 화면. 닫히는 애니메이션 중에는 팝업 안이 비어 읽혀서 후보를 여기서 만든다 */
    private var popupSnap: ScreenSnapshot? = null

    /** 녹화 중 화면에서 본 글자 → 처음 본 시각 */
    private val firstSeen = HashMap<String, Long>()
    private var pollJob: Job? = null
    private var ignoredPackages: Set<String> = emptySet()

    fun start(): Result<Unit> {
        if (active) return Result.failure(IllegalStateException("이미 녹화 중"))
        if (RecipeRunner.isRunning) return Result.failure(IllegalStateException("레시피 실행 중에는 녹화할 수 없음"))
        if (!service.canReadScreen) return Result.failure(IllegalStateException("화면 읽기 권한 없음"))
        synchronized(lock) {
            steps.clear()
            firstSeen.clear()
            currentPkg = null
            lastTapAt = 0L
            scrolledSinceTap = false
            swipedSinceTap = false
            lastSwipeAt = 0L
            lastSwipeDir = null
            inputAt = -1
            inputField = null
            passwordNoted = false
            lastSnapshot = null
            history.clear()
            visitedScreens.clear()
            lastClickUptime = 0L
            tapCount = 0
            prevSnap = null
            lastRecordAt = 0L
            asking = false
            tapsAtPopup = -1
            popupSnap = null
            startedAt = System.currentTimeMillis()
            ignoredPackages = buildIgnoredPackages()
        }
        active = true
        SrLog.i(TAG, "녹화 시작 (무시할 패키지: $ignoredPackages)")
        service.overlay.showRecording(onSave = { save() }, onCancel = { cancel() })
        pollJob = service.scope.launch {
            while (isActive && active) {
                val snap = ScreenReader.snapshot(service)
                val now = System.currentTimeMillis()
                synchronized(lock) {
                    if (snap.foregroundPackage !in ignoredPackages) {
                        lastSnapshot = snap
                        history.addLast(Timed(snap, SystemClock.uptimeMillis()))
                        while (history.size > 8) history.removeFirst()
                    }
                    watchUnrecorded(snap)
                    for (e in snap.elements) {
                        if (e.text.isNotBlank()) firstSeen.putIfAbsent(e.text.trim(), now)
                        if (e.desc.isNotBlank()) firstSeen.putIfAbsent(e.desc.trim(), now)
                    }
                }
                delay(POLL_MS)
            }
        }
        return Result.success(Unit)
    }

    fun cancel() {
        if (!active) return
        stopInternal()
        SrLog.i(TAG, "녹화 취소")
        Notifier.info(service, "녹화 취소", "레시피를 저장하지 않았습니다.")
    }

    /** 녹화를 끝내고 레시피 파일로 저장한다. 저장한 파일, 실패하면 null (이유는 알림으로). */
    fun save(): File? {
        if (!active) return null
        stopInternal()
        val (json, summary) = synchronized(lock) { buildJson() } ?: run {
            SrLog.w(TAG, "녹화된 단계 없음 → 저장 안 함")
            Notifier.info(service, "녹화 저장 안 됨", "기록된 동작이 없습니다. 앱을 열고 눌러 본 뒤 ✓를 누르세요.")
            return null
        }
        val id = json.id
        return try {
            val text = MachineJson.write(json)
            MachineJson.parse(text, "녹화 $id") // 저장 전에 다시 읽히는지 검증
            val warns = MachineJson.check(json)
            if (warns.isNotEmpty()) SrLog.w(TAG, "녹화 레시피 경고: $warns")
            val dir = RecipeRepository.userRecipeDir(service) ?: error("외부 저장소를 쓸 수 없음")
            if (!dir.exists()) dir.mkdirs()
            val f = File(dir, "$id.json")
            f.writeText(text)
            SrLog.i(TAG, "녹화 저장(v3): ${f.absolutePath}\n$text")
            ShortcutPublisher.publish(service, RecipeRepository.loadAll(service).recipes)
            Notifier.info(service, "녹화 저장: ${json.name}", "$summary\n${f.absolutePath}")
            f
        } catch (e: Exception) {
            SrLog.e(TAG, "녹화 저장 실패", e)
            Notifier.info(service, "녹화 저장 실패", e.message ?: e.javaClass.simpleName)
            null
        }
    }

    private fun stopInternal() {
        service.overlay.dismissAsk()
        active = false
        pollJob?.cancel()
        pollJob = null
        service.overlay.hide()
    }

    /** 서비스의 onAccessibilityEvent에서 호출 (메인 스레드) */
    fun onEvent(event: AccessibilityEvent) {
        if (!active) return
        val pkg = event.packageName?.toString() ?: return
        if (pkg in ignoredPackages) return
        when (event.eventType) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> {
                // 키보드 같은 보조 창은 활성 창이 아니므로 걸러진다
                val activePkg = service.rootInActiveWindow?.packageName?.toString()
                if (activePkg == pkg) onAppShown(pkg)
            }
            AccessibilityEvent.TYPE_VIEW_SCROLLED -> {
                // 사용자 스크롤로 보는 것: 화면의 큰 목록(높이 40% 이상)이 실제로 움직였을 때.
                // 자동으로 넘어가는 배너(ViewPager)는 작아서 빠지고, 화면이 뜰 때 나오는 스크롤 이벤트는 이동량이 0이라 빠진다.
                val r = Rect().also { event.source?.getBoundsInScreen(it) }
                val big = r.height() >= service.resources.displayMetrics.heightPixels * 0.4
                val dy = event.scrollDeltaY
                val moved = dy != 0 && dy != -1 // -1 = 이동량 정보 없음
                val dx = event.scrollDeltaX
                val side = dx != 0 && dx != -1 && (dy == 0 || dy == -1)
                if (pkg == currentPkg) synchronized(lock) {
                    if (big && moved) {
                        if (!scrolledSinceTap) SrLog.d(TAG, "사용자 스크롤 감지 (dy=$dy, ${event.className})")
                        scrolledSinceTap = true
                        lastSwipeAt = System.currentTimeMillis()
                        lastSwipeDir = if (dy > 0) Dir.DOWN else Dir.UP
                    } else if (side) {
                        // 가로 목록: 카드 줄·배너를 넘긴 뒤 누르면 실행 때도 넘겨서 찾는다. 자동으로 넘어가는 배너도 잡히지만
                        // swipeToFind는 요소가 안 보일 때만 쓰므로 해가 없다
                        if (!swipedSinceTap) SrLog.d(TAG, "가로 넘기기 감지 (dx=$dx, 높이 ${r.height()}, ${event.className})")
                        swipedSinceTap = true
                        if (big) {
                            lastSwipeAt = System.currentTimeMillis()
                            lastSwipeDir = if (dx > 0) Dir.NEXT else Dir.PREV
                        }
                    }
                }
            }
            AccessibilityEvent.TYPE_VIEW_CLICKED -> onClicked(pkg, event, long = false)
            AccessibilityEvent.TYPE_VIEW_LONG_CLICKED -> onClicked(pkg, event, long = true)
            AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED -> onTextChanged(pkg, event)
        }
    }

    private fun onAppShown(pkg: String) = synchronized(lock) {
        if (pkg == currentPkg) return@synchronized
        currentPkg = pkg
        lastRecordAt = System.currentTimeMillis()
        steps += Rec.Launch(pkg)
        scrolledSinceTap = false
        swipedSinceTap = false
        inputAt = -1
        SrLog.i(TAG, "기록: launch $pkg")
    }

    /**
     * 글자를 침: 같은 칸이면 마지막 기록을 고쳐 쓰고, 다른 칸이면 새 기록. 칸은 안정적인 id가 있으면 그 id, 없으면
     * 실행 때 "지금 입력 중인 칸"을 쓴다. 비밀번호 칸은 기록하지 않는다(파일에 남지 않게)
     */
    private fun onTextChanged(pkg: String, event: AccessibilityEvent) {
        if (pkg != currentPkg) return
        if (event.isPassword) {
            if (!passwordNoted) {
                passwordNoted = true
                SrLog.i(TAG, "비밀번호 칸은 녹화하지 않음")
                Notifier.info(service, "비밀번호는 녹화하지 않습니다", "비밀번호 칸에 친 글자는 레시피에 저장되지 않습니다.")
            }
            return
        }
        val node = event.source
        val text = node?.text?.toString() ?: event.text?.joinToString("").orEmpty()
        val field = node?.let { "${it.viewIdResourceName}|${Rect().also(it::getBoundsInScreen).toShortString()}" }
        val id = node?.viewIdResourceName.orEmpty().takeIf { it.isNotEmpty() && Selector.isStableId(it) }
        synchronized(lock) {
            lastRecordAt = System.currentTimeMillis()
            val cur = steps.getOrNull(inputAt) as? Rec.Input
            // 같은 칸, 또는 바로 앞이 빈 글자(칸을 비운 순간: 칸이 커지며 자리가 바뀌어 다른 칸으로 잡힘)면 고쳐 쓴다
            if (cur != null && inputAt == steps.lastIndex && (inputField == field || cur.text.isEmpty())) {
                inputField = field
                steps[inputAt] = cur.copy(text = text)
                return
            }
            val snap = history.lastOrNull()?.snap
            val screen = snap?.takeIf { it.foregroundPackage == pkg }?.let(::recScreen)
            steps += Rec.Input(text, id?.let { Selector(resourceId = it) }, false, screen)
            inputAt = steps.lastIndex
            inputField = field
            SrLog.i(TAG, "기록: 글자 넣기 (칸 ${id ?: "입력 중인 칸"}) 화면=${screen?.name}")
        }
    }

    private fun onClicked(pkg: String, event: AccessibilityEvent, long: Boolean) {
        if (pkg != currentPkg) onAppShown(pkg)
        val node = event.source
        // 입력 중인 칸을 다시 누른 것은 글자 넣기의 일부
        if (!long && node?.isEditable == true && (steps.lastOrNull() as? Rec.Input) != null) return
        val (selector, note0, desc, fromChild) = selectorFor(node, event)
        var target = selector
        var note = note0
        var tryEach = false
        synchronized(lock) {
            // 누르기 직전 화면: 누른 시각보다 먼저 다 읽은 것 중 마지막. 0.4초마다 읽으므로 그냥 마지막 것을 쓰면
            // 누른 뒤 화면(탭이 이미 바뀜)이 섞일 수 있다. 앞 누르기 뒤로 읽은 게 없으면(너무 빨리 누름) 모름
            val clickAt = event.eventTime
            val snap = history.lastOrNull { it.doneAt <= clickAt && it.doneAt > lastClickUptime }?.snap
            if (snap == null) SrLog.d(TAG, "누르기 직전 화면 없음 (앞 누르기 뒤 ${clickAt - lastClickUptime}ms 만에 누름)")
            lastClickUptime = clickAt
            lastRecordAt = System.currentTimeMillis()
            tapCount++
            if (node != null && snap != null && selector.className == null) {
                val r = Rect().also { node.getBoundsInScreen(it) }
                val matches = snap.findAll(selector)
                val idx = matches.indexOfFirst { r.contains(it.bounds.centerX(), it.bounds.centerY()) }
                if (idx > 0) target = target.copy(index = idx)
                if (fromChild && matches.size > 1) {
                    // 글자 없는 같은 id 아이콘: 몇 번째인지는 목록이 움직이면 달라진다 → 실행 때 녹화한 자리를 먼저, 안 되면 차례로
                    tryEach = true
                    note = tryEachNote(selector, matches.size)
                } else if (matches.size > 1 && idx >= 0) {
                    // 같은 글자의 버튼이 여럿(카드마다 '받기'): 몇 번째보다 그 카드 안의 글자가 덜 바뀐다
                    nearFor(node, selector, snap, r)?.let { target = it }
                }
            }
            // 누르기 직전 화면 (0.4초마다 읽어 둔 것). 누른 뒤 화면은 이미 바뀌었을 수 있다(탭 선택 등)
            val screen = snap?.takeIf { it.foregroundPackage == pkg }?.let(::recScreen)
            steps += Rec.Tap(target, scrolledSinceTap, note, desc, screen, tryEach, swipedSinceTap, long)
            SrLog.i(TAG, "기록: ${if (long) "longPress" else "tap"} ${target.toJson()} scroll=$scrolledSinceTap swipe=$swipedSinceTap tryEach=$tryEach ${note ?: ""} ($desc) 화면=${screen?.name}")
            scrolledSinceTap = false
            swipedSinceTap = false
            inputAt = -1
            lastTapAt = System.currentTimeMillis()
        }
    }

    /**
     * 같은 글자의 버튼이 여럿일 때: 누른 요소의 조상을 안쪽부터 올라가며, 그 안에서 화면에 한 번만 나오는 글자(숫자 없음)를 찾아
     * near로. 그 조건으로 찾은 첫 요소가 누른 자리일 때만 쓴다 (아니면 몇 번째(index) 그대로)
     */
    private fun nearFor(node: AccessibilityNodeInfo, sel: Selector, snap: ScreenSnapshot, at: Rect): Selector? {
        val label = sel.textAny.firstOrNull() ?: sel.textContains.firstOrNull()
        var anc: AccessibilityNodeInfo? = node.parent
        var depth = 0
        while (anc != null && depth < 5) {
            val texts = mutableListOf<String>()
            collectAllLabels(anc, 0, texts)
            val anchor = texts.firstOrNull { t ->
                t != label && t.length in 2..30 && t.none(Char::isDigit) && '\n' !in t &&
                    snap.findAll(Selector(textAny = listOf(t))).size == 1
            }
            if (anchor != null) {
                val cand = sel.copy(index = 0, near = Selector(textAny = listOf(anchor)))
                val first = snap.find(cand)
                if (first != null && at.contains(first.bounds.centerX(), first.bounds.centerY())) {
                    SrLog.d(TAG, "같은 글자 버튼 ${snap.findAll(sel.copy(index = 0)).size}개 → '$anchor' 옆의 것")
                    return cand
                }
            }
            anc = anc.parent
            depth++
        }
        return null
    }

    private fun collectAllLabels(node: AccessibilityNodeInfo, depth: Int, out: MutableList<String>) {
        if (depth > 6 || out.size >= 30) return
        for (i in 0 until node.childCount) {
            val c = node.getChild(i) ?: continue
            val t = c.text?.toString()?.trim().orEmpty().ifEmpty { c.contentDescription?.toString()?.trim().orEmpty() }
            if (t.isNotEmpty()) out += t
            collectAllLabels(c, depth + 1, out)
        }
    }

    /** 누른 요소를 다시 찾을 조건과 메모. [fromChild]: 누른 요소가 아니라 안쪽 요소의 id */
    private data class Pick(val selector: Selector, val note: String?, val desc: String, val fromChild: Boolean = false)

    private fun tryEachNote(sel: Selector, n: Int) =
        "글자 없는 같은 id 요소(${sel.resourceId?.substringAfter(":id/")}) ${n}개 중 하나: 실행 때 다음 화면이 나올 때까지 차례로 누름"

    /** 누른 요소를 다시 찾을 조건. 글자 > 설명 > 자식의 글자 > 안정적인 id > 안쪽 요소의 id > 클래스(최후, AI 복구 필요) 순 */
    private fun selectorFor(node: AccessibilityNodeInfo?, event: AccessibilityEvent): Pick {
        val own = node?.let { it.text?.toString()?.trim().orEmpty().ifEmpty { it.contentDescription?.toString()?.trim().orEmpty() } }.orEmpty()
        val label = own.ifEmpty { node?.let { firstLabel(it, 0) }.orEmpty() }
            .ifEmpty { event.text?.joinToString(" ")?.trim().orEmpty() }
            .ifEmpty { event.contentDescription?.toString()?.trim().orEmpty() }
        val cls = node?.className?.toString()?.substringAfterLast('.') ?: event.className?.toString()?.substringAfterLast('.').orEmpty()
        if (label.isNotEmpty()) {
            val sel = if (label.length <= LABEL_MAX) Selector(textAny = listOf(label)) else Selector(textContains = listOf(label.take(20)))
            // 웹 이미지의 대체 글자가 파일 이름(Main_04, btn_attend.png)인 경우: 지금은 찾히지만 페이지가 바뀌면 달라지기 쉽다
            val note = if (FILE_LIKE.matches(label)) "파일 이름 같은 글자('$label'). 페이지가 바뀌면 달라질 수 있음 → 못 찾으면 AI 복구" else null
            return Pick(sel, note, "'$label'")
        }
        val id = node?.viewIdResourceName.orEmpty()
        if (id.isNotEmpty() && Selector.isStableId(id)) return Pick(Selector(resourceId = id), null, "id=$id")
        // 글자 없는 아이콘 버튼(HoYoLAB 게임 아이콘): 안쪽 요소의 안정적인 id. 같은 id가 여럿이면 onClicked에서 차례로 누르기로
        node?.let { stableChildId(it, 0) }?.let { cid -> return Pick(Selector(resourceId = cid), null, "안쪽 id=$cid", fromChild = true) }
        return Pick(Selector(className = cls.ifEmpty { "View" }), "글자/id 없는 요소 ($cls). 다시 찾기 어려움 → AI 복구 필요", cls)
    }

    /**
     * 글자 없는 카드의 이름: 안쪽 글자 중 숫자 없는 첫 글자, 없으면 첫 글자.
     * 숫자가 든 글자("동영상 553개", "3:34", "조회수 18,564회")는 날마다 바뀌어 다시 찾기 어렵다
     */
    private fun firstLabel(node: AccessibilityNodeInfo, depth: Int): String? {
        val all = mutableListOf<String>()
        collectLabels(node, depth, all)
        SrLog.d(TAG, "카드 안 글자: $all")
        return all.firstOrNull { t -> t.none(Char::isDigit) } ?: all.firstOrNull()
    }

    /** 안쪽(깊이 3까지)에서 처음 나오는 안정적인 id. 다른 버튼 안은 보지 않는다 */
    private fun stableChildId(node: AccessibilityNodeInfo, depth: Int): String? {
        if (depth > 3) return null
        for (i in 0 until node.childCount) {
            val c = node.getChild(i) ?: continue
            if (c.isClickable) continue
            val cid = c.viewIdResourceName.orEmpty()
            if (cid.isNotEmpty() && Selector.isStableId(cid)) return cid
            stableChildId(c, depth + 1)?.let { return it }
        }
        return null
    }

    private fun collectLabels(node: AccessibilityNodeInfo, depth: Int, out: MutableList<String>) {
        if (depth > 4 || out.size >= 12) return
        for (i in 0 until node.childCount) {
            val c = node.getChild(i) ?: continue
            if (c.isClickable) continue // 카드 안의 다른 버튼(⋮ '작업 메뉴' 등)은 이 카드의 이름이 아니다
            val t = c.text?.toString()?.trim().orEmpty().ifEmpty { c.contentDescription?.toString()?.trim().orEmpty() }
            if (t.isNotEmpty()) out += t
            collectLabels(c, depth + 1, out)
        }
    }

    // ── 클릭 기록 없이 바뀐 화면 ──

    /**
     * 0.4초마다 부른다 (lock 안). 같은 앱 안에서 화면이 바뀌었는데 3초 안에 기록한 누르기·앱 열기가 없으면
     * 앱이 클릭 신호를 안 보낸 누르기로 보고 묻는다. 화면이 저절로 바뀐 경우(광고, 로딩)는 사용자가 "안 누름"을 고른다
     */
    private fun watchUnrecorded(snap: ScreenSnapshot) {
        val pkg = snap.foregroundPackage
        val prev = prevSnap
        if (pkg == null || pkg != currentPkg) {
            prevSnap = null
            return
        }
        prevSnap = snap
        ScreenPrint.of(snap).hint().let { h ->
            if (visitedScreens.lastOrNull()?.sameScreen(h) != true) {
                visitedScreens.addLast(h)
                if (visitedScreens.size > 12) visitedScreens.removeFirst()
            }
        }
        if (snap.popup && tapsAtPopup < 0) tapsAtPopup = tapCount
        if (snap.popup && popupButtons(snap).isNotEmpty()) popupSnap = snap
        if (prev == null || prev.foregroundPackage != pkg || asking) return
        // 팝업이 닫힘: 안에서 누른 게 기록되지 않았으면 시간과 상관없이 묻는다 (⋮ 누르고 금방 항목을 누르는 경우)
        val popupClosed = prev.popup && !snap.popup
        val popupUnrecorded = popupClosed && tapsAtPopup == tapCount
        val shownPopup = popupSnap.takeIf { popupClosed }
        if (popupClosed) {
            tapsAtPopup = -1
            popupSnap = null
        }
        if (popupClosed && !popupUnrecorded) return
        // 앱을 켠 직후 닫힌 팝업(스플래시 등)은 누른 게 아니다
        if (popupUnrecorded && steps.lastOrNull() is Rec.Launch && System.currentTimeMillis() - lastRecordAt < QUIET_MS) return
        // 글자를 치고 나서는 짧게만 (완료·검색 키로 화면이 바뀜)
        val quiet = if (steps.lastOrNull() is Rec.Input) 300L else QUIET_MS
        if (!popupUnrecorded && System.currentTimeMillis() - lastRecordAt < quiet) return
        val before = ScreenPrint.of(prev)
        val after = ScreenPrint.of(snap)
        // 글자를 치던 칸의 입력이 끝남(포커스가 풀림): 완료 키나 자동완성 제안어를 누른 것.
        // Chrome 제안어는 클릭 신호가 없고 화면 구조(액티비티)도 그대로라 그냥 넘어갔다 (2026-12-24)
        val typing = (steps.lastOrNull() as? Rec.Input)?.takeIf { !it.enter }
        val inputEnded = typing != null && prev.elements.any { it.editable && it.focused } && snap.elements.none { it.editable && it.focused }
        // 구조(액티비티·제목·탭·팝업)가 바뀐 것만. 내용만 바뀐 것은 스크롤·로딩일 수 있다
        val changed = inputEnded || prev.popup != snap.popup || !before.hint().sameScreen(after.hint())
        if (!changed) {
            askContentChange(prev, snap)
            return
        }
        // 바로 앞 화면 말고 그 전에 본 화면으로 돌아왔거나 팝업이 닫혔으면 뒤로가기였을 수 있다
        val backLike = popupClosed || visitedScreens.toList().dropLast(1).any { it.sameScreen(after.hint()) }
        // 팝업이 닫혔으면 팝업에 있던 항목 전부(닫힌 뒤 화면에 같은 글자가 있어도: 재생목록의 '셔플' 버튼 등)
        // 입력이 끝났으면 제자리에서 사라진 버튼(제안어 목록). 고른 제안어 글자는 결과 화면에도 나오므로 글자로는 못 거른다
        val buttons = shownPopup?.let { popupButtons(it) }?.takeIf { it.isNotEmpty() }
            ?: if (inputEnded) goneButtons(prev, snap) else vanishedButtons(prev, snap)
        // 넘겨서 바뀌었을 수 있으면 그 방향을 맨 앞에. 글자를 넣은 뒤면 완료·검색 키
        val swiped = recentSwipe()
        val lastInput = steps.lastOrNull() as? Rec.Input
        val swipeFirst = SWIPE_CHOICES.entries.firstOrNull { it.value == swiped }?.key
        val items = listOfNotNull(swipeFirst) +
            (if (lastInput != null && !lastInput.enter) listOf(ENTER_CHOICE) else emptyList()) +
            (if (backLike) listOf(BACK_CHOICE) else emptyList()) + buttons +
            SWIPE_CHOICES.keys.filter { it != swipeFirst }
        SrLog.i(TAG, "누르기 기록 없이 ${if (inputEnded) "입력이 끝남" else "화면이 바뀜"}: ${before.name} → ${after.name}, 후보 $items")
        // 넘기기 항목만 있으면(누를 것도 뒤로도 아님) 넘긴 것을 봤을 때만 묻는다 (저절로 바뀌는 화면까지 묻지 않게)
        if (buttons.isEmpty() && !backLike && swiped == null && (lastInput == null || lastInput.enter)) return
        val at = steps.size
        // 팝업 안에서 누른 것이면 팝업이 출발 화면
        val screen = recScreen(shownPopup ?: prev)
        asking = true
        val q = if (inputEnded) "글자를 친 뒤 무엇을 눌렀나요?\n(완료·검색 키, 또는 아래 제안어)"
            else "방금 무엇을 눌렀나요?\n(이 앱은 누른 것을 알려 주지 않아요: ${before.name} → ${after.name})"
        service.overlay.ask(q, items, "아무것도 안 누름 (저절로 바뀜)") { picked ->
            synchronized(lock) {
                asking = false
                if (picked == null || !active) {
                    SrLog.i(TAG, "질문: 고르지 않음")
                    return@synchronized
                }
                if (picked == BACK_CHOICE) {
                    steps.add(at.coerceAtMost(steps.size), Rec.Back(screen))
                    tapCount++
                    lastRecordAt = System.currentTimeMillis()
                    SrLog.i(TAG, "기록(직접 고름): 뒤로 (화면 ${screen.name})")
                    return@synchronized
                }
                if (picked == ENTER_CHOICE) {
                    val i = steps.indexOfLast { it is Rec.Input }
                    (steps.getOrNull(i) as? Rec.Input)?.let { steps[i] = it.copy(enter = true) }
                    lastRecordAt = System.currentTimeMillis()
                    SrLog.i(TAG, "기록(직접 고름): 글자 넣기 뒤 완료 키")
                    return@synchronized
                }
                SWIPE_CHOICES[picked]?.let { dir ->
                    steps.add(at.coerceAtMost(steps.size), Rec.Swipe(dir, screen))
                    tapCount++
                    swipedSinceTap = false
                    scrolledSinceTap = false
                    lastRecordAt = System.currentTimeMillis()
                    SrLog.i(TAG, "기록(직접 고름): 넘기기 ${dir.key} (화면 ${screen.name})")
                    return@synchronized
                }
                val target = Selector(textAny = listOf(picked))
                steps.add(at.coerceAtMost(steps.size), Rec.Tap(target, false, ASKED_NOTE, "'$picked'", screen))
                tapCount++
                lastRecordAt = System.currentTimeMillis()
                SrLog.i(TAG, "기록(직접 고름): tap '$picked' 화면=${screen.name}")
            }
        }
    }

    /** 방금([SWIPE_RECENT_MS] 안) 사용자가 넘긴 방향 */
    private fun recentSwipe() = lastSwipeDir?.takeIf { System.currentTimeMillis() - lastSwipeAt < SWIPE_RECENT_MS }

    /**
     * 구조는 그대로인데 위쪽의 한 번만 나오는 글자(id 있음)가 바뀜: 클릭 신호를 안 보내는 글자 없는 아이콘을 누른 것일 수 있다
     * (HoYoLAB 게임 아이콘: 게임 이름 글자만 바뀐다). 글자 없는 같은 id 요소 묶음을 후보로 묻고, 고르면 차례로 누르기로 기록.
     * 넘긴 뒤인지는 보지 않는다: 게임을 바꾸면 목록이 조금 움직여 스크롤로 잡히고, 위쪽 글자는 넘겨서 잘 바뀌지 않는다
     */
    private fun askContentChange(prev: ScreenSnapshot, snap: ScreenSnapshot) {
        if (prev.popup || snap.popup) return
        val pv = ScreenView.of(prev)
        val nv = ScreenView.of(snap)
        val topLimit = service.resources.displayMetrics.heightPixels * 0.35
        val changed = RecordToV3.changedIds(pv, nv).firstOrNull { id -> nv.items.first { it.id == id }.top < topLimit } ?: return
        // 아이콘: 글자 없고, 안에 글자 있는 요소도 없는(카드가 아닌) 같은 id 요소 묶음. 위쪽부터 (글 목록의 배지보다 머리의 아이콘)
        val all = prev.meaningful()
        val labelled = all.filter { it.text.isNotBlank() || it.desc.isNotBlank() }
        val groups = all
            .filter { it.text.isBlank() && it.desc.isBlank() && it.resourceId.isNotEmpty() && Selector.isStableId(it.resourceId) }
            .filter { e -> labelled.none { o -> e.bounds.contains(o.bounds) } }
            .groupBy { it.resourceId }.filterValues { it.size > 1 }
            .entries.sortedBy { (_, els) -> els.minOf { it.bounds.top } }
        if (groups.isEmpty()) return
        val old = RecordToV3.onceText(pv, changed)
        val new = RecordToV3.onceText(nv, changed)
        val choices = groups.take(3).associate { (id, els) -> "글자 없는 '${id.substringAfter(":id/")}' ${els.size}개 중 하나" to (id to els.size) }
        // 넘겨서 내용이 바뀌었을 수도 (같은 화면 안이라 전이는 안 만들고 다음 누르기를 넘겨서 찾게)
        val swipeChoice = "옆으로 넘김 (같은 화면에서)".takeIf { recentSwipe() != null }
        SrLog.i(TAG, "누르기 기록 없이 내용이 바뀜: '$old' → '$new' (${changed.substringAfter(":id/")}), 후보 ${choices.keys}")
        val at = steps.size
        val screen = recScreen(prev)
        asking = true
        service.overlay.ask("방금 무엇을 눌렀나요?\n(이 앱은 누른 것을 알려 주지 않아요: '${old?.take(30)}' → '${new?.take(30)}')", listOfNotNull(swipeChoice) + choices.keys, "아무것도 안 누름 (저절로 바뀜)") { picked ->
            synchronized(lock) {
                asking = false
                if (picked != null && picked == swipeChoice) {
                    swipedSinceTap = true
                    SrLog.i(TAG, "질문: 옆으로 넘김 (다음 누르기를 넘겨서 찾게)")
                    return@synchronized
                }
                val (id, n) = picked?.let(choices::get) ?: run {
                    SrLog.i(TAG, "질문: 고르지 않음")
                    return@synchronized
                }
                if (!active) return@synchronized
                val target = Selector(resourceId = id)
                steps.add(at.coerceAtMost(steps.size), Rec.Tap(target, false, tryEachNote(target, n), "'$picked'", screen, tryEach = true))
                tapCount++
                lastRecordAt = System.currentTimeMillis()
                SrLog.i(TAG, "기록(직접 고름): 차례로 누르기 ${target.toJson()} 화면=${screen.name}")
            }
        }
    }

    /**
     * 바뀌기 전 화면(활성 창)에 있다가 사라진, 이름 있는 버튼들. 팝업 메뉴면 메뉴 항목들, 화면 이동이면 ← 같은 버튼.
     * 위쪽부터, 8개까지
     */
    private fun vanishedButtons(before: ScreenSnapshot, after: ScreenSnapshot): List<String> {
        val now = after.elements.flatMap { listOf(it.text.trim(), it.desc.trim()) }.toSet()
        return activeButtons(before, now)
    }

    /** 바뀌기 전 화면의 이름 있는 버튼 중 같은 자리에 같은 이름으로 남지 않은 것 (입력칸 빼고). 자동완성 제안어 */
    private fun goneButtons(before: ScreenSnapshot, after: ScreenSnapshot): List<String> {
        val stay = after.elements.map { it.text.trim().ifEmpty { it.desc.trim() } to it.bounds }.toSet()
        return activeButtons(before, emptySet()) { e, name -> !e.editable && (name to e.bounds) !in stay }
    }

    /** 팝업(활성 창)의 이름 있는 버튼들, 위쪽부터 8개까지 */
    private fun popupButtons(snap: ScreenSnapshot): List<String> = activeButtons(snap, emptySet())

    private fun activeButtons(before: ScreenSnapshot, exclude: Set<String>, keep: (UiElement, String) -> Boolean = { _, _ -> true }): List<String> {
        val win = before.elements.firstOrNull()?.node?.windowId ?: return emptyList()
        val els = before.elements.filter { it.node.windowId == win }
        return els.filter { it.clickable }.mapNotNull { e ->
            val name = e.text.trim().ifEmpty { e.desc.trim() }.ifEmpty {
                els.firstOrNull { o -> o !== e && e.bounds.contains(o.bounds) && (o.text.isNotBlank() || o.desc.isNotBlank()) }
                    ?.let { o -> o.text.trim().ifEmpty { o.desc.trim() } }.orEmpty()
            }
            name.takeIf { it.isNotEmpty() && it !in exclude && keep(e, it) }?.let { e.bounds.top to it }
        }.sortedBy { it.first }.map { it.second }.distinct().take(8)
    }

    /** 녹화 결과 → v3 레시피. 누르기가 없으면 null */
    private fun buildJson(): Pair<io.nyangmeong.smartroutine.recipe.Machine, String>? {
        val taps = steps.count { it is Rec.Tap }
        if (steps.none { it !is Rec.Launch }) return null
        // 마지막에 연 앱만 남기고, 누르기 없이 지나간 앱(런처에서 잠깐 거친 앱 등)은 뺀다
        val cleaned = steps.filterIndexed { i, s -> s !is Rec.Launch || steps.getOrNull(i + 1).let { it != null && it !is Rec.Launch } }
        val now = Date()
        val id = "rec_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(now)
        val firstPkg = (cleaned.firstOrNull { it is Rec.Launch } as? Rec.Launch)?.pkg
        val appName = firstPkg?.let { appLabel(it) } ?: "앱"
        var first = true
        val recSteps = cleaned.map { s ->
            val st = when (s) {
                is Rec.Launch -> RecordToV3.Step(RecordToV3.Act.Launch(s.pkg, fresh = first), null)
                is Rec.Tap -> RecordToV3.Step(RecordToV3.Act.Tap(s.target, s.scroll, s.note, s.tryEach, s.swipe, s.long), s.before)
                is Rec.Back -> RecordToV3.Step(RecordToV3.Act.Back, s.before)
                is Rec.Swipe -> RecordToV3.Step(RecordToV3.Act.Scroll(s.dir, null), s.before)
                is Rec.Input -> RecordToV3.Step(RecordToV3.Act.Input(s.text, s.into, s.enter), s.before)
            }
            first = false
            st
        }
        // 직접 고른 누르기로 끝났으면 언제 눌렀는지 정확히 모르므로 확인 글자를 고르지 않는다 (메뉴 항목이 잡힌 적 있음)
        // 직접 고른 누르기나 차례로 누르기(게임 바꾸기)로 끝나면 새로 나타난 글자는 바뀐 내용(글 목록)이지 완료 표시가 아니다
        val endsWithAsked = (cleaned.lastOrNull() as? Rec.Tap)?.let { it.note == ASKED_NOTE || it.tryEach } == true
        val verify = if (endsWithAsked) null else verifyCandidate()
        val end = lastSnapshot?.takeIf { it.foregroundPackage == currentPkg }?.let(::recScreen)
        val goal = "녹화로 만든 레시피: $appName 에서 " +
            cleaned.filter { it !is Rec.Launch }.joinToString(" → ") {
                when (it) {
                    is Rec.Tap -> it.desc + if (it.long) " 길게" else ""
                    is Rec.Swipe -> "넘기기"
                    is Rec.Input -> "글자 넣기"
                    else -> "뒤로"
                }
            } + " 순서로 누른다"
        val r = RecordToV3.build(id, "녹화 ${SimpleDateFormat("MM-dd HH:mm", Locale.KOREA).format(now)} ($appName)", goal, recSteps, end, verify)
        r.notes.forEach { SrLog.i(TAG, "녹화 → v3: $it") }
        val m = r.machine
        val summary = "상태 ${m.allStates.size}개 · 전이 ${m.transitions.size}개 (누르기 $taps" +
            (if (verify != null) ", 확인: '${verify.take(20)}'" else ", 확인 글자 없음: 끝은 추정") + ")"
        return m to summary
    }

    /** 마지막으로 누른 뒤 [VERIFY_WINDOW_MS] 안에 처음 나타난 글자 중 가장 먼저, 같으면 더 긴 것 */
    private fun verifyCandidate(): String? {
        if (lastTapAt == 0L) return null
        return firstSeen.entries
            .filter { it.value > lastTapAt && it.value <= lastTapAt + VERIFY_WINDOW_MS && it.key.length >= 4 }
            .sortedWith(compareBy<Map.Entry<String, Long>> { it.value }.thenByDescending { it.key.length })
            .firstOrNull()?.key
    }

    private fun appLabel(pkg: String) = runCatching {
        service.packageManager.getApplicationLabel(service.packageManager.getApplicationInfo(pkg, 0)).toString()
    }.getOrNull()

    /**
     * 우리 앱, 시스템 UI, 기본 런처(홈)는 기록하지 않는다.
     * 홈 후보 전체가 아니라 "기본 홈" 하나만 뺀다: 삼성 설정 앱도 홈 후보(FallbackHome)로 등록돼 있어 다 빼면 설정 앱을 녹화할 수 없다.
     */
    private fun buildIgnoredPackages(): Set<String> {
        val home = service.packageManager
            .resolveActivity(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME), PackageManager.MATCH_DEFAULT_ONLY)
            ?.activityInfo?.packageName
            ?.takeIf { it != "android" } // 기본 홈이 안 정해져 있으면 "선택 창"(android)이 나온다
        return setOfNotNull(service.packageName, "com.android.systemui", home)
    }
}
