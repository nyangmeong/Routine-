package io.nyangmeong.smartroutine.recorder

import android.graphics.Bitmap
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import io.nyangmeong.smartroutine.SrLog
import io.nyangmeong.smartroutine.runner.RunStorage
import io.nyangmeong.smartroutine.screen.ScreenReader
import io.nyangmeong.smartroutine.screen.ScreenSnapshot
import io.nyangmeong.smartroutine.screen.UiElement
import io.nyangmeong.smartroutine.service.RoutineAccessibilityService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs

/**
 * 녹화 자료: 화면과 입력이 번갈아 이어진 기록. 터치마다 그 직전 화면(접근성 트리 전체·사진)과 그 사이 접근성 이벤트,
 * 다음 터치 직전 화면과의 차이를 남긴다. 레시피를 더 정교하게 만들 근거로 쓰려는 것(지금은 기록만, 레시피는 클릭 신호로 만든다).
 *
 * 터치를 붙잡지 않으므로(바로 앱으로 넘김) 닿은 뒤에 찍으면 이미 바뀐 화면일 수 있다. 그래서 미리 찍어 둔다.
 * - 트리: 화면 바뀜 이벤트가 오면 잠잠해질 때(0.12초, 계속 바뀌면 0.5초마다) 읽어 둔다. 터치가 오면, 마지막으로 읽은 뒤
 *   바뀜이 없었으면 그것, 있었으면 그때 새로 읽는다(`fresh`, 앱이 이미 반응했을 수 있음).
 * - 사진: 0.34초마다(시스템 제한 0.333초) 찍어 메모리에 최근 3장만 둔다. 터치가 오면 터치 전에 찍힌 마지막 사진을 저장한다.
 *   트리에 안 잡히는 변화(영상·그림)도 사진에는 남는다. 찍을 때와 터치 때 화면 구조가 다르면 `photoStale`(픽셀 비교 안 함).
 * - 터치의 '후' = 다음 터치(키보드·홈 포함) 직전 화면 = 사용자가 보고 반응한 화면. 마지막 터치는 녹화 끝 화면.
 * - 키보드·녹화 팝업·다른 앱 창(홈·최근 앱) 터치는 자리와 종류만 적는다.
 * - 저장: files/recordings/<id>/trace.json, 화면 트리 sNNN.json, 사진 pNNN.jpg(여러 터치가 같은 화면을 가리킬 수 있음).
 *   좌표는 이 자료에만 남고 레시피에는 넣지 않는다.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TouchTrace(
    private val service: RoutineAccessibilityService,
    /** 새로 못 읽을 때 쓸, 터치 시각(uptime) 전에 녹화가 다 읽은 마지막 화면 */
    private val snapshotBefore: (Long) -> ScreenSnapshot?,
    /**
     * 앱 화면 터치의 누른 요소를 찾았을 때 ([worker]에서): 번호, 터치 시각(uptime), 자리, 글자 있는 요소, 누를 수 있는 요소, 직전 화면,
     * 직전 사진(절반 크기, 저장 전까지 이 자리에 있음. 화면 구조가 바뀐 뒤 찍은 것이면 null)
     */
    private val onPicked: (no: Int, at: Long, x: Int, y: Int, labelled: UiElement?, clickable: UiElement?, before: ScreenSnapshot, photo: File?) -> Unit = { _, _, _, _, _, _, _, _ -> },
    /** 터치스크린 원시 입력 (Shizuku가 켜져 있을 때). 있으면 모든 손가락의 경로를 남긴다 */
    private val raw: RawTouch? = null,
    /** 화면 동영상 (Shizuku). 프레임을 받고 있으면 0.34초 스크린샷 대신 손가락이 닿은 순간의 프레임을 사진으로 */
    private val stream: ScreenStream? = null,
) {
    private companion object {
        const val TAG = "Trace"
        const val ROOT = "recordings"
        const val KEEP_DAYS = 30
        /** 사진 사이 간격 (시스템 제한 333ms) */
        const val SHOT_GAP_MS = 340L
        /** 메모리에 둘 최근 사진 수 */
        const val RING = 3
        /** 화면 바뀜이 이만큼 잠잠하면 트리를 읽는다 */
        const val TREE_QUIET_MS = 120L
        /** 계속 바뀌어도(영상 시간 글자 등) 이만큼마다는 읽는다 */
        const val TREE_MAX_DIRTY_MS = 500L
        const val TREE_TICK_MS = 40L
        /** 픽셀 차이(작게 줄여 밝기 비교): 이보다 작으면 같은 화면 */
        const val PIXEL_SAME = 0.02
        const val PIXEL_CHANGED = 0.15
        /** 넘기기로 볼 최소 이동량(px, 넘김 이벤트 합). 누르기에도 1~10px 넘김 이벤트가 따라온다 */
        const val SCROLL_MIN_PX = 60
        /** 창이 바뀐 뒤 다시 읽는 때 (화면 전환 애니메이션이 끝날 무렵) */
        const val SETTLE_REREAD_MS = 600L
    }

    /** 메모리의 사진. [bmp]는 이미 절반 크기. [worker]에서만 만진다 */
    private class Frame(val no: Int, val at: Long, val bmp: Bitmap, val shape: String?) {
        var file: String? = null
    }

    /** 읽어 둔 트리. [startAt]은 읽기 시작한 때(그 뒤 바뀜이 있으면 낡음) */
    private class Tree(val no: Int, val startAt: Long, val snap: ScreenSnapshot) {
        var file: String? = null
    }

    /** 어느 순간의 화면 기록 */
    private class Seen(
        val snap: ScreenSnapshot?,
        val treeFile: String?,
        /** 터치가 온 뒤 새로 읽음 (앱이 이미 반응했을 수 있음) */
        val fresh: Boolean,
        val treeAgeMs: Long?,
        val photoFile: String?,
        val photoAgeMs: Long?,
        /** 사진을 찍은 때와 지금 화면 구조(앱·액티비티·제목·팝업)가 다름 (사진이 트리보다 낡음) */
        val photoStale: Boolean,
        /** 사진이 화면 동영상 프레임 (아니면 0.34초 스크린샷) */
        val video: Boolean = false,
    )

    /** 터치 하나의 기록. 상태는 [worker]에서만 바꾼다 */
    private class Touch(
        val no: Int,
        val x: Int,
        val y: Int,
        val at: Long,
        val wallAt: Long,
        val kind: String,
        val window: String?,
        val pkg: String?,
        /** 비밀번호 칸에 글자를 치는 키보드 터치: 자리와 경로를 남기지 않는다 */
        val secret: Boolean = false,
    ) {
        var before: Seen? = null
        var after: Seen? = null
        var afterBy: String? = null
        val events = JSONArray()
        var diff: JSONObject? = null
        var labelled: UiElement? = null
        var clickable: UiElement? = null
        var done = false
    }

    private val worker = Dispatchers.Default.limitedParallelism(1)
    private val startedAt = System.currentTimeMillis()
    private val startedUptime = SystemClock.uptimeMillis()
    private val tmpName = "rec_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date(startedAt)) + "_tmp"
    private var dir: File? = null
    private val touches = mutableListOf<Touch>()
    private var closed = false
    private var shooter: Job? = null
    private var reader: Job? = null

    private val ring = ArrayDeque<Frame>()
    private var frameNo = 0
    private var videoNo = 0
    private var latestTree: Tree? = null
    private var treeNo = 0

    /** 화면 바뀜 이벤트 시각들 (메인 스레드가 넣고 [worker]가 읽음) */
    private val dirty = ArrayDeque<Long>()
    @Volatile private var lastDirtyAt = 0L
    @Volatile private var firstDirtyAt = 0L
    @Volatile private var lastReadStartAt = -1L

    fun start() {
        val base = service.getExternalFilesDir(null) ?: run {
            SrLog.e(TAG, "외부 저장소 없음 → 녹화 자료 안 남김")
            return
        }
        val root = File(base, ROOT)
        prune(root)
        val d = File(root, tmpName)
        if (!d.mkdirs()) {
            SrLog.e(TAG, "폴더 만들기 실패: $d")
            return
        }
        dir = d
        markDirty(SystemClock.uptimeMillis())
        shooter = service.scope.launch(Dispatchers.Default) { shootLoop() }
        reader = service.scope.launch(worker) { readLoop() }
        SrLog.i(TAG, "녹화 자료 시작: $d")
    }

    /** 손가락이 닿음 (메인 스레드에서 부름). kind: app·keyboard·overlay·other */
    fun onTouch(no: Int, x: Int, y: Int, at: Long, kind: String, window: String?, pkg: String?, labelled: UiElement?, clickable: UiElement?, secret: Boolean = false) {
        if (dir == null) return
        // 닿은 순간의 프레임 (앱에 터치를 넘기기 전이라 아직 반응 전). 변환은 [worker]에서
        val shot = stream?.takeIf { it.live }?.grab()
        val t = Touch(no, x, y, at, System.currentTimeMillis(), kind, window, pkg, secret).also {
            it.labelled = labelled
            it.clickable = clickable
        }
        service.scope.launch(worker) {
            if (closed) return@launch
            val prev = touches.lastOrNull { it.kind == "app" && !it.done }
            touches += t
            if (kind != "app" && prev == null) {
                SrLog.d(TAG, "터치 #$no: $kind (자리만)")
                return@launch
            }
            // 이 터치 직전 화면. 앞 앱 터치의 '후'이기도 하다
            var seen = seenAt(at, pkg.takeIf { kind == "app" }, shot)
            prev?.let { finish(it, seen, if (kind == "app") "다음 터치 직전" else "다른 곳 터치 직전 ($kind)") }
            if (kind != "app") {
                SrLog.d(TAG, "터치 #$no: $kind (자리만, 앞 터치 #${prev?.no} 닫음)")
                return@launch
            }
            fun area(e: UiElement) = e.bounds.width().toLong() * e.bounds.height()
            fun hitTest(s: ScreenSnapshot) {
                val hits = s.elements.filter { it.bounds.contains(x, y) }
                t.labelled = hits.filter { it.text.isNotBlank() || it.desc.isNotBlank() }.minByOrNull(::area)
                t.clickable = hits.filter { it.clickable }.minByOrNull(::area)
            }
            var used = seen
            if (t.labelled == null && t.clickable == null) seen.snap?.let { s ->
                hitTest(s)
                // 그 자리에 아무것도 없으면 트리가 낡았을 수 있다(애니메이션 중에 읽음): 새로 읽어 다시 찾는다.
                // 앱은 손을 뗄 때 반응하므로 지금 읽어도 대개 누르기 전 화면이다
                if (t.labelled == null && t.clickable == null && !seen.fresh) {
                    read()?.takeIf { it.snap.foregroundPackage == s.foregroundPackage }?.let { tr ->
                        hitTest(tr.snap)
                        if (t.labelled != null || t.clickable != null) {
                            SrLog.d(TAG, "터치 #$no: 읽어 둔 트리(${seen.treeAgeMs}ms 전)엔 그 자리에 요소가 없어 새로 읽은 트리로")
                            used = Seen(tr.snap, writeTree("s%03d.json".format(tr.no), tr.snap).also { tr.file = it }, true, 0, seen.photoFile, seen.photoAgeMs, seen.photoStale, seen.video)
                        }
                    }
                }
            }
            t.before = used
            seen = used
            seen.snap?.let { s -> runCatching { onPicked(no, at, x, y, t.labelled, t.clickable, s, seen.photoFile?.takeIf { !seen.photoStale }?.let { f -> dir?.let { File(it, f) } }) }.onFailure { SrLog.e(TAG, "누른 요소 전달 실패", it) } }
            SrLog.i(
                TAG,
                "터치 #$no ($x,$y) 글자=${t.labelled?.let(::label) ?: "없음"} | 누를 수 있는=${t.clickable?.let(::label) ?: "없음"} " +
                    "[트리 ${if (seen.fresh) "새로 읽음" else "${seen.treeAgeMs}ms 전"}, 사진 ${seen.photoAgeMs?.let { "${it}ms 전" } ?: "없음"}${if (seen.photoStale) " (그 뒤 화면 바뀜)" else ""}]",
            )
        }
    }

    /** 녹화가 받은 접근성 이벤트 (메인 스레드). 화면 바뀜을 표시하고, 열려 있는 마지막 터치에 붙인다 */
    fun onEvent(event: AccessibilityEvent) {
        if (dir == null) return
        val type = event.eventType
        if (type == AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED) return
        val now = SystemClock.uptimeMillis()
        markDirty(now)
        // 창이 뜨는 애니메이션(아래에서 올라오는 화면 등)은 이벤트가 없어 처음 읽은 트리의 자리가 틀린 채 남는다. 끝날 무렵 한 번 더 읽는다
        if (type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) service.scope.launch {
            delay(SETTLE_REREAD_MS)
            markDirty(SystemClock.uptimeMillis())
        }
        if (type == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) return
        val o = JSONObject()
            .put("t", now)
            .put("type", AccessibilityEvent.eventTypeToString(type).removePrefix("TYPE_"))
            .put("pkg", event.packageName?.toString())
        event.className?.let { o.put("class", it.toString().substringAfterLast('.')) }
        event.text.joinToString(" ").trim().takeIf { it.isNotEmpty() }?.let { o.put("text", it.take(80)) }
        event.contentDescription?.toString()?.takeIf { it.isNotBlank() }?.let { o.put("desc", it.take(80)) }
        if (type == AccessibilityEvent.TYPE_VIEW_SCROLLED) o.put("dx", event.scrollDeltaX).put("dy", event.scrollDeltaY)
        service.scope.launch(worker) {
            touches.lastOrNull { it.kind == "app" && !it.done }?.events?.put(o)
        }
    }

    /** 녹화 저장: 남은 터치를 녹화 끝 화면으로 닫고 trace.json을 쓴 뒤 폴더 이름을 레시피 id로. 저장한 폴더 */
    suspend fun save(recipeId: String?): File? = withContext(worker) {
        if (closed) return@withContext null
        val d = dir ?: return@withContext null
        touches.filter { it.kind == "app" && !it.done }.forEach { t ->
            finish(t, seenAt(SystemClock.uptimeMillis(), null, stream?.takeIf { it.live }?.grab()), "녹화 끝")
        }
        val json = JSONObject()
            .put("format", 2)
            .put("recipe", recipeId)
            .put("startedAt", startedAt)
            .put("screen", JSONObject().put("w", service.resources.displayMetrics.widthPixels).put("h", service.resources.displayMetrics.heightPixels))
            .put("touches", JSONArray().also { a -> touches.forEach { a.put(toJson(it)) } })
        raw?.let { r -> json.put("raw", rawJson(r.snapshot())) }
        close()
        try {
            File(d, "trace.json").writeText(json.toString(1))
        } catch (e: Exception) {
            SrLog.e(TAG, "trace.json 저장 실패", e)
            return@withContext null
        }
        val target = recipeId?.let { File(d.parentFile, it) }
        val out = if (target != null && !target.exists() && d.renameTo(target)) target else d
        SrLog.i(TAG, "녹화 자료 저장: $out (터치 ${touches.size}번, 앱 터치 ${touches.count { it.kind == "app" }}번, 스크린샷 ${frameNo}장, 동영상 프레임 ${stream?.frames ?: 0}장 받음)")
        out
    }

    /** 녹화 취소: 자료를 지운다 */
    fun discard() {
        service.scope.launch(worker) {
            close()
            dir?.let { d ->
                if (d.deleteRecursively()) SrLog.i(TAG, "녹화 취소: 자료 지움 $d") else SrLog.w(TAG, "녹화 취소: 자료를 다 지우지 못함 $d")
            }
            dir = null
        }
    }

    /** [worker]에서: 찍기·읽기를 멈추고 메모리 사진을 놓는다 */
    private fun close() {
        closed = true
        shooter?.cancel()
        reader?.cancel()
        ring.forEach { it.bmp.recycle() }
        ring.clear()
        latestTree = null
        touches.forEach { it.before = null; it.after = null }
    }

    // ── 미리 찍어 두기 ──

    private fun markDirty(now: Long) {
        synchronized(dirty) {
            if (lastDirtyAt <= lastReadStartAt) firstDirtyAt = now
            lastDirtyAt = now
            dirty.addLast(now)
            while (dirty.size > 200) dirty.removeFirst()
        }
    }

    /** 화면 구조(앱·액티비티·제목·팝업). 사진을 찍을 때와 터치 때 이것이 다르면 사진이 낡은 것 */
    private fun shape(s: ScreenSnapshot) = "${s.foregroundPackage}|${s.activity}|${s.windowTitle}|${s.popup}"

    /** (from, to] 사이에 화면 바뀜이 있었나 */
    private fun dirtyBetween(from: Long, to: Long): Boolean = synchronized(dirty) { dirty.any { it > from && it <= to } }

    /** 사진을 계속 찍어 최근 [RING]장만 둔다 */
    private suspend fun shootLoop() {
        var fails = 0
        while (service.scope.isActive && !closed) {
            val asked = SystemClock.uptimeMillis()
            if (stream?.live == true) {
                // 동영상을 받는 동안은 찍지 않는다 (끊기면 다시 찍음)
                delay(SHOT_GAP_MS)
                continue
            }
            val bmp = service.screenshot()
            if (bmp == null) {
                if (++fails == 3) SrLog.w(TAG, "사진이 연달아 실패 (보안 화면이거나 시스템 제한)")
            } else {
                fails = 0
                val small = Bitmap.createScaledBitmap(bmp, (bmp.width * RunStorage.SHOT_SCALE).toInt().coerceAtLeast(1), (bmp.height * RunStorage.SHOT_SCALE).toInt().coerceAtLeast(1), true)
                // createScaledBitmap은 크기가 같으면 원본을 돌려준다
                if (small !== bmp) bmp.recycle()
                // 찍기를 요청한 때를 사진 시각으로(화면은 그 무렵의 것)
                withContext(worker) {
                    if (closed) {
                        small.recycle()
                        return@withContext
                    }
                    ring.addLast(Frame(++frameNo, asked, small, latestTree?.snap?.let(::shape)))
                    while (ring.size > RING) ring.removeFirst().bmp.recycle()
                }
            }
            delay((SHOT_GAP_MS - (SystemClock.uptimeMillis() - asked)).coerceAtLeast(0))
        }
    }

    /** 화면이 바뀌면 잠잠해질 때 트리를 읽어 둔다 */
    private suspend fun readLoop() {
        while (service.scope.isActive && !closed) {
            delay(TREE_TICK_MS)
            val now = SystemClock.uptimeMillis()
            val last = lastDirtyAt
            if (last <= lastReadStartAt) continue
            if (now - last >= TREE_QUIET_MS || now - firstDirtyAt >= TREE_MAX_DIRTY_MS) read()
        }
    }

    /** [worker]에서: 지금 트리를 읽어 [latestTree]로 */
    private fun read(): Tree? {
        val start = SystemClock.uptimeMillis()
        val snap = runCatching { ScreenReader.snapshot(service) }.getOrNull() ?: return null
        synchronized(dirty) { lastReadStartAt = start }
        return Tree(++treeNo, start, snap).also { latestTree = it }
    }

    /** [worker]에서: 시각 [at] 직전 화면. [pkg]가 주어지면 그 앱 화면이어야 함 */
    private fun seenAt(at: Long, pkg: String?, shot: ScreenStream.Raw? = null): Seen {
        val cached = latestTree?.takeIf { it.startAt <= at && !dirtyBetween(it.startAt, at) && (pkg == null || it.snap.foregroundPackage == pkg) }
        var fresh = false
        val tree = cached ?: run {
            fresh = true
            read()?.takeIf { pkg == null || it.snap.foregroundPackage == pkg }
        }
        val snap = tree?.snap ?: snapshotBefore(at).also { if (it != null) SrLog.d(TAG, "화면을 못 읽어 녹화가 읽은 화면 씀") }
        val treeFile = tree?.let { tr -> tr.file ?: writeTree("s%03d.json".format(tr.no), tr.snap).also { tr.file = it } }
            ?: snap?.let { writeTree("s%03d.json".format(++treeNo), it) }
        if (shot != null) {
            // 동영상 프레임: 화면이 멈춰 있으면 새 프레임이 안 오므로 오래된 프레임도 그때 화면 그대로다
            val bmp = runCatching { shot.toBitmap() }.onFailure { SrLog.w(TAG, "프레임 변환 실패: $it") }.getOrNull()
            if (bmp != null) {
                val photo = writePhoto("v%03d".format(++videoNo), bmp)
                bmp.recycle()
                return Seen(snap, treeFile, fresh, tree?.let { (at - it.startAt).coerceAtLeast(0) }, photo, at - shot.at, photoStale = false, video = true)
            }
        }
        val frame = ring.lastOrNull { it.at <= at }
        val photo = frame?.let { f -> f.file ?: writePhoto("p%03d".format(f.no), f.bmp).also { f.file = it } }
        return Seen(
            snap = snap,
            treeFile = treeFile,
            fresh = fresh,
            treeAgeMs = tree?.let { (at - it.startAt).coerceAtLeast(0) },
            photoFile = photo,
            photoAgeMs = frame?.let { at - it.at },
            photoStale = frame != null && snap != null && frame.shape != null && frame.shape != shape(snap),
        )
    }

    // ── 마무리와 차이 ──

    private fun finish(t: Touch, after: Seen, by: String) {
        if (t.done) return
        t.done = true
        t.after = after
        t.afterBy = by
        t.diff = diff(t)
        val d = t.diff!!
        SrLog.i(
            TAG,
            "터치 #${t.no} (${t.x},${t.y}) → ${d.optString("result")} [$by] " +
                "요소 +${d.optInt("added")} -${d.optInt("removed")}, 픽셀 ${"%.3f".format(d.optDouble("pixel", -1.0))}, " +
                "이벤트 ${t.events.length()}, 누른 것=${(t.labelled ?: t.clickable)?.let { label(it) } ?: "없음"}",
        )
    }

    private fun key(e: UiElement) = "${e.className.substringAfterLast('.')}|${e.resourceId.substringAfter(":id/")}|${e.text.take(60)}|${e.desc.take(60)}"

    private fun label(e: UiElement) = e.text.ifBlank { e.desc }.ifBlank { e.resourceId.substringAfter(":id/") }.ifBlank { e.className.substringAfterLast('.') }.take(40)

    private fun diff(t: Touch): JSONObject {
        val o = JSONObject()
        val b = t.before?.snap
        val a = t.after?.snap
        val events = (0 until t.events.length()).map { t.events.getJSONObject(it) }
        val clicked = events.firstOrNull { it.optString("type") == "VIEW_CLICKED" || it.optString("type") == "VIEW_LONG_CLICKED" }
        clicked?.let { o.put("clickSignal", it.optString("text").ifEmpty { it.optString("desc") }.ifEmpty { it.optString("class") }) }
        // 넘김 이벤트의 이동량 합. 클릭 신호가 있으면 누르기(탭을 누르면 페이지가 옆으로 넘어가는 일이 흔함)
        val scrollPx = events.filter { it.optString("type") == "VIEW_SCROLLED" }.sumOf { abs(it.optInt("dx")) + abs(it.optInt("dy")) }
        val scrolled = clicked == null && scrollPx >= SCROLL_MIN_PX
        if (scrollPx > 0) o.put("scrollPx", scrollPx)
        o.put("gesture", if (scrolled) "scroll" else "tap")
        // 사진이 트리보다 낡았으면(찍은 뒤 화면이 바뀜) 픽셀 비교는 참고가 안 된다
        val pixel = if (t.before?.photoStale == true || t.after?.photoStale == true) null else pixelDiff(t.before?.photoFile, t.after?.photoFile)
        pixel?.let { o.put("pixel", it) }
        if (b == null || a == null) {
            o.put("result", "모름 (전후 화면 없음)")
            return o
        }
        val moved = b.foregroundPackage != a.foregroundPackage || b.activity != a.activity
        val popup = b.popup != a.popup
        val title = b.windowTitle != a.windowTitle
        val bk = b.elements.groupingBy(::key).eachCount()
        val ak = a.elements.groupingBy(::key).eachCount()
        val added = ak.entries.filter { (k, n) -> n > (bk[k] ?: 0) }
        val removed = bk.entries.filter { (k, n) -> n > (ak[k] ?: 0) }
        val total = (bk.size + ak.size).coerceAtLeast(1)
        val churn = (added.size + removed.size).toDouble() / total
        // 같은 요소의 선택·체크·입력 포커스 바뀜. 키가 전후 모두 하나뿐인 요소만(이름 없는 ViewGroup끼리 섞어 비교하지 않게)
        val aByKey = a.elements.filter { ak[key(it)] == 1 }.associateBy(::key)
        val flips = b.elements.mapNotNull { e ->
            if (bk[key(e)] != 1) return@mapNotNull null
            val n = aByKey[key(e)] ?: return@mapNotNull null
            buildList {
                if (e.selected != n.selected) add("선택 ${if (n.selected) "켜짐" else "꺼짐"}")
                if (e.checked != n.checked) add("체크 ${if (n.checked) "켜짐" else "꺼짐"}")
                if (e.focused != n.focused) add("포커스 ${if (n.focused) "얻음" else "잃음"}")
            }.takeIf { it.isNotEmpty() }?.let { "${label(e)}: ${it.joinToString(", ")}" }
        }.distinct()
        o.put("added", added.size).put("removed", removed.size).put("churn", "%.3f".format(churn).toDouble())
        if (moved) o.put("moved", "${b.foregroundPackage}/${b.activity?.substringAfterLast('.')} → ${a.foregroundPackage}/${a.activity?.substringAfterLast('.')}")
        if (popup) o.put("popup", if (a.popup) "열림" else "닫힘")
        if (title) o.put("title", "${b.windowTitle} → ${a.windowTitle}")
        if (flips.isNotEmpty()) o.put("flips", JSONArray(flips.take(10)))
        o.put("addedSample", JSONArray(added.take(8).map { it.key.split('|').let { p -> p[2].ifEmpty { p[3] }.ifEmpty { p[1] }.ifEmpty { p[0] } } }))
        o.put("removedSample", JSONArray(removed.take(8).map { it.key.split('|').let { p -> p[2].ifEmpty { p[3] }.ifEmpty { p[1] }.ifEmpty { p[0] } } }))
        val result = when {
            moved -> "이동 (앱·화면 바뀜)"
            popup -> if (a.popup) "팝업 열림" else "팝업 닫힘"
            scrolled -> "넘기기"
            churn >= 0.3 || (pixel ?: 0.0) >= PIXEL_CHANGED || title -> "화면 바뀜"
            flips.isNotEmpty() -> "상태 바뀜 (${flips.first()})"
            added.isNotEmpty() || removed.isNotEmpty() || (pixel ?: 0.0) >= PIXEL_SAME -> "내용 조금 바뀜"
            else -> "효과 없음"
        }
        o.put("result", result)
        return o
    }

    /** 두 사진을 작게(27×58) 줄여 밝기 차이의 평균 (0~1). 사진이 없거나 같은 사진이면 null */
    private fun pixelDiff(beforeName: String?, afterName: String?): Double? {
        val d = dir ?: return null
        if (beforeName == null || afterName == null || beforeName == afterName) return null
        return try {
            val w = 27
            val h = 58
            fun load(name: String): IntArray? {
                val bmp = android.graphics.BitmapFactory.decodeFile(File(d, name).path) ?: return null
                val s = Bitmap.createScaledBitmap(bmp, w, h, true)
                val px = IntArray(w * h)
                s.getPixels(px, 0, w, 0, 0, w, h)
                if (s !== bmp) s.recycle()
                bmp.recycle()
                return px
            }
            val p1 = load(beforeName) ?: return null
            val p2 = load(afterName) ?: return null
            fun luma(c: Int) = (((c shr 16) and 0xff) * 3 + ((c shr 8) and 0xff) * 6 + (c and 0xff)) / 10
            p1.indices.sumOf { abs(luma(p1[it]) - luma(p2[it])) }.toDouble() / (p1.size * 255.0)
        } catch (e: Exception) {
            SrLog.w(TAG, "픽셀 비교 실패: ${e.message}")
            null
        }
    }

    // ── 파일 ──

    /** 이미 줄인 사진을 [name].jpg로. 쓴 파일 이름, 실패하면 null */
    private fun writePhoto(name: String, bmp: Bitmap): String? {
        val d = dir ?: return null
        val f = File(d, "$name.jpg")
        return try {
            RunStorage.writeJpeg(bmp, f, scale = 1f)
            f.name
        } catch (e: Exception) {
            SrLog.e(TAG, "사진 저장 실패: $name", e)
            null
        }
    }

    /** 트리를 [fileName]으로 쓴다. 쓴 파일 이름, 실패하면 null */
    private fun writeTree(fileName: String, s: ScreenSnapshot): String? {
        val d = dir ?: return null
        val els = JSONArray()
        for (e in s.elements) {
            val o = JSONObject().put("i", e.index).put("p", e.parent).put("cls", e.className.substringAfterLast('.'))
            if (e.text.isNotEmpty()) o.put("text", e.text)
            if (e.desc.isNotEmpty()) o.put("desc", e.desc)
            if (e.resourceId.isNotEmpty()) o.put("id", e.resourceId)
            o.put("b", JSONArray(listOf(e.bounds.left, e.bounds.top, e.bounds.right, e.bounds.bottom)))
            if (e.clickable) o.put("click", true)
            if (e.scrollable) o.put("scroll", true)
            if (e.selected) o.put("sel", true)
            if (e.checked) o.put("chk", true)
            if (e.editable) o.put("edit", true)
            if (e.focused) o.put("focus", true)
            if (e.packageName != s.foregroundPackage) o.put("pkg", e.packageName)
            els.put(o)
        }
        val json = JSONObject()
            .put("pkg", s.foregroundPackage)
            .put("activity", s.activity)
            .put("title", s.windowTitle)
            .put("popup", s.popup)
            .put("elements", els)
        return try {
            File(d, fileName).writeText(json.toString())
            fileName
        } catch (e: Exception) {
            SrLog.e(TAG, "트리 저장 실패: $fileName", e)
            null
        }
    }

    private fun seenJson(s: Seen?): JSONObject? = s?.let {
        JSONObject()
            .put("tree", it.treeFile)
            .put("photo", it.photoFile)
            .put("fresh", it.fresh)
            .put("treeAgeMs", it.treeAgeMs)
            .put("photoAgeMs", it.photoAgeMs)
            .put("photoStale", it.photoStale)
            .put("photoFrom", if (it.video) "video" else "screenshot")
    }

    /**
     * 원시 입력의 손가락들: 각 손가락을 닿은 때·자리가 가까운 터치에 짝짓고, 비밀번호 키보드 터치와 짝지어진 것은 뺀다.
     * 시각은 녹화 시작부터 ms, 경로 점은 [닿은 뒤 ms, x, y]
     */
    private fun rawJson(fingers: List<RawTouch.Finger>): JSONObject {
        val out = JSONArray()
        var dropped = 0
        // 비밀번호를 치던 동안(첫 비밀 터치 ~ 마지막 비밀 터치 + 1초)의 짝 없는 손가락도 뺀다
        val secrets = touches.filter { it.secret }
        val secretSpan = if (secrets.isEmpty()) null else secrets.minOf { it.at } - 200..secrets.maxOf { it.at } + 1000
        for (f in fingers) {
            val p0 = f.pts.firstOrNull() ?: continue
            val match = touches.minByOrNull { abs(it.at - f.downAt) }
                ?.takeIf { abs(it.at - f.downAt) < 150 && (it.secret || abs(it.x - p0.x) + abs(it.y - p0.y) < 80) }
            if (match?.secret == true || (match == null && secretSpan != null && f.downAt in secretSpan)) {
                dropped++
                continue
            }
            val pts = JSONArray()
            for (p in f.pts) pts.put(JSONArray(listOf(p.t - f.downAt, Math.round(p.x * 10) / 10.0, Math.round(p.y * 10) / 10.0)))
            out.put(
                JSONObject()
                    .put("down", f.downAt - startedUptime)
                    .put("up", f.upAt?.let { it - startedUptime })
                    .put("touch", match?.no)
                    .put("kind", match?.kind)
                    .put("pts", pts),
            )
        }
        if (dropped > 0) SrLog.i(TAG, "원시 입력: 비밀번호 입력 중 손가락 ${dropped}개 뺌")
        return JSONObject().put("note", "모든 손가락의 경로 (Shizuku 원시 입력). 시각은 녹화 시작부터 ms").put("fingers", out)
    }

    private fun toJson(t: Touch): JSONObject {
        val o = JSONObject()
            .put("no", t.no)
            .put("at", t.wallAt)
            .put("kind", t.kind)
        if (t.secret) o.put("secret", true) else o.put("x", t.x).put("y", t.y)
        t.window?.let { o.put("window", it) }
        t.pkg?.let { o.put("pkg", it) }
        if (t.kind != "app") return o
        fun el(e: UiElement?) = e?.let {
            JSONObject().put("i", it.index).put("cls", it.className.substringAfterLast('.')).put("text", it.text).put("desc", it.desc)
                .put("id", it.resourceId).put("b", JSONArray(listOf(it.bounds.left, it.bounds.top, it.bounds.right, it.bounds.bottom)))
        }
        el(t.labelled)?.let { o.put("labelled", it) }
        el(t.clickable)?.let { o.put("clickable", it) }
        seenJson(t.before)?.let { o.put("before", it) }
        seenJson(t.after)?.let { o.put("after", it.put("by", t.afterBy)) }
        o.put("events", t.events)
        t.diff?.let { o.put("diff", it) }
        return o
    }

    /** recordings/ 아래 [KEEP_DAYS]일 지난 폴더를 지운다 */
    private fun prune(root: File) {
        val limit = System.currentTimeMillis() - KEEP_DAYS * 24L * 3600 * 1000
        root.listFiles { f -> f.isDirectory }.orEmpty().filter { it.lastModified() < limit }.forEach { d ->
            if (d.deleteRecursively()) SrLog.i(TAG, "오래된 녹화 자료 지움: ${d.name}") else SrLog.w(TAG, "오래된 녹화 자료를 지우지 못함: ${d.name}")
        }
    }
}
