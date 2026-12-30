package io.nyangmeong.smartroutine.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Path
import android.provider.Settings
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import io.nyangmeong.smartroutine.SrLog
import io.nyangmeong.smartroutine.screen.UiElement
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.suspendCancellableCoroutine
import java.util.concurrent.Executor
import kotlin.coroutines.resume

/**
 * 화면 읽기와 조작(탭/스크롤/뒤로가기/스크린샷/앱 실행)을 담당하는 접근성 서비스.
 *
 * 레시피 실행도 이 서비스의 [scope]에서 돈다. 접근성 서비스는 시스템이 바인딩해서 살려두기 때문에
 * 별도 포그라운드 서비스 없이도 백그라운드에서 끝까지 실행되고,
 * 백그라운드에서 다른 앱(갤럭시 스토어)을 실행하는 것도 허용된다.
 */
class RoutineAccessibilityService : AccessibilityService() {

    companion object {
        private const val TAG = "A11y"

        /** 현재 연결된 서비스. 꺼져 있으면 null. 같은 프로세스 안에서만 쓰므로 정적 참조로 충분하다. */
        @Volatile
        var instance: RoutineAccessibilityService? = null
            private set

        /** 설정 > 접근성에서 이 서비스가 켜져 있는지 (서비스 연결 전에도 확인 가능) */
        fun isEnabledInSettings(context: Context): Boolean {
            val enabled = Settings.Secure.getString(
                context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            ).orEmpty()
            val me = "${context.packageName}/${RoutineAccessibilityService::class.java.name}"
            return enabled.split(':').any { it.equals(me, ignoreCase = true) }
        }
    }

    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /** 실행 중 화면 오른쪽 아래 팝업 (경과 시간 · 정지 · 닫기) */
    val overlay by lazy { RunOverlay(this) }

    /** 녹화 모드 (사용자가 누른 것을 레시피로 기록) */
    val recorder by lazy { io.nyangmeong.smartroutine.recorder.RecipeRecorder(this) }

    /**
     * 시스템이 실제로 허용한 권한. 설정 XML에 선언해도 0으로 나오는 환경이 있었다
     * (이 PC의 에뮬레이터 — MyApplication2/KNOWN_ISSUES.md 참고). 그 경우 화면을 못 읽으니 미리 알린다.
     */
    val capabilities: Int get() = serviceInfo?.capabilities ?: 0
    val canReadScreen: Boolean
        get() = capabilities and android.accessibilityservice.AccessibilityServiceInfo.CAPABILITY_CAN_RETRIEVE_WINDOW_CONTENT != 0

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        SrLog.i(TAG, "onServiceConnected: 접근성 서비스 연결됨, capabilities=$capabilities, canReadScreen=$canReadScreen")
        if (!canReadScreen) {
            SrLog.e(TAG, "화면 읽기 권한이 시스템에서 허용되지 않음 (capabilities=$capabilities). 레시피를 실행할 수 없음")
            logInstalledServiceInfos()
        }
    }

    /**
     * 진단용: capabilities=0일 때 원인을 바로 보이게 한다.
     * 실제 원인이었던 것: 매니페스트 meta-data 이름이 SERVICE_META_DATA("android.accessibilityservice")가 아니면
     * 시스템이 설정 XML을 못 찾아 모든 값이 0이 된다 (2026-12-22, QA.md C 참고).
     */
    private fun logInstalledServiceInfos() {
        try {
            val si = packageManager.getServiceInfo(
                android.content.ComponentName(this, RoutineAccessibilityService::class.java),
                android.content.pm.PackageManager.GET_META_DATA
            )
            val keys = si.metaData?.keySet().orEmpty()
            SrLog.e(TAG, "meta-data 키=$keys, 필요한 키=$SERVICE_META_DATA 있음=${SERVICE_META_DATA in keys}")
        } catch (e: Exception) {
            SrLog.e(TAG, "진단 로그 실패: $e")
        }
    }

    /** 이벤트로 들어온 글자 한 건. 토스트나 금방 사라지는 팝업처럼 화면 트리로는 놓치는 메시지를 잡는다. */
    data class EventText(val at: Long, val type: Int, val pkg: String, val text: String)

    private val recentEvents = ArrayDeque<EventText>()

    /** [since] 이후에 받은 이벤트 글자들 (최근 30초, 최대 200건 보관) */
    fun eventTextsSince(since: Long): List<EventText> = synchronized(recentEvents) { recentEvents.filter { it.at >= since } }

    /** 앱별 마지막 액티비티 클래스. 창 전환 이벤트의 className 중 실제 액티비티인 것만 (다이얼로그·레이아웃 제외) */
    private val lastActivity = java.util.concurrent.ConcurrentHashMap<String, String>()
    private val isActivityCache = java.util.concurrent.ConcurrentHashMap<String, Boolean>()

    fun activityOf(pkg: String): String? = lastActivity[pkg]

    private fun trackActivity(event: AccessibilityEvent) {
        val pkg = event.packageName?.toString() ?: return
        val cls = event.className?.toString() ?: return
        val isActivity = isActivityCache.getOrPut("$pkg/$cls") {
            runCatching { packageManager.getActivityInfo(android.content.ComponentName(pkg, cls), 0); true }.getOrDefault(false)
        }
        if (isActivity && lastActivity.put(pkg, cls) != cls) SrLog.d(TAG, "activity $pkg/${cls.substringAfterLast('.')}")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        event ?: return
        if (recorder.active) recorder.onEvent(event)
        val type = event.eventType
        if (type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) trackActivity(event)
        if (type != AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED &&
            type != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
            @Suppress("DEPRECATION") (type != AccessibilityEvent.TYPE_ANNOUNCEMENT) &&
            type != AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
        ) return
        val text = buildList {
            event.text.forEach { t -> t?.toString()?.takeIf { it.isNotBlank() }?.let(::add) }
            event.contentDescription?.toString()?.takeIf { it.isNotBlank() }?.let(::add)
        }.joinToString(" ").trim()
        if (text.isEmpty()) return
        val now = System.currentTimeMillis()
        val e = EventText(now, type, event.packageName?.toString().orEmpty(), text)
        synchronized(recentEvents) {
            recentEvents.addLast(e)
            while (recentEvents.size > 200 || (recentEvents.isNotEmpty() && now - recentEvents.first().at > 30_000)) {
                recentEvents.removeFirst()
            }
        }
        if (type != AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) {
            SrLog.d(TAG, "event ${AccessibilityEvent.eventTypeToString(type)} ${e.pkg}: ${text.take(120)}")
        }
    }

    override fun onInterrupt() {
        SrLog.w(TAG, "onInterrupt: 시스템이 서비스 피드백을 중단시킴")
    }

    override fun onUnbind(intent: Intent?): Boolean {
        SrLog.i(TAG, "onUnbind: 접근성 서비스 해제됨")
        instance = null
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        SrLog.i(TAG, "onDestroy")
        instance = null
        if (recorder.active) recorder.cancel()
        overlay.hide()
        scope.cancel()
        super.onDestroy()
    }

    // ---------------------------------------------------------------- 조작

    /**
     * 요소를 누른다.
     * 1순위: 요소 또는 가장 가까운 "누를 수 있는" 부모에 ACTION_CLICK (좌표 무관, 가장 정확)
     * 2순위: 요소 영역 가운데를 제스처로 탭 (ACTION_CLICK을 무시하는 WebView/커스텀 뷰 대비)
     */
    suspend fun tap(element: UiElement): Boolean {
        var n: AccessibilityNodeInfo? = element.node
        var depth = 0
        while (n != null && !n.isClickable && depth < 6) {
            n = n.parent
            depth++
        }
        if (n != null && n.isClickable) {
            val ok = n.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            SrLog.d(TAG, "tap: ACTION_CLICK on ${if (depth == 0) "self" else "parent+$depth"} → $ok (${element.toLine()})")
            if (ok) return true
        } else {
            SrLog.d(TAG, "tap: 누를 수 있는 부모 없음 → 좌표 탭으로 대체 (${element.toLine()})")
        }
        val b = element.bounds
        if (b.isEmpty) {
            SrLog.w(TAG, "tap: 요소 영역이 비어 있어 좌표 탭 불가 (${element.toLine()})")
            return false
        }
        return tapAt(b.exactCenterX(), b.exactCenterY())
    }

    /** 만든 제스처를 그대로 넣는다 (녹화 재생). 끝까지 들어갔으면 true */
    suspend fun gesture(g: GestureDescription): Boolean = dispatchGestureAwait(g)

    suspend fun tapAt(x: Float, y: Float): Boolean {
        val path = Path().apply { moveTo(x, y) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0L, 80L))
            .build()
        val ok = dispatchGestureAwait(gesture)
        SrLog.d(TAG, "tapAt($x, $y) → $ok")
        return ok
    }

    /**
     * 스크롤. 스크롤 가능한 요소가 있으면 ACTION_SCROLL_*, 없거나 실패하면 화면 가운데 스와이프.
     */
    suspend fun scroll(scrollable: UiElement?, forward: Boolean): Boolean {
        if (scrollable != null) {
            val action = if (forward) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
            val ok = scrollable.node.performAction(action)
            SrLog.d(TAG, "scroll(forward=$forward): ACTION_SCROLL on ${scrollable.toLine()} → $ok")
            if (ok) return true
        }
        val dm = resources.displayMetrics
        val x = dm.widthPixels / 2f
        val (fromY, toY) = if (forward) dm.heightPixels * 0.70f to dm.heightPixels * 0.30f
        else dm.heightPixels * 0.30f to dm.heightPixels * 0.70f
        val path = Path().apply { moveTo(x, fromY); lineTo(x, toY) }
        val ok = dispatchGestureAwait(
            GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(path, 0L, 350L)).build()
        )
        SrLog.d(TAG, "scroll(forward=$forward): 스와이프 제스처 → $ok")
        return ok
    }

    /**
     * 가로 목록을 옆으로 넘김. [next]면 다음 항목 쪽(손가락은 오른쪽에서 왼쪽으로).
     * 접근성 넘기기 동작이 안 되면 그 목록 안에서 가로 스와이프 (가장자리는 피함: 제스처 내비게이션의 뒤로)
     */
    suspend fun swipeSideways(list: UiElement, next: Boolean): Boolean {
        val action = if (next) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
        if (list.node.performAction(action)) {
            SrLog.d(TAG, "swipeSideways(next=$next): ACTION_SCROLL on ${list.toLine()} → true")
            return true
        }
        val b = list.bounds
        val y = b.exactCenterY()
        val right = b.left + b.width() * 0.8f
        val left = b.left + b.width() * 0.2f
        val (fromX, toX) = if (next) right to left else left to right
        val path = Path().apply { moveTo(fromX, y); lineTo(toX, y) }
        val ok = dispatchGestureAwait(GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(path, 0L, 300L)).build())
        SrLog.d(TAG, "swipeSideways(next=$next): 스와이프 제스처 on ${list.toLine()} → $ok")
        return ok
    }

    /**
     * 입력칸에 글자를 바로 넣는다(ACTION_SET_TEXT, 키보드로 치지 않음). 입력칸이 아니면 안쪽 입력칸을 찾는다.
     * [enter]면 넣은 뒤 키보드의 완료·검색 키(ACTION_IME_ENTER)
     */
    fun setText(element: UiElement, text: String, enter: Boolean): Boolean {
        val node = findEditable(element.node, 0) ?: element.node
        node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        val args = android.os.Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text) }
        val ok = node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        SrLog.d(TAG, "setText(${text.length}자, editable=${node.isEditable}) → $ok (${element.toLine()})")
        if (!ok) return false
        if (enter) {
            val e = node.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
            SrLog.d(TAG, "setText: 키보드 완료 키 → $e")
            if (!e) return false
        }
        return true
    }

    private fun findEditable(n: AccessibilityNodeInfo, depth: Int): AccessibilityNodeInfo? {
        if (n.isEditable) return n
        if (depth > 3) return null
        for (i in 0 until n.childCount) n.getChild(i)?.let { c -> findEditable(c, depth + 1)?.let { return it } }
        return null
    }

    /** 길게 누르기: 요소나 가까운 부모의 ACTION_LONG_CLICK, 안 되면 그 자리를 0.8초 누름 */
    /** 자리를 0.8초 누른다 (그림으로 찾은 자리 등) */
    suspend fun longPressAt(x: Float, y: Float): Boolean {
        val path = Path().apply { moveTo(x, y) }
        val ok = dispatchGestureAwait(GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(path, 0L, 800L)).build())
        SrLog.d(TAG, "longPressAt($x, $y) → $ok")
        return ok
    }

    suspend fun longPress(element: UiElement): Boolean {
        var n: AccessibilityNodeInfo? = element.node
        var depth = 0
        while (n != null && !n.isLongClickable && depth < 6) {
            n = n.parent
            depth++
        }
        if (n != null && n.isLongClickable && n.performAction(AccessibilityNodeInfo.ACTION_LONG_CLICK)) {
            SrLog.d(TAG, "longPress: ACTION_LONG_CLICK on ${if (depth == 0) "self" else "parent+$depth"} (${element.toLine()})")
            return true
        }
        val b = element.bounds
        if (b.isEmpty) return false
        val path = Path().apply { moveTo(b.exactCenterX(), b.exactCenterY()) }
        val ok = dispatchGestureAwait(GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(path, 0L, 800L)).build())
        SrLog.d(TAG, "longPress: 0.8초 누르기 제스처 → $ok (${element.toLine()})")
        return ok
    }

    /** 끌기: [from] 가운데를 0.6초 누르고 있다가 [to] 가운데로 0.8초 동안 옮긴다 */
    suspend fun drag(from: UiElement, to: UiElement): Boolean {
        val (x0, y0) = from.bounds.exactCenterX() to from.bounds.exactCenterY()
        val (x1, y1) = to.bounds.exactCenterX() to to.bounds.exactCenterY()
        val hold = GestureDescription.StrokeDescription(Path().apply { moveTo(x0, y0); lineTo(x0 + 1f, y0) }, 0L, 600L, true)
        val move = hold.continueStroke(Path().apply { moveTo(x0 + 1f, y0); lineTo(x1, y1) }, 0L, 800L, false)
        val ok = dispatchGestureAwait(GestureDescription.Builder().addStroke(hold).build()) &&
            dispatchGestureAwait(GestureDescription.Builder().addStroke(move).build())
        SrLog.d(TAG, "drag (${from.toLine()}) → (${to.toLine()}) → $ok")
        return ok
    }

    fun back(): Boolean = performGlobalAction(GLOBAL_ACTION_BACK).also { SrLog.d(TAG, "back → $it") }

    fun home(): Boolean = performGlobalAction(GLOBAL_ACTION_HOME).also { SrLog.d(TAG, "home → $it") }

    /** 앱 실행. 설치 안 됐거나 실행 화면이 없으면 이유를 담아 실패를 돌려준다. */
    /**
     * [packageName]가 화면 속 화면(PiP) 창으로 떠 있으면 전체 화면으로 펼친다. 펼칠 창이 있어 요청했으면 true.
     * PiP 창(동영상 앱이 다른 화면이 앞에 오면 스스로 들어감)은 실행 요청으로는 앞으로 오지 않는다
     */
    fun expandPip(packageName: String): Boolean {
        val pip = windows.firstOrNull { w ->
            w.isInPictureInPictureMode && w.root?.packageName?.toString().let { it == null || it == packageName }
        } ?: return false
        val root = pip.root
        val ok = root?.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_EXPAND.id) == true
        SrLog.i(TAG, "expandPip: $packageName PiP 창 펼치기 → $ok (root=${root?.packageName}, actions=${root?.actionList?.map { it.id }})")
        return ok
    }

    fun launchApp(packageName: String, fresh: Boolean = true): Result<Unit> {
        val intent = packageManager.getLaunchIntentForPackage(packageName)
            ?: return Result.failure(IllegalStateException("앱이 설치되어 있지 않거나 실행할 수 없음: $packageName"))
        intent.addFlags(
            Intent.FLAG_ACTIVITY_NEW_TASK or
                if (fresh) Intent.FLAG_ACTIVITY_CLEAR_TASK else Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED
        )
        return try {
            startActivity(intent)
            SrLog.i(TAG, "launchApp: $packageName 실행 요청 (fresh=$fresh)")
            Result.success(Unit)
        } catch (e: ActivityNotFoundException) {
            SrLog.e(TAG, "launchApp: $packageName 실행 실패", e)
            Result.failure(e)
        } catch (e: SecurityException) {
            SrLog.e(TAG, "launchApp: $packageName 실행 권한 없음", e)
            Result.failure(e)
        }
    }

    /** 링크를 앱으로 연다. 성공하면 열어 줄 앱의 패키지 */
    fun openUrl(url: String, packageName: String?): Result<String> {
        val intent = Intent(Intent.ACTION_VIEW, android.net.Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        packageName?.let(intent::setPackage)
        val target = packageName ?: packageManager.resolveActivity(intent, 0)?.activityInfo?.packageName
            ?: return Result.failure(IllegalStateException("이 링크를 열 앱이 없음: $url"))
        return try {
            startActivity(intent)
            SrLog.i(TAG, "openUrl: $url → $target")
            Result.success(target)
        } catch (e: ActivityNotFoundException) {
            SrLog.e(TAG, "openUrl: $url 열기 실패", e)
            Result.failure(IllegalStateException("이 링크를 열 앱이 없음 (${packageName ?: "기본 앱"})"))
        } catch (e: SecurityException) {
            SrLog.e(TAG, "openUrl: $url 권한 없음", e)
            Result.failure(e)
        }
    }

    /** 현재 화면 스크린샷. 실패하면 null (이유는 로그에 남긴다). */
    suspend fun screenshot(): Bitmap? = suspendCancellableCoroutine { cont ->
        val direct = Executor { it.run() }
        try {
            takeScreenshot(Display.DEFAULT_DISPLAY, direct, object : TakeScreenshotCallback {
                override fun onSuccess(result: ScreenshotResult) {
                    val bmp = try {
                        val hw = Bitmap.wrapHardwareBuffer(result.hardwareBuffer, result.colorSpace)
                        // 하드웨어 비트맵은 PNG로 바로 저장할 수 없어 일반 비트맵으로 복사한다.
                        hw?.copy(Bitmap.Config.ARGB_8888, false).also { hw?.recycle() }
                    } catch (e: Exception) {
                        SrLog.e(TAG, "screenshot: 비트맵 변환 실패", e)
                        null
                    } finally {
                        result.hardwareBuffer.close()
                    }
                    if (cont.isActive) cont.resume(bmp)
                }

                override fun onFailure(errorCode: Int) {
                    // ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT(3) 등: 1초에 1장 제한이 있다.
                    SrLog.w(TAG, "screenshot: 실패 errorCode=$errorCode")
                    if (cont.isActive) cont.resume(null)
                }
            })
        } catch (e: Exception) {
            SrLog.e(TAG, "screenshot: takeScreenshot 호출 실패", e)
            if (cont.isActive) cont.resume(null)
        }
    }

    private suspend fun dispatchGestureAwait(gesture: GestureDescription): Boolean =
        suspendCancellableCoroutine { cont ->
            val accepted = dispatchGesture(gesture, object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    if (cont.isActive) cont.resume(true)
                }

                override fun onCancelled(gestureDescription: GestureDescription?) {
                    SrLog.w(TAG, "제스처 취소됨 (다른 터치/제스처와 충돌했을 수 있음)")
                    if (cont.isActive) cont.resume(false)
                }
            }, null)
            if (!accepted) {
                SrLog.w(TAG, "dispatchGesture 접수 거부됨")
                if (cont.isActive) cont.resume(false)
            }
        }
}
