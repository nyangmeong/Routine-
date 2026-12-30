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
import io.nyangmeong.smartroutine.recipe.ScreenModel
import io.nyangmeong.smartroutine.recipe.ScreenStore
import io.nyangmeong.smartroutine.recipe.ScreenView
import io.nyangmeong.smartroutine.recipe.Selector
import io.nyangmeong.smartroutine.runner.Notifier
import io.nyangmeong.smartroutine.runner.RecipeRunner
import io.nyangmeong.smartroutine.runner.RunStorage
import io.nyangmeong.smartroutine.screen.ImageMatch
import io.nyangmeong.smartroutine.screen.ScreenPrint
import io.nyangmeong.smartroutine.screen.ScreenReader
import io.nyangmeong.smartroutine.screen.ScreenSnapshot
import io.nyangmeong.smartroutine.screen.UiElement
import io.nyangmeong.smartroutine.service.RoutineAccessibilityService
import io.nyangmeong.smartroutine.settings.AppSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 녹화 모드: 사용자가 직접 한 번 하면 그대로 레시피를 만든다. 저장은 v3 상태 머신 ([RecordToV3]).
 *
 * - 앱이 앞으로 오면 → launch 전이
 * - 무언가를 누르면(TYPE_VIEW_CLICKED) → 누른 요소의 글자/설명/id로 tap 전이. 누르기 직전 화면이 출발 상태, 다음 동작 직전 화면이 도착 상태.
 *   누르기 전에 스크롤했으면 scrollToFind
 * - 마지막으로 누른 뒤 새로 나타난 글자(잠깐 뜨는 완료 팝업 등) → 끝 상태(recentMs) 후보
 * - 누르기 기록 없이 화면이 바뀌면 무엇을 눌렀는지 화면 아래 카드로 묻는다. YouTube는 ⋮ 메뉴 항목과 ← 버튼이
 *   클릭 이벤트를 보내지 않는다. 후보는 바뀌기 전 화면에서 사라진 버튼들
 * - 휴대폰 뒤로가기(제스처·버튼)는 접근성 이벤트가 없다 (키를 받으려면 모든 키 입력을 보는 권한이 필요해 쓰지 않음).
 *   그래서 앞에서 본 화면으로 돌아가면 카드의 맨 앞에 '뒤로'를 둬서 고르게 한다 → back 단계
 * - 터치 직접 감지가 켜져 있으면 묻기 전에 터치 자리로 먼저 안다: 내비게이션 바의 '뒤로' 버튼, 화면 가장자리에서 시작한 터치 뒤
 *   앞 화면으로 돌아감(뒤로 제스처), 키보드의 완료·검색 키, 클릭 신호 없는 누르기(손가락이 닿은 때 화면에서 그 자리의 요소).
 *   모를 때만 카드로 묻는다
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
        const val TOUCH_NOTE = "녹화 때 클릭 신호가 없어 손가락이 닿은 자리로 찾은 항목"
        const val IMAGE_NOTE = "녹화 때 이름 없는 요소를 눌러 녹화 사진에서 그 자리를 잘라 둔 그림"
        /** 클릭 신호 없는 누르기로 볼 터치: 화면이 바뀌기 이 시간 안 */
        const val PICK_MS = 5_000L
        /** 터치 뒤 클릭 신호를 기다리는 시간. 이 안에 신호가 오면 그쪽이 기록 */
        const val CLICK_WAIT_MS = 400L
        /** 터치 판정으로 적은 뒤 이 안에 같은 누르기의 클릭 신호가 오면 그것으로 바꾼다 */
        const val LATE_CLICK_MS = 2_500L
        /** 뒤로 제스처로 볼 가장자리 폭(dp) */
        const val EDGE_DP = 24
        /** 내비게이션 바 뒤로 버튼의 이름 */
        val BACK_WORDS = setOf("뒤로", "뒤로 가기", "뒤로가기", "back", "navigate up")
        /** 키보드의 실행 키 이름 (이 이름일 때만 적는다. 글자 키는 읽지 않음) */
        val ENTER_WORDS = listOf("완료", "검색", "이동", "보내기", "전송", "다음", "확인", "엔터", "enter", "done", "search", "go", "send", "next", "return")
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
            /** 이름 없는 요소를 누름: 저장할 때 녹화 사진에서 그 자리를 잘라 그림 대상으로 */
            val image: ImageSrc? = null,
        ) : Rec()
        /** 휴대폰 뒤로가기 (카드에서 고름) */
        data class Back(val before: RecordToV3.Screen?) : Rec()
        /** 넘겨서 화면이 바뀜 (카드에서 고름) */
        data class Swipe(val dir: io.nyangmeong.smartroutine.recipe.Action.Scroll.Dir, val before: RecordToV3.Screen?) : Rec()
        /** 글자 넣기 (치는 동안 마지막 글자로 고쳐 씀) */
        data class Input(val text: String, val into: Selector?, val enter: Boolean, val before: RecordToV3.Screen?) : Rec()
    }

    /** 그림 대상으로 자를 자료: 누르기 직전 사진(절반 크기), 터치 자리, 누른 요소의 테두리(전체 px) */
    private data class ImageSrc(val photo: File, val no: Int, val x: Int, val y: Int, val bounds: Rect?, val avoid: Rect?)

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

    /** 손가락 터치 직접 감지 (Android 13+, 설정에서 켠 때). 아직은 감지·로그만 하고 레시피에는 쓰지 않는다 */
    private var touchWatch: TouchWatch? = null
    /** Shizuku(ADB 권한)로 읽는 터치 원시 입력. 켜져 있을 때만 */
    private var rawTouch: RawTouch? = null
    /** Shizuku로 받는 화면 동영상 (터치 직전 사진용). 켜져 있을 때만 */
    private var screenStream: ScreenStream? = null
    private var touchNo = 0
    /** 녹화 자료 (터치마다 전후 화면·트리). 터치 감지가 켜졌을 때만 */
    private var trace: TouchTrace? = null

    /**
     * 시험용: 앱 안 누르기를 글자·id 대신 모두 그림 대상으로 기록 (`smartroutine://record/start?image=1`).
     * 이름이 다 있는 앱(갤럭시 스토어)에서 그림 대상을 시험하려고. 터치 감지가 켜졌을 때만 된다
     */
    @Volatile
    private var forceImage = false

    fun start(forceImage: Boolean = false): Result<Unit> {
        if (active) return Result.failure(IllegalStateException("이미 녹화 중"))
        this.forceImage = forceImage
        if (RecipeRunner.isRunning) return Result.failure(IllegalStateException("레시피 실행 중에는 녹화할 수 없음"))
        if (!service.canReadScreen) return Result.failure(IllegalStateException("화면 읽기 권한 없음"))
        synchronized(lock) {
            steps.clear()
            touchRec = null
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
        startTouchWatch()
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
        trace?.discard()
        trace = null
        SrLog.i(TAG, "녹화 취소")
        Notifier.info(service, "녹화 취소", "레시피를 저장하지 않았습니다.")
    }

    /**
     * 녹화를 끝내고 레시피 파일로 저장한다 (백그라운드). 이름 없는 요소를 누른 단계는 녹화 사진에서 그 자리를 잘라
     * 그림 대상으로 만든 뒤 레시피를 쓴다. 결과·실패는 알림으로
     */
    fun save() {
        if (!active) return
        stopInternal()
        val tr = trace
        trace = null
        val id = "rec_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        service.scope.launch(Dispatchers.Default) {
            // 사진은 녹화 자료 폴더에 있으므로 자료를 저장(폴더 이름 바꿈)하기 전에 자른다
            val cut = runCatching { synchronized(lock) { steps.toList() }.let { cutImages(it, id) } }
                .onFailure { SrLog.e(TAG, "그림 자르기 실패", it) }.getOrNull()
            withContext(Dispatchers.Main) {
                if (cut != null) synchronized(lock) {
                    steps.clear()
                    steps.addAll(cut.first)
                }
                if (cut == null || cut.second.isNotEmpty()) {
                    Notifier.info(service, "녹화의 일부 누르기를 뺌", (cut?.second ?: listOf("그림 자르기 오류")).joinToString("\n") + "\n로그(SR/Recorder)")
                }
                writeRecipe(id, tr)
            }
        }
    }

    /**
     * 그림 대상 단계마다 녹화 사진에서 누른 자리를 잘라 `img/<id>/`에 PNG로 저장하고 누를 자리(imageAt, 전체 px)를 적는다.
     * 자를 만한 자리가 없으면(밋밋하거나 같은 그림이 여럿) 그 단계를 뺀다. (바뀐 단계, 뺀 이유들)
     */
    private fun cutImages(list: List<Rec>, id: String): Pair<List<Rec>, List<String>> {
        if (list.none { it is Rec.Tap && it.image != null }) return list to emptyList()
        val out = mutableListOf<Rec>()
        val dropped = mutableListOf<String>()
        val dir = RecipeRepository.userRecipeDir(service)?.let { File(it, "img/$id") } ?: error("외부 저장소를 쓸 수 없음")
        val scale = RunStorage.SHOT_SCALE
        // 상태 표시줄(시계·알림)과 내비게이션 바는 바뀌므로 자르지 않는다
        val bars = runCatching {
            service.getSystemService(android.view.WindowManager::class.java).currentWindowMetrics.windowInsets
                .getInsetsIgnoringVisibility(android.view.WindowInsets.Type.systemBars())
        }.getOrNull()
        val dm = service.resources.displayMetrics
        fun half(r: Rect) = ImageMatch.Box((r.left * scale).toInt(), (r.top * scale).toInt(), (r.width() * scale).toInt(), (r.height() * scale).toInt())
        val area = bars?.let { b -> half(Rect(b.left, b.top, dm.widthPixels - b.right, dm.heightPixels - b.bottom)) }
        for (r in list) {
            val src = (r as? Rec.Tap)?.image
            if (src == null) {
                out += r
                continue
            }
            val name = r.target.image ?: "t%02d.png".format(src.no)
            val bmp = android.graphics.BitmapFactory.decodeFile(src.photo.path)
            if (bmp == null) {
                dropped += "터치 #${src.no}: 사진을 못 읽음"
                SrLog.w(TAG, "그림 대상: 사진 없음 ${src.photo}")
                continue
            }
            val px = IntArray(bmp.width * bmp.height).also { bmp.getPixels(it, 0, bmp.width, 0, 0, bmp.width, bmp.height) }
            val gray = ImageMatch.fromArgb(px, bmp.width, bmp.height)
            val cx = (src.x * scale).toInt()
            val cy = (src.y * scale).toInt()
            // 누른 요소의 테두리가 알맞은 크기면 그것부터 (전체 px 24~400)
            val first = src.bounds?.takeIf { it.width() in 24..400 && it.height() in 24..400 }?.let(::half)
            // 녹화 팝업도 사진에 찍히므로 피한다
            val box = ImageMatch.pickCrop(gray, cx, cy, first, area = area, avoid = src.avoid?.let(::half))
            if (box == null) {
                bmp.recycle()
                dropped += "터치 #${src.no}: 누른 자리가 밋밋하거나, 같은 모양이 여럿이거나, 녹화 팝업에 가려 그림으로 찾을 수 없음"
                SrLog.w(TAG, "그림 대상: 터치 #${src.no} (${src.x},${src.y}) 자를 자리 없음 → 단계 뺌")
                continue
            }
            val crop = android.graphics.Bitmap.createBitmap(bmp, box.l, box.t, box.w, box.h)
            bmp.recycle()
            if (!dir.exists()) dir.mkdirs()
            File(dir, name).outputStream().use { crop.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
            crop.recycle()
            val at = listOf(((cx - box.l) / scale).toInt(), ((cy - box.t) / scale).toInt())
            SrLog.i(TAG, "그림 대상: 터치 #${src.no} → $dir/$name (${box.w}x${box.h}, 누를 자리 $at)")
            out += r.copy(target = r.target.copy(image = name, imageAt = at), image = null)
        }
        return out to dropped
    }

    /** 단계들로 레시피를 만들어 저장 (메인 스레드). 결과는 알림으로 */
    private fun writeRecipe(id: String, tr: TouchTrace?) {
        val (json, summary) = synchronized(lock) { buildJson(id) } ?: run {
            tr?.discard()
            SrLog.w(TAG, "녹화된 단계 없음 → 저장 안 함")
            Notifier.info(service, "녹화 저장 안 됨", "기록된 동작이 없습니다. 앱을 열고 눌러 본 뒤 ✓를 누르세요.")
            return
        }
        try {
            // 화면 특징은 앱별 화면 모델에 (이미 배운 화면은 덮지 않음), 레시피 파일에는 경로만
            ScreenStore.absorb(service, json, ScreenModel.Mode.SEED)
            val text = MachineJson.write(ScreenModel.strip(json))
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
            saveTrace(tr, id)
        } catch (e: Exception) {
            SrLog.e(TAG, "녹화 저장 실패", e)
            saveTrace(tr, null)
            Notifier.info(service, "녹화 저장 실패", e.message ?: e.javaClass.simpleName)
        }
    }

    /** 녹화 자료를 마무리해 저장 (백그라운드). 실패는 알림으로 */
    private fun saveTrace(tr: TouchTrace?, recipeId: String?) {
        tr ?: return
        service.scope.launch {
            val d = runCatching { tr.save(recipeId) }.onFailure { SrLog.e(TAG, "녹화 자료 저장 오류", it) }.getOrNull()
            if (d == null) Notifier.info(service, "녹화 자료 저장 실패", "레시피는 저장했습니다. 터치별 화면 기록만 남지 않았습니다. 로그(SR/Trace)")
        }
    }

    private fun stopInternal() {
        service.overlay.dismissAsk()
        active = false
        touchWatch?.stop()
        touchWatch = null
        rawTouch?.stop()
        rawTouch = null
        screenStream?.let { st -> Thread { st.stop() }.start() }
        screenStream = null
        pollJob?.cancel()
        pollJob = null
        service.overlay.hide()
    }

    // ── 터치 직접 감지 ──

    /** Shizuku가 켜져 있고 권한이 있으면 원시 입력 읽기를 시작. 권한이 없으면 묻고 이번 녹화는 없이 */
    private fun startRawTouch(): RawTouch? {
        if (!RawTouch.running()) {
            SrLog.i(TAG, "Shizuku 꺼짐: 터치 경로 없이 녹화 (닿은 자리만)")
            return null
        }
        if (!RawTouch.granted()) {
            SrLog.i(TAG, "Shizuku 권한 없음: 묻고 이번 녹화는 경로 없이")
            RawTouch.request()
            Notifier.info(service, "Shizuku 권한을 허용해 주세요", "허용하면 다음 녹화부터 모든 터치의 경로까지 기록합니다. 이번 녹화는 닿은 자리만 기록합니다.")
            return null
        }
        val r = RawTouch(service)
        if (r.start()) return r
        Notifier.info(service, "터치 경로를 읽지 못함", "녹화는 닿은 자리만 기록합니다. 자세한 이유는 로그(SR/RawTouch)")
        return null
    }

    /** 화면 동영상 받기를 백그라운드에서 켠다. 첫 프레임이 올 때까지는(또는 실패하면) 녹화 사진은 스크린샷으로 */
    private fun startStream(): ScreenStream {
        val b = service.getSystemService(android.view.WindowManager::class.java).currentWindowMetrics.bounds
        val w = (b.width() * RunStorage.SHOT_SCALE).toInt() and 1.inv()
        val h = (b.height() * RunStorage.SHOT_SCALE).toInt() and 1.inv()
        val st = ScreenStream(w, h)
        Thread({
            if (!st.start()) SrLog.w(TAG, "화면 동영상을 못 켬: 녹화 사진은 0.34초 스크린샷으로 (로그 SR/Stream)")
        }, "sr-stream-start").start()
        return st
    }

    /** 터치로 찾은 누른 요소. 클릭 신호 없이 화면이 바뀌면 카드 대신 이것을 기록 */
    private data class TouchPick(
        val at: Long, val target: Selector?, val desc: String, val screen: RecordToV3.Screen, val image: ImageSrc? = null,
        /** 손가락이 닿은 때의 화면 (그 뒤 바뀌었는지 비교) */
        val snap: ScreenSnapshot? = null,
        /** 화면 가장자리에서 시작 (뒤로 제스처일 수 있음) */
        val edge: Boolean = false,
        val no: Int = 0,
    )
    private var touchPick: TouchPick? = null
    /** 터치 자리로 뒤로·완료 키를 알아낸 때(벽시계). 그 뒤 잠깐은 화면이 바뀌어도 묻지 않는다 */
    private var explainedAt = 0L
    /** 터치 판정으로 적은 마지막 누르기: 자리, 손가락이 닿은 때, 적은 때(벽시계). 그 뒤 늦게 온 클릭 신호가 이것을 대신한다 */
    private data class TouchRec(val index: Int, val touchAt: Long, val recordedAt: Long)
    private var touchRec: TouchRec? = null

    /** 화면 가장자리에서 시작한 앱 터치(뒤로 제스처일 수 있음)의 때(벽시계) */
    private var edgeTouchAt = 0L

    private fun startTouchWatch() {
        touchNo = 0
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.TIRAMISU) return
        if (!AppSettings.recordTouch(service)) {
            SrLog.i(TAG, "터치 직접 감지: 설정에서 꺼짐")
            return
        }
        val w = TouchWatch(service, ::onTouchDown) { why ->
            Notifier.info(service, "터치 감지 꺼짐", "녹화는 기존 방식(클릭 신호)으로 계속합니다. 이유: $why")
        }
        if (w.start()) {
            touchWatch = w
            rawTouch = startRawTouch()
            screenStream = rawTouch?.let { startStream() }
            trace = TouchTrace(
                service,
                snapshotBefore = { at -> synchronized(lock) { history.lastOrNull { it.doneAt <= at }?.snap } },
                onPicked = ::onTouchPicked,
                raw = rawTouch,
                stream = screenStream,
            ).also { it.start() }
        } else {
            Notifier.info(service, "터치 감지를 켜지 못함", "녹화는 기존 방식(클릭 신호)으로 합니다. 자세한 이유는 로그(SR/Touch)")
        }
    }

    /**
     * 손가락이 닿음 (메인 스레드). 어느 창인지 가린다: 키보드(실행 키면 글자 넣기 뒤 완료 키), 녹화 팝업,
     * 런처·시스템 UI(내비게이션 바 '뒤로'면 뒤로 단계), 앱 화면(누른 요소는 녹화 자료가 찾아 [onTouchPicked]로 알려 줌)
     */
    private fun onTouchDown(x: Float, y: Float, at: Long) {
        val no = ++touchNo
        val xi = x.toInt()
        val yi = y.toInt()
        val wins = runCatching { service.windows }.getOrDefault(emptyList())
        val imeWin = wins.firstOrNull { it.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_INPUT_METHOD }
        val ime = imeWin?.let { w -> Rect().also { w.getBoundsInScreen(it) } }
        if (imeWin != null && ime != null && ime.contains(xi, yi)) {
            // 비밀번호 칸이면 자리·경로를 남기지 않는다 (자리로 친 글자를 알 수 있으므로)
            val secret = runCatching { service.rootInActiveWindow?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)?.isPassword == true }.getOrDefault(false)
            if (secret) SrLog.d(TAG, "터치 #$no: 키보드 (비밀번호 칸, 녹화 자료에 자리 안 남김)")
            // 실행 키(완료 등)만 알아보고 글자 키는 읽지 않으므로 비밀번호 칸에서도 된다
            onKeyboardTouch(no, xi, yi, imeWin, ime)
            trace?.onTouch(no, xi, yi, at, "keyboard", "키보드", null, null, null, secret = secret)
            return
        }
        val top = wins.firstOrNull { w -> Rect().also { w.getBoundsInScreen(it) }.contains(xi, yi) }
        if (top?.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY) {
            SrLog.i(TAG, "터치 #$no ($xi,$yi): 우리 팝업")
            trace?.onTouch(no, xi, yi, at, "overlay", "녹화 팝업", null, null, null)
            return
        }
        // 녹화는 런처·시스템 UI 화면을 읽지 않는다. 그 창을 누른 것은 자리만 남기되, 내비게이션 바의 '뒤로'는 단계로
        val topPkg = top?.root?.packageName?.toString()
        if (topPkg == null || topPkg in ignoredPackages) {
            val key = top?.root?.let { nodeAt(it, xi, yi) }
            val name = key?.let(::nodeName)
            SrLog.i(TAG, "터치 #$no ($xi,$yi): 다른 창 (${top?.title ?: top?.type}, $topPkg) 누른 것=${name ?: "모름"}")
            if (name != null && isBackKey(name, key.viewIdResourceName)) recordBackByTouch("내비게이션 바 '$name'")
            trace?.onTouch(no, xi, yi, at, "other", top?.title?.toString(), topPkg, null, null)
            return
        }
        // 화면 가장자리에서 시작한 터치: 뒤로 제스처일 수 있다(앞 화면으로 돌아가면 뒤로로 봄)
        val edge = EDGE_DP * service.resources.displayMetrics.density
        if (x < edge || x > service.resources.displayMetrics.widthPixels - edge) synchronized(lock) { edgeTouchAt = System.currentTimeMillis() }
        // 누른 요소는 녹화 자료가 손가락이 닿은 때의 화면을 새로 읽어 찾는다(녹화가 들고 있는 화면은 늦을 수 있음)
        SrLog.i(TAG, "터치 #$no ($xi,$yi) 창=${top?.title ?: top?.type} 앱=$topPkg")
        trace?.onTouch(no, xi, yi, at, "app", top?.title?.toString(), topPkg, null, null)
    }

    /** 키보드 터치: 실행 키(완료·검색 등)면 마지막 글자 넣기에 완료 키를 붙인다. 글자 키는 무엇인지 읽거나 적지 않는다 */
    private fun onKeyboardTouch(no: Int, x: Int, y: Int, win: android.view.accessibility.AccessibilityWindowInfo, area: Rect) {
        val key = win.root?.let { nodeAt(it, x, y) }
        val name = key?.let(::nodeName)?.trim()
        val word = name?.let { n -> ENTER_WORDS.firstOrNull { n.equals(it, ignoreCase = true) || n.startsWith(it, ignoreCase = true) } }
        // 키 이름을 안 주는 키보드: 오른쪽 아래 키(대부분 실행 키)
        val corner = key == null && x > area.left + area.width() * 0.8 && y > area.top + area.height() * 0.75
        if (word == null && !corner) {
            SrLog.d(TAG, "터치 #$no: 키보드 (${if (key == null) "키 이름 없음" else "글자 키"})")
            return
        }
        SrLog.i(TAG, "터치 #$no ($x,$y): 키보드 실행 키 ${word?.let { "'$name'" } ?: "(오른쪽 아래 자리로 추정)"}")
        synchronized(lock) {
            val last = steps.lastOrNull() as? Rec.Input
            if (last == null || last.enter) return
            steps[steps.lastIndex] = last.copy(enter = true)
            explainedAt = System.currentTimeMillis()
            lastRecordAt = explainedAt
            SrLog.i(TAG, "기록(터치): 글자 넣기 뒤 완료 키")
        }
    }

    private fun isBackKey(name: String, id: String?) =
        name.trim().lowercase() in BACK_WORDS || id.orEmpty().substringAfter(":id/").equals("back", ignoreCase = true)

    /** [lock] 밖에서: 뒤로 단계를 바로 적는다 (출발 화면 = 마지막으로 읽은 이 앱 화면) */
    private fun recordBackByTouch(why: String) {
        synchronized(lock) {
            if (!active || currentPkg == null) return
            val screen = lastSnapshot?.takeIf { it.foregroundPackage == currentPkg }?.let(::recScreen)
            steps += Rec.Back(screen)
            tapCount++
            explainedAt = System.currentTimeMillis()
            lastRecordAt = explainedAt
            touchPick = null
            SrLog.i(TAG, "기록(터치): 뒤로 ($why, 화면 ${screen?.name})")
        }
    }

    /** [root] 아래에서 (x,y)를 품은, 이름(글자·설명·id)이 있는 가장 작은 노드 */
    private fun nodeAt(root: AccessibilityNodeInfo, x: Int, y: Int): AccessibilityNodeInfo? {
        var best: AccessibilityNodeInfo? = null
        var bestArea = Long.MAX_VALUE
        fun walk(n: AccessibilityNodeInfo, depth: Int) {
            if (depth > 25) return
            val r = Rect().also { n.getBoundsInScreen(it) }
            if (!r.contains(x, y)) return
            val area = r.width().toLong() * r.height()
            if (nodeName(n) != null && area < bestArea) {
                best = n
                bestArea = area
            }
            for (i in 0 until n.childCount) n.getChild(i)?.let { walk(it, depth + 1) }
        }
        walk(root, 0)
        return best
    }

    private fun nodeName(n: AccessibilityNodeInfo): String? =
        n.contentDescription?.toString()?.takeIf { it.isNotBlank() }
            ?: n.text?.toString()?.takeIf { it.isNotBlank() }
            ?: n.viewIdResourceName?.substringAfter(":id/")?.takeIf { it.isNotBlank() }

    /**
     * 녹화 자료가 앱 화면 터치의 누른 요소를 찾음 (녹화 자료의 스레드). 클릭 신호가 오면 그쪽이 기록하고,
     * 신호 없이 화면이 바뀌면 [watchUnrecorded]가 이것을 기록한다. 고를 조건: 누를 수 있는 요소의 글자 > 그 안의 글자 > 안정적인 id
     */
    private fun onTouchPicked(no: Int, at: Long, x: Int, y: Int, labelled: UiElement?, clickable: UiElement?, before: ScreenSnapshot, photo: File?) {
        fun own(e: UiElement) = e.text.trim().ifEmpty { e.desc.trim() }
        val inner = labelled?.takeIf { l -> clickable == null || clickable.bounds.contains(l.bounds) }
        val label = clickable?.let(::own)?.takeIf { it.isNotEmpty() } ?: inner?.let(::own).orEmpty()
        val sel = when {
            forceImage -> null
            label.isNotEmpty() -> if (label.length <= LABEL_MAX) Selector(textAny = listOf(label)) else Selector(textContains = listOf(label.take(20)))
            clickable != null && clickable.resourceId.isNotEmpty() && Selector.isStableId(clickable.resourceId) -> Selector(resourceId = clickable.resourceId)
            else -> null
        }
        val wall = System.currentTimeMillis() - (SystemClock.uptimeMillis() - at)
        val edgePx = EDGE_DP * service.resources.displayMetrics.density
        val edge = x < edgePx || x > service.resources.displayMetrics.widthPixels - edgePx
        synchronized(lock) {
            // 앞 터치가 아직 판정 전이면, 이 터치 직전 화면(= 앞 터치의 결과)으로 판정
            touchPick?.let { settlePick(it, before, nextTouch = true) }
            if (before.foregroundPackage != currentPkg) {
                touchPick = null
                return
            }
            if (sel == null) {
                // 트리에 이름이 없는 요소: 직전 사진이 있으면 그 자리를 그림으로 (자르기는 저장할 때)
                val img = photo?.let { f -> ImageSrc(f, no, x, y, clickable?.bounds?.let(::Rect), service.overlay.bounds?.let(::Rect)) }
                if (img == null) SrLog.i(TAG, "터치 #$no: 이름 없는 요소인데 직전 사진도 없음 → 누르기로는 기록할 수 없음")
                touchPick = TouchPick(wall, img?.let { Selector(image = "t%02d.png".format(no)) }, "그림(터치 #$no)", recScreen(before), img, before, edge, no)
                return
            }
            val idx = before.findAll(sel).indexOfFirst { it.bounds.contains(x, y) }
            val target = if (idx > 0) sel.copy(index = idx) else sel
            touchPick = TouchPick(wall, target, if (label.isNotEmpty()) "'$label'" else "id=${sel.resourceId}", recScreen(before), null, before, edge, no)
        }
    }

    /**
     * [lock] 안에서: 터치 녹화의 판정. 손가락이 닿은 뒤 클릭 신호로 기록된 게 없는데 화면이 바뀌었으면 그 터치를 기록한다.
     * 가장자리 터치 뒤 앞에서 본 화면으로 돌아감 = 뒤로, 터치 뒤 넘김 이벤트 = 넘기기(화면이 바뀌었을 때만), 그 밖엔 닿은 자리 누르기.
     * [nextTouch]: 다음 터치가 와서 부름(클릭 신호를 더 기다리지 않음). 판정이 끝났으면(기록했거나 버림) true
     */
    private fun settlePick(p: TouchPick, now: ScreenSnapshot, nextTouch: Boolean): Boolean {
        val wall = System.currentTimeMillis()
        if (p.at <= lastRecordAt) {
            touchPick = null
            return true // 클릭 신호·뒤로 키 등으로 이미 기록됨
        }
        if (!nextTouch && wall - p.at < CLICK_WAIT_MS) return false
        val before = p.snap ?: return true.also { touchPick = null }
        if (now.foregroundPackage != before.foregroundPackage || !screenDiffers(before, now)) {
            if (nextTouch || wall - p.at > PICK_MS) {
                touchPick = null
                SrLog.d(TAG, "터치 #${p.no}: 화면이 안 바뀜 → 기록 안 함")
                return true
            }
            return false
        }
        touchPick = null
        val beforeHint = ScreenPrint.of(before).hint()
        val afterHint = ScreenPrint.of(now).hint()
        val structural = before.popup != now.popup || !beforeHint.sameScreen(afterHint)
        if (p.edge) {
            val back = (before.popup && !now.popup) || visitedScreens.toList().dropLast(1).any { it.sameScreen(afterHint) }
            if (back) {
                steps += Rec.Back(p.screen)
                tapCount++
                lastRecordAt = wall
                SrLog.i(TAG, "기록(터치): 뒤로 (가장자리 터치 #${p.no} 뒤 앞 화면으로, 화면 ${p.screen.name})")
                return true
            }
        }
        if (lastSwipeAt > p.at) {
            val dir = lastSwipeDir
            if (structural && dir != null) {
                steps += Rec.Swipe(dir, p.screen)
                tapCount++
                lastRecordAt = wall
                scrolledSinceTap = false
                swipedSinceTap = false
                SrLog.i(TAG, "기록(터치): 넘기기 ${dir.key} (터치 #${p.no} 뒤 화면이 바뀜, 화면 ${p.screen.name})")
            } else SrLog.d(TAG, "터치 #${p.no}: 넘기기 (같은 화면 안) → 다음 누르기에 넘겨 찾기로")
            return true
        }
        val target = p.target ?: run {
            SrLog.w(TAG, "터치 #${p.no}: 화면이 바뀌었는데 누른 것을 이름으로도 그림으로도 남길 수 없음")
            return true
        }
        steps += Rec.Tap(target, scrolledSinceTap, if (p.image != null) IMAGE_NOTE else TOUCH_NOTE, p.desc, p.screen, swipe = swipedSinceTap, image = p.image)
        touchRec = TouchRec(steps.lastIndex, p.at, wall)
        tapCount++
        lastRecordAt = wall
        scrolledSinceTap = false
        swipedSinceTap = false
        inputAt = -1
        lastTapAt = wall
        SrLog.i(TAG, "기록(터치): tap ${target.toJson()} (${p.desc}) 화면=${p.screen.name}${if (structural) "" else " (내용만 바뀜)"}")
        return true
    }

    /** 터치 전후 화면이 달라졌나: 팝업·화면 구조·선택된 것, 또는 글자들이 15% 넘게 바뀜 */
    private fun screenDiffers(a: ScreenSnapshot, b: ScreenSnapshot): Boolean {
        if (a.popup != b.popup) return true
        if (!ScreenPrint.of(a).hint().sameScreen(ScreenPrint.of(b).hint())) return true
        fun sel(s: ScreenSnapshot) = s.elements.filter { it.selected || it.checked }.map { it.text.ifBlank { it.desc } }.toSet()
        if (sel(a) != sel(b)) return true
        fun words(s: ScreenSnapshot) = s.elements.mapNotNull { e -> e.text.trim().ifEmpty { e.desc.trim() }.takeIf { it.isNotEmpty() } }.toSet()
        val wa = words(a)
        val wb = words(b)
        val union = (wa + wb).size
        if (union == 0) return false
        return (wa intersect wb).size.toDouble() / union < 0.85
    }

    /** [lock] 안에서: 화면이 바뀌기 전 터치로 찾은 요소가 있으면 그것을 누르기로 기록하고 true */
    private fun recordTouchPick(): Boolean {
        val now = System.currentTimeMillis()
        // 터치 뒤 크게 넘겼으면 누르기가 아니라 넘기기
        val p = touchPick?.takeIf { it.at > lastRecordAt && now - it.at < PICK_MS && lastSwipeAt < it.at } ?: return false
        val target = p.target ?: return false
        touchPick = null
        steps += Rec.Tap(target, scrolledSinceTap, if (p.image != null) IMAGE_NOTE else TOUCH_NOTE, p.desc, p.screen, swipe = swipedSinceTap, image = p.image)
        tapCount++
        lastRecordAt = now
        scrolledSinceTap = false
        swipedSinceTap = false
        inputAt = -1
        lastTapAt = now
        SrLog.i(TAG, "기록(터치): tap ${target.toJson()} (${p.desc}) 화면=${p.screen.name}")
        return true
    }

    /** 서비스의 onAccessibilityEvent에서 호출 (메인 스레드) */
    fun onEvent(event: AccessibilityEvent) {
        if (!active) return
        val pkg = event.packageName?.toString() ?: return
        if (pkg in ignoredPackages) return
        trace?.onEvent(event)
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
        val text = node?.text?.toString() ?: event.text.joinToString("")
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
        if (forceImage && trace != null) {
            SrLog.d(TAG, "시험(그림만): 클릭 신호 무시 → 터치 자리 그림으로")
            return
        }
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
            // 클릭 신호가 늦게 와서(앱이 바쁨) 터치 판정이 먼저 이 누르기를 적었으면, 그것을 지우고 신호로 다시 적는다 (두 번 적힘 방지)
            val now = System.currentTimeMillis()
            var touchScreen: RecordToV3.Screen? = null
            touchRec?.takeIf { r -> r.index == steps.lastIndex && now - r.recordedAt < LATE_CLICK_MS && (touchPick?.at ?: 0L) <= r.touchAt }?.let { r ->
                touchScreen = (steps.removeAt(r.index) as? Rec.Tap)?.before
                tapCount--
                SrLog.i(TAG, "클릭 신호가 늦게 옴: 터치로 적은 누르기를 신호로 바꿈")
            }
            touchRec = null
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
            val screen = snap?.takeIf { it.foregroundPackage == pkg }?.let(::recScreen) ?: touchScreen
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
            .ifEmpty { event.text.joinToString(" ").trim() }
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
        // 터치를 직접 보는 녹화: 클릭 신호가 없던 터치는 터치 전후 화면으로만 판정 (시간으로 짐작하지 않고, 묻지 않음)
        if (trace != null) {
            touchPick?.let { settlePick(it, snap, nextTouch = false) }
            return
        }
        if (popupClosed && !popupUnrecorded) return
        // 터치 자리로 뒤로·완료 키를 알아냈으면 그 결과로 바뀐 화면이다
        if (System.currentTimeMillis() - explainedAt < QUIET_MS) return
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
        // 가장자리에서 시작한 터치 뒤 앞 화면으로 돌아감 = 뒤로 제스처
        if (backLike && edgeTouchAt > lastRecordAt && System.currentTimeMillis() - edgeTouchAt < PICK_MS) {
            val screen = recScreen(shownPopup ?: prev)
            steps += Rec.Back(screen)
            tapCount++
            lastRecordAt = System.currentTimeMillis()
            touchPick = null
            SrLog.i(TAG, "기록(터치): 뒤로 (가장자리 터치 뒤 앞 화면으로, 화면 ${screen.name})")
            return
        }
        // 클릭 신호 없는 누르기: 손가락이 닿은 자리의 요소
        if (!inputEnded && recordTouchPick()) return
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
        // 터치를 직접 보는 녹화는 묻지 않는다: 누른 자리를 못 알아냈으면 저절로 바뀐 것으로 본다
        if (trace != null) {
            SrLog.i(TAG, "터치 녹화: 누른 것을 못 알아내 묻지 않고 넘어감")
            return
        }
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
        if (recordTouchPick()) return
        if (groups.isEmpty()) return
        val old = RecordToV3.onceText(pv, changed)
        val new = RecordToV3.onceText(nv, changed)
        val choices = groups.take(3).associate { (id, els) -> "글자 없는 '${id.substringAfter(":id/")}' ${els.size}개 중 하나" to (id to els.size) }
        // 넘겨서 내용이 바뀌었을 수도 (같은 화면 안이라 전이는 안 만들고 다음 누르기를 넘겨서 찾게)
        val swipeChoice = "옆으로 넘김 (같은 화면에서)".takeIf { recentSwipe() != null }
        SrLog.i(TAG, "누르기 기록 없이 내용이 바뀜: '$old' → '$new' (${changed.substringAfter(":id/")}), 후보 ${choices.keys}")
        if (trace != null) {
            SrLog.i(TAG, "터치 녹화: 묻지 않고 넘어감")
            return
        }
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
    private fun buildJson(id: String): Pair<io.nyangmeong.smartroutine.recipe.Machine, String>? {
        val taps = steps.count { it is Rec.Tap }
        if (steps.none { it !is Rec.Launch }) return null
        // 마지막에 연 앱만 남기고, 누르기 없이 지나간 앱(런처에서 잠깐 거친 앱 등)은 뺀다
        val cleaned = steps.filterIndexed { i, s -> s !is Rec.Launch || steps.getOrNull(i + 1).let { it != null && it !is Rec.Launch } }
        val now = Date()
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
        val end = lastSnapshot?.takeIf { it.foregroundPackage == currentPkg }?.let(::recScreen)
        // 끝 화면이 앞에서 지나온 화면(같은 액티비티·제목·탭)인가: 그러면 새로 보인 글자가 많을 때 내용이 새로 고쳐진 것이다
        val endVisited = end?.view?.let { e ->
            cleaned.dropLast(1).any { r ->
                val b = when (r) {
                    is Rec.Tap -> r.before
                    is Rec.Back -> r.before
                    is Rec.Swipe -> r.before
                    is Rec.Input -> r.before
                    else -> null
                }?.view
                b != null && b.activity == e.activity && b.heading == e.heading && b.selected.toSet() == e.selected.toSet() && b.popup == e.popup
            }
        } == true
        val verify = if (endsWithAsked) null else verifyCandidate(endVisited)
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
    private fun verifyCandidate(endVisited: Boolean): String? {
        if (lastTapAt == 0L) return null
        val news = firstSeen.entries
            .filter { it.value > lastTapAt && it.value <= lastTapAt + VERIFY_WINDOW_MS && it.key.length >= 4 }
            .sortedWith(compareBy<Map.Entry<String, Long>> { it.value }.thenByDescending { it.key.length })
            .map { it.key }
        if (!endVisited) return news.firstOrNull()
        // 지나온 화면으로 돌아와 끝남: 목록(RecyclerView 등) 안의 새 글자는 내용이 새로 고쳐진 것이다(스토어 발견 탭의 판매자 이름이
        // 확인 글자로 잡혀 다음 실행에서 끝을 못 알아봤다, 2026-12-30). 완료 표시는 대개 목록 밖에 뜬다
        val end = lastSnapshot
        val inList = news.filter { t -> end != null && inCollection(end, t) }
        if (inList.isNotEmpty()) SrLog.i(TAG, "끝 확인 글자 후보에서 뺌 (지나온 화면의 목록 안 글자): ${inList.map { it.take(20) }}")
        return news.firstOrNull { it !in inList }
    }

    /** [snap]에서 글자 [text]인 요소가 목록(RecyclerView·ListView·GridView) 안에 있나 */
    private fun inCollection(snap: ScreenSnapshot, text: String): Boolean {
        val els = snap.elements
        val e = els.firstOrNull { it.text.trim() == text || it.desc.trim() == text } ?: return false
        var p = e.parent
        var depth = 0
        while (p in els.indices && depth < 30) {
            val c = els[p].className
            if (c.endsWith("RecyclerView") || c.endsWith("ListView") || c.endsWith("GridView")) return true
            p = els[p].parent
            depth++
        }
        return false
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
