package io.nyangmeong.smartroutine.recorder

import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Rect
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import io.nyangmeong.smartroutine.SrLog
import io.nyangmeong.smartroutine.entry.ShortcutPublisher
import io.nyangmeong.smartroutine.recipe.RecipeParser
import io.nyangmeong.smartroutine.recipe.RecipeRepository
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
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 녹화 모드: 사용자가 직접 한 번 하면 그대로 레시피(JSON)를 만든다.
 *
 * - 앱이 앞으로 오면 → launch 단계
 * - 무언가를 누르면(TYPE_VIEW_CLICKED) → 누른 요소의 글자/설명/id로 tap 단계. 누르기 전에 스크롤했으면 scroll=true
 * - 마지막으로 누른 뒤 새로 나타난 글자(잠깐 뜨는 완료 팝업 등) → 맨 끝 verify(recentMs) 후보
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
    }

    private sealed class Rec {
        data class Launch(val pkg: String) : Rec()
        data class Tap(val target: JSONObject, val scroll: Boolean, val note: String?, val desc: String, val screen: JSONObject?) : Rec()
    }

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
                    if (snap.foregroundPackage !in ignoredPackages) lastSnapshot = snap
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
        val id = json.getString("id")
        return try {
            RecipeParser.parse(json.toString(), "녹화 $id") // 저장 전에 형식 검증
            val dir = RecipeRepository.userRecipeDir(service) ?: error("외부 저장소를 쓸 수 없음")
            if (!dir.exists()) dir.mkdirs()
            val f = File(dir, "$id.json")
            f.writeText(json.toString(2))
            SrLog.i(TAG, "녹화 저장: ${f.absolutePath}\n${json.toString(2)}")
            ShortcutPublisher.publish(service, RecipeRepository.loadAll(service).recipes)
            Notifier.info(service, "녹화 저장: ${json.getString("name")}", "$summary\n${f.absolutePath}")
            f
        } catch (e: Exception) {
            SrLog.e(TAG, "녹화 저장 실패", e)
            Notifier.info(service, "녹화 저장 실패", e.message ?: e.javaClass.simpleName)
            null
        }
    }

    private fun stopInternal() {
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
        steps += Rec.Launch(pkg)
        scrolledSinceTap = false
        SrLog.i(TAG, "기록: launch $pkg")
    }

    private fun onClicked(pkg: String, event: AccessibilityEvent) {
        if (pkg != currentPkg) onAppShown(pkg)
        val node = event.source
        val (selector, note, desc) = selectorFor(node, event)
        val target = selector.toJson()
        synchronized(lock) {
            // 같은 화면에서 누른 요소가 여러 개 매치되면 몇 번째인지 적는다 (누르기 직전 화면 기준)
            val snap = lastSnapshot
            if (node != null && snap != null && selector.className == null) {
                val r = Rect().also { node.getBoundsInScreen(it) }
                val matches = snap.findAll(selector)
                val idx = matches.indexOfFirst { r.contains(it.bounds.centerX(), it.bounds.centerY()) }
                if (idx > 0) target.put("index", idx)
            }
            // 누르기 직전 화면 (0.4초마다 읽어 둔 것). 누른 뒤 화면은 이미 바뀌었을 수 있다(탭 선택 등)
            val screen = snap?.takeIf { it.foregroundPackage == pkg }?.let { ScreenPrint.of(it).hint() }
            steps += Rec.Tap(target, scrolledSinceTap, note, desc, screen?.toJson())
            SrLog.i(TAG, "기록: tap $target scroll=$scrolledSinceTap ${note ?: ""} ($desc) 화면=${screen?.name}")
            scrolledSinceTap = false
            lastTapAt = System.currentTimeMillis()
        }
    }

    /** 누른 요소를 다시 찾을 조건. 글자 > 설명 > 자식의 글자 > 안정적인 id > 클래스(최후, AI 복구 필요) 순 */
    private fun selectorFor(node: AccessibilityNodeInfo?, event: AccessibilityEvent): Triple<Selector, String?, String> {
        val own = node?.let { it.text?.toString()?.trim().orEmpty().ifEmpty { it.contentDescription?.toString()?.trim().orEmpty() } }.orEmpty()
        val label = own.ifEmpty { node?.let { firstLabel(it, 0) }.orEmpty() }
            .ifEmpty { event.text?.joinToString(" ")?.trim().orEmpty() }
            .ifEmpty { event.contentDescription?.toString()?.trim().orEmpty() }
        val cls = node?.className?.toString()?.substringAfterLast('.') ?: event.className?.toString()?.substringAfterLast('.').orEmpty()
        if (label.isNotEmpty()) {
            val sel = if (label.length <= LABEL_MAX) Selector(textAny = listOf(label)) else Selector(textContains = listOf(label.take(20)))
            // 웹 이미지의 대체 글자가 파일 이름(Main_04, btn_attend.png)인 경우: 지금은 찾히지만 페이지가 바뀌면 달라지기 쉽다
            val note = if (FILE_LIKE.matches(label)) "파일 이름 같은 글자('$label'). 페이지가 바뀌면 달라질 수 있음 → 못 찾으면 AI 복구" else null
            return Triple(sel, note, "'$label'")
        }
        val id = node?.viewIdResourceName.orEmpty()
        if (id.isNotEmpty() && Selector.isStableId(id)) return Triple(Selector(resourceId = id), null, "id=$id")
        return Triple(Selector(className = cls.ifEmpty { "View" }), "글자/id 없는 요소 ($cls). 다시 찾기 어려움 → AI 복구 필요", cls)
    }

    private fun firstLabel(node: AccessibilityNodeInfo, depth: Int): String? {
        if (depth > 4) return null
        for (i in 0 until node.childCount) {
            val c = node.getChild(i) ?: continue
            val t = c.text?.toString()?.trim().orEmpty().ifEmpty { c.contentDescription?.toString()?.trim().orEmpty() }
            if (t.isNotEmpty()) return t
            firstLabel(c, depth + 1)?.let { return it }
        }
        return null
    }

    /** 녹화 결과 → 레시피 JSON. 단계가 없으면 null */
    private fun buildJson(): Pair<JSONObject, String>? {
        val taps = steps.count { it is Rec.Tap }
        if (taps == 0) return null
        // 마지막에 연 앱만 남기고, 누르기 없이 지나간 앱(런처에서 잠깐 거친 앱 등)은 뺀다
        val cleaned = steps.filterIndexed { i, s -> s !is Rec.Launch || steps.getOrNull(i + 1) is Rec.Tap }
        val now = Date()
        val id = "rec_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(now)
        val firstPkg = (cleaned.firstOrNull { it is Rec.Launch } as? Rec.Launch)?.pkg
        val appName = firstPkg?.let { appLabel(it) } ?: "앱"
        val arr = JSONArray()
        var first = true
        for (s in cleaned) {
            when (s) {
                is Rec.Launch -> arr.put(JSONObject().apply {
                    put("action", "launch")
                    put("package", s.pkg)
                    put("timeoutMs", 15000)
                    if (!first) put("fresh", false)
                })
                is Rec.Tap -> arr.put(JSONObject().apply {
                    put("action", "tap")
                    put("target", s.target)
                    if (s.scroll) put("scroll", true)
                    put("timeoutMs", 15000)
                    put("settleMs", 1500)
                    s.note?.let { put("_note", it) }
                    s.screen?.let { put("screen", it) }
                })
            }
            first = false
        }
        val verify = verifyCandidate()
        if (verify != null) {
            arr.put(JSONObject().apply {
                put("action", "verify")
                put("target", JSONObject().put("textContains", verify.take(20)))
                put("timeoutMs", 6000)
                put("recentMs", 20000)
                put("_note", "녹화 때 마지막으로 누른 뒤 나타난 글자: $verify")
            })
        }
        val json = JSONObject().apply {
            put("id", id)
            put("name", "녹화 ${SimpleDateFormat("MM-dd HH:mm", Locale.KOREA).format(now)} ($appName)")
            put("goal", "녹화로 만든 레시피: $appName 에서 " +
                cleaned.filterIsInstance<Rec.Tap>().joinToString(" → ") { it.desc } + " 순서로 누른다")
            put("steps", arr)
        }
        val summary = "${arr.length()}단계 (누르기 $taps" + (if (verify != null) ", 확인: '${verify.take(20)}'" else ", 확인 단계 없음") + ")"
        return json to summary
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
