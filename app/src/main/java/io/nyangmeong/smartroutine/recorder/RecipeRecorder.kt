package io.nyangmeong.smartroutine.recorder

import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Rect
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import io.nyangmeong.smartroutine.SrLog
import io.nyangmeong.smartroutine.entry.ShortcutPublisher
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
 * 한 번 녹화로는 알 수 없는 것(가끔만 나오는 동의 화면, 업데이트 안내)은 ifSeen으로 손으로 넣거나 AI 복구로 보완한다.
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
    }

    private sealed class Rec {
        data class Launch(val pkg: String) : Rec()
        data class Tap(
            val target: Selector, val scroll: Boolean, val note: String?, val desc: String, val before: RecordToV3.Screen?,
            /** 글자 없는 같은 id 요소 중 하나: 실행 때 도착할 때까지 차례로 */
            val tryEach: Boolean = false,
        ) : Rec()
        /** 휴대폰 뒤로가기 (카드에서 고름) */
        data class Back(val before: RecordToV3.Screen?) : Rec()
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
                if (big && moved) synchronized(lock) {
                    if (pkg == currentPkg && !scrolledSinceTap) SrLog.d(TAG, "사용자 스크롤 감지 (dy=$dy, ${event.className})")
                    if (pkg == currentPkg) scrolledSinceTap = true
                }
            }
            AccessibilityEvent.TYPE_VIEW_CLICKED -> onClicked(pkg, event)
        }
    }

    private fun onAppShown(pkg: String) = synchronized(lock) {
        if (pkg == currentPkg) return@synchronized
        currentPkg = pkg
        lastRecordAt = System.currentTimeMillis()
        steps += Rec.Launch(pkg)
        scrolledSinceTap = false
        SrLog.i(TAG, "기록: launch $pkg")
    }

    private fun onClicked(pkg: String, event: AccessibilityEvent) {
        if (pkg != currentPkg) onAppShown(pkg)
        val node = event.source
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
                }
            }
            // 누르기 직전 화면 (0.4초마다 읽어 둔 것). 누른 뒤 화면은 이미 바뀌었을 수 있다(탭 선택 등)
            val screen = snap?.takeIf { it.foregroundPackage == pkg }?.let(::recScreen)
            steps += Rec.Tap(target, scrolledSinceTap, note, desc, screen, tryEach)
            SrLog.i(TAG, "기록: tap ${target.toJson()} scroll=$scrolledSinceTap tryEach=$tryEach ${note ?: ""} ($desc) 화면=${screen?.name}")
            scrolledSinceTap = false
            lastTapAt = System.currentTimeMillis()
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
        if (!popupUnrecorded && System.currentTimeMillis() - lastRecordAt < QUIET_MS) return
        val before = ScreenPrint.of(prev)
        val after = ScreenPrint.of(snap)
        // 구조(액티비티·제목·탭·팝업)가 바뀐 것만. 내용만 바뀐 것은 스크롤·로딩일 수 있다
        val changed = prev.popup != snap.popup || !before.hint().sameScreen(after.hint())
        if (!changed) {
            askContentChange(prev, snap)
            return
        }
        // 바로 앞 화면 말고 그 전에 본 화면으로 돌아왔거나 팝업이 닫혔으면 뒤로가기였을 수 있다
        val backLike = popupClosed || visitedScreens.toList().dropLast(1).any { it.sameScreen(after.hint()) }
        // 팝업이 닫혔으면 팝업에 있던 항목 전부(닫힌 뒤 화면에 같은 글자가 있어도: 재생목록의 '셔플' 버튼 등)
        val buttons = shownPopup?.let { popupButtons(it) }?.takeIf { it.isNotEmpty() } ?: vanishedButtons(prev, snap)
        val items = (if (backLike) listOf(BACK_CHOICE) else emptyList()) + buttons
        SrLog.i(TAG, "누르기 기록 없이 화면이 바뀜: ${before.name} → ${after.name}, 후보 $items")
        if (items.isEmpty()) return
        val at = steps.size
        // 팝업 안에서 누른 것이면 팝업이 출발 화면
        val screen = recScreen(shownPopup ?: prev)
        asking = true
        val q = "방금 무엇을 눌렀나요?\n(이 앱은 누른 것을 알려 주지 않아요: ${before.name} → ${after.name})"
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
                val target = Selector(textAny = listOf(picked))
                steps.add(at.coerceAtMost(steps.size), Rec.Tap(target, false, ASKED_NOTE, "'$picked'", screen))
                tapCount++
                lastRecordAt = System.currentTimeMillis()
                SrLog.i(TAG, "기록(직접 고름): tap '$picked' 화면=${screen.name}")
            }
        }
    }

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
        SrLog.i(TAG, "누르기 기록 없이 내용이 바뀜: '$old' → '$new' (${changed.substringAfter(":id/")}), 후보 ${choices.keys}")
        val at = steps.size
        val screen = recScreen(prev)
        asking = true
        service.overlay.ask("방금 무엇을 눌렀나요?\n(이 앱은 누른 것을 알려 주지 않아요: '$old' → '$new')", choices.keys.toList(), "아무것도 안 누름 (저절로 바뀜)") { picked ->
            synchronized(lock) {
                asking = false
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

    /** 팝업(활성 창)의 이름 있는 버튼들, 위쪽부터 8개까지 */
    private fun popupButtons(snap: ScreenSnapshot): List<String> = activeButtons(snap, emptySet())

    private fun activeButtons(before: ScreenSnapshot, exclude: Set<String>): List<String> {
        val win = before.elements.firstOrNull()?.node?.windowId ?: return emptyList()
        val els = before.elements.filter { it.node.windowId == win }
        return els.filter { it.clickable }.mapNotNull { e ->
            val name = e.text.trim().ifEmpty { e.desc.trim() }.ifEmpty {
                els.firstOrNull { o -> o !== e && e.bounds.contains(o.bounds) && (o.text.isNotBlank() || o.desc.isNotBlank()) }
                    ?.let { o -> o.text.trim().ifEmpty { o.desc.trim() } }.orEmpty()
            }
            name.takeIf { it.isNotEmpty() && it !in exclude }?.let { e.bounds.top to it }
        }.sortedBy { it.first }.map { it.second }.distinct().take(8)
    }

    /** 녹화 결과 → v3 레시피. 누르기가 없으면 null */
    private fun buildJson(): Pair<io.nyangmeong.smartroutine.recipe.Machine, String>? {
        val taps = steps.count { it is Rec.Tap }
        if (taps == 0) return null
        // 마지막에 연 앱만 남기고, 누르기 없이 지나간 앱(런처에서 잠깐 거친 앱 등)은 뺀다
        val cleaned = steps.filterIndexed { i, s -> s !is Rec.Launch || steps.getOrNull(i + 1).let { it is Rec.Tap || it is Rec.Back } }
        val now = Date()
        val id = "rec_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(now)
        val firstPkg = (cleaned.firstOrNull { it is Rec.Launch } as? Rec.Launch)?.pkg
        val appName = firstPkg?.let { appLabel(it) } ?: "앱"
        var first = true
        val recSteps = cleaned.map { s ->
            val st = when (s) {
                is Rec.Launch -> RecordToV3.Step(RecordToV3.Act.Launch(s.pkg, fresh = first), null)
                is Rec.Tap -> RecordToV3.Step(RecordToV3.Act.Tap(s.target, s.scroll, s.note, s.tryEach), s.before)
                is Rec.Back -> RecordToV3.Step(RecordToV3.Act.Back, s.before)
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
            cleaned.filter { it !is Rec.Launch }.joinToString(" → ") { if (it is Rec.Tap) it.desc else "뒤로" } + " 순서로 누른다"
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
