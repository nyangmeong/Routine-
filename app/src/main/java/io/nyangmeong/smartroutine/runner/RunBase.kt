package io.nyangmeong.smartroutine.runner

import android.graphics.Bitmap
import io.nyangmeong.smartroutine.SrLog
import io.nyangmeong.smartroutine.recipe.NotifyTexts
import io.nyangmeong.smartroutine.recipe.ScreenHint
import io.nyangmeong.smartroutine.recipe.Selector
import io.nyangmeong.smartroutine.screen.ScreenPrint
import io.nyangmeong.smartroutine.screen.ScreenReader
import io.nyangmeong.smartroutine.screen.ScreenSnapshot
import io.nyangmeong.smartroutine.screen.ScreenTracker
import io.nyangmeong.smartroutine.screen.UiElement
import io.nyangmeong.smartroutine.service.RoutineAccessibilityService
import io.nyangmeong.smartroutine.settings.AppSettings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

internal enum class Outcome(val label: String) { SUCCESS("성공"), FAILED("실패"), STOPPED("중단") }

internal open class StepFailed(message: String) : Exception(message)

/** 사용자가 폰을 쓰기 시작해서 멈춘 경우. 실패와 구분해서 알린다. */
internal class Interrupted(message: String) : StepFailed(message)

/**
 * 한 번의 실행에 공통인 것: 실행 기록, 결과 저장·알림, 일시정지, 사용자가 다른 앱으로 감, 앱이 앞에 오기를 기다림,
 * 요소 찾기(스크롤 포함), 화면 이력·맴돎, 최근 본 글자.
 * 단계 실행(v2)은 [RecipeRunner]의 Execution, 상태 머신 실행(v3)은 [MachineExecution].
 */
internal abstract class RunBase(
    val service: RoutineAccessibilityService,
    val runId: String,
    val runName: String,
    val notify: NotifyTexts,
    val source: String,
) {
    /** 실행 본체. 성공하면 결과 문구를 돌려주고, 실패는 [StepFailed]로 */
    protected abstract suspend fun body(): String

    /** 시작할 때 기록할 것 (목표 등) */
    protected open fun intro() {}

    /** 성공한 뒤 (배운 것 저장 등) */
    protected open fun afterSuccess() {}

    /** 실패한 뒤 기록할 것 */
    protected open fun afterFailure() {}

    suspend fun run() {
        note("실행 시작: $runName (source=$source)")
        intro()
        var success = false
        var message: String
        try {
            if (!service.canReadScreen) {
                throw StepFailed(
                    "시스템이 화면 읽기 권한을 주지 않음 (capabilities=${service.capabilities}). " +
                        "접근성 설정에서 SmartRoutine을 껐다 켜 보세요."
                )
            }
            message = body()
            success = true
            afterSuccess()
        } catch (e: CancellationException) {
            message = "중단됨: " + (RecipeRunner.stopReason ?: "접근성 서비스가 꺼졌을 수 있음")
            note(message)
            withContext(NonCancellable) { finish(Outcome.STOPPED, message) }
            throw e
        } catch (e: Interrupted) {
            message = "중단됨: ${e.message}"
            note(message)
            finish(Outcome.STOPPED, message)
            return
        } catch (e: StepFailed) {
            message = e.message ?: "실패"
        } catch (e: Exception) {
            SrLog.e(TAG, "[$runId] 예기치 못한 오류", e)
            message = "예기치 못한 오류: ${e.javaClass.simpleName}: ${e.message}"
        }
        if (!success) {
            afterFailure()
            note("실패: $message")
            note("── 실패 시점 화면 ──\n" + ScreenReader.snapshot(service).toDumpText())
        }
        finish(if (success) Outcome.SUCCESS else Outcome.FAILED, message)
    }

    val startedAt = System.currentTimeMillis()
    val ts = RunStorage.timestamp()
    val log = StringBuilder()
    var lastScreenshotAt = 0L

    /** 마지막으로 실행한 앱. 이 앱이 아닌 앱이 계속 앞에 있으면 사용자가 폰을 쓰는 것으로 보고 멈춘다 */
    var expectedPackage: String? = null
    var awaySince = 0L

    /** 실행 중에 화면에서 본 글자 → 마지막으로 본 시각. 금방 사라진 팝업을 확인할 때 쓴다 */
    val seenTexts = HashMap<String, Long>()

    /** 이번 실행에서 본 화면들과 바뀐 순서 (루프 찾기, 실행 로그) */
    val screens = ScreenTracker()

    /** 일시정지로 쉰 시간 합계 (경과 시간에서 뺀다) */
    var pausedTotal = 0L
    val timeFmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    fun note(msg: String) {
        SrLog.d(TAG, "[${runId}] $msg")
        log.append(timeFmt.format(Date())).append("  ").append(msg).append('\n')
    }

    protected suspend fun finish(outcome: Outcome, message: String) {
        val success = outcome == Outcome.SUCCESS
        note("화면 이력 (${screens.transitions}번 바뀜): ${screens.summary()}")
        note("결과: ${outcome.label} — $message")
        service.overlay.hide() // 결과 스크린샷에 팝업이 찍히지 않게
        delay(300)
        val ctx = service.applicationContext
        val base = "${ts}_${runId}"
        val png = captureScreenshot()?.let { RunStorage.saveShot(ctx, "runs", "$base.jpg", it) }
        val txt = RunStorage.saveText(ctx, "runs", "$base.txt", log.toString())
        RunStorage.pruneRuns(ctx)
        val files = listOfNotNull(txt?.name, png?.name).joinToString(", ")
        RunStorage.saveLast(ctx, RunStorage.LastResult(runId, success, message, System.currentTimeMillis(), files))
        val settings = AppSettings.load(ctx)
        val template = when (outcome) {
            Outcome.SUCCESS -> notify.success ?: settings.successText
            Outcome.FAILED -> notify.fail ?: settings.failText
            Outcome.STOPPED -> notify.stopped ?: settings.stoppedText
        }
        val title = AppSettings.render(template, runName, runId, elapsedSec(), message)
        note("결과 알림: '$title'")
        Notifier.runResult(ctx, success, title, message)
        SrLog.i(TAG, "[${runId}] 종료: success=$success, $message, files=[$files]")
    }

    /** [pkg] 앱이 앞으로 올 때까지 기다린다 (앱 실행·링크 열기 뒤) */
    protected suspend fun awaitForeground(pkg: String, timeoutMs: Long, label: String) {
        var deadline = System.currentTimeMillis() + timeoutMs
        while (true) {
            deadline += waitIfPaused()
            val snap = ScreenReader.snapshot(service)
            val fg = snap.foregroundPackage
            if (fg == pkg) {
                track(snap)
                break
            }
            if (System.currentTimeMillis() > deadline) {
                throw StepFailed("$label: ${timeoutMs}ms 안에 앱이 앞으로 오지 않음 (현재 화면: $fg)")
            }
            delay(POLL_MS)
        }
        note("앱이 화면에 올라옴")
        expectedPackage = pkg
        awaySince = 0L
        delay(500) // 첫 화면 그리기 여유
    }

    /**
     * 요소가 나타날 때까지 [timeoutMs] 동안 반복해서 찾는다.
     * scroll=true면 못 찾을 때마다 아래로 넘긴다. 넘겨도 화면이 그대로면 끝에 닿은 것으로 보고 멈춘다.
     */
    /** 마지막 [findWithRetry]가 녹화 때와 다른 화면이라 일찍 그만뒀으면 그 화면 이름 */
    protected var wrongScreen: String? = null

    protected suspend fun findWithRetry(selector: Selector, timeoutMs: Long, scroll: Boolean, expected: ScreenHint? = null): UiElement? {
        wrongScreen = null
        val findStart = System.currentTimeMillis()
        var deadline = findStart + timeoutMs
        var lastPrint: ScreenPrint? = null
        var changedAt = findStart
        var scrolls = 0
        var reachedEnd = false
        var triedSwipe = false
        var lastSignature: String? = null
        var justScrolled = false
        while (true) {
            deadline += waitIfPaused()
            val snap = ScreenReader.snapshot(service)
            remember(snap)
            checkUserLeft(snap.foregroundPackage)
            track(snap, justScrolled)
            justScrolled = false
            snap.find(selector)?.let { return it }

            // 녹화 때와 다른 화면(액티비티·제목·선택된 탭이 다름)이 2초 넘게 그대로면 남은 시간을 기다리지 않고 복구로 넘긴다.
            // 스크롤로 찾는 중에는 끝에 닿을 때까지 기다린다
            if (expected != null && (!scroll || reachedEnd)) {
                val p = ScreenPrint.of(snap)
                val now = System.currentTimeMillis()
                if (lastPrint?.sameScreen(p) != true) changedAt = now
                lastPrint = p
                if (now - findStart >= EARLY_GIVE_UP_MS && now - changedAt >= STABLE_MS && !p.matches(expected)) {
                    note("녹화 때 화면(${expected.name})이 아니고 그대로임: 지금 ${p.name} → 기다리지 않고 복구로")
                    wrongScreen = p.name
                    return null
                }
            }

            if (System.currentTimeMillis() > deadline) {
                note("못 찾음: $selector (현재 화면 ${snap.foregroundPackage}, 요소 ${snap.elements.size}개)")
                return null
            }

            if (scroll && !reachedEnd && scrolls < MAX_SCROLLS) {
                val signature = snap.meaningful().joinToString("|") { it.text + it.desc }
                if (signature == lastSignature && !triedSwipe) {
                    // 접근성 스크롤이 true를 돌려줘도 화면이 안 바뀌는 앱이 있다. 끝으로 판단하기 전에 스와이프로 한 번 더 시도한다.
                    note("스크롤해도 화면이 그대로라 스와이프로 다시 시도")
                    triedSwipe = true
                    service.scroll(null, forward = true)
                    scrolls++
                    justScrolled = true
                    delay(600)
                    continue
                } else if (signature == lastSignature) {
                    reachedEnd = true
                    note("스크롤 끝에 도달")
                } else {
                    lastSignature = signature
                    service.scroll(snap.mainScrollable(), forward = true)
                    scrolls++
                    justScrolled = true
                    delay(600)
                    continue
                }
            }
            delay(POLL_MS)
        }
    }

    /**
     * 일시정지 중이면 풀릴 때까지 기다리고, 쉰 시간(ms)을 돌려준다 (부르는 쪽은 제한 시간을 그만큼 늘린다).
     * 쉬는 동안 사용자가 다른 앱을 썼을 수 있으므로, 재개할 때 실행하던 앱을 다시 앞으로 가져온다.
     */
    protected suspend fun waitIfPaused(): Long {
        if (!RecipeRunner.paused) return 0
        val from = System.currentTimeMillis()
        note("일시정지")
        while (RecipeRunner.paused) delay(200)
        val rested = System.currentTimeMillis() - from
        pausedTotal += rested
        awaySince = 0L
        note("재개 (${rested / 1000}초 쉼)")
        val pkg = expectedPackage ?: return rested
        val fg = ScreenReader.snapshot(service).foregroundPackage
        if (fg != pkg && fg !in IGNORED_FOREGROUND) {
            note("다른 앱($fg)이 앞에 있어 $pkg 을(를) 다시 앞으로 가져옴")
            service.launchApp(pkg, fresh = false)
            val until = System.currentTimeMillis() + 5_000
            while (System.currentTimeMillis() < until && ScreenReader.snapshot(service).foregroundPackage != pkg) delay(POLL_MS)
            delay(800)
        }
        return System.currentTimeMillis() - from
    }

    /**
     * 화면 지문으로 화면이 바뀌었는지 보고 로그에 남긴다. 같은 화면들을 3번 넘게 되풀이하면 갇힌 것으로 보고 실패.
     * (레시피는 앞으로만 가므로 정상 실행에서 A→B→A→B→A→B는 나오지 않는다)
     */
    protected fun track(snap: ScreenSnapshot, scrolled: Boolean = false) {
        if (snap.foregroundPackage == null || snap.foregroundPackage in IGNORED_FOREGROUND) return
        val (prev, now) = screens.observe(snap, scrolled) ?: return
        note("화면: ${prev?.let { "S${it.no}" } ?: "시작"} → ${now.label}")
        screens.loop()?.let { cycle ->
            throw StepFailed("같은 화면을 계속 오가며 갇힘: ${cycle.joinToString(" → ") { it.label }} (3번 반복)")
        }
    }

    protected fun remember(snap: ScreenSnapshot) {
        val now = System.currentTimeMillis()
        for (e in snap.elements) {
            if (e.text.isNotBlank()) seenTexts[e.text] = now
            if (e.desc.isNotBlank()) seenTexts[e.desc] = now
        }
    }

    /** 최근 [withinMs] 안에 화면이나 이벤트(토스트 등)에서 본 글자 중 [selector]에 맞는 것 */
    protected fun recentMatch(selector: Selector, withinMs: Long): String? {
        val since = System.currentTimeMillis() - withinMs
        seenTexts.entries.firstOrNull { it.value >= since && selector.matchesText(it.key) }?.let { return "화면: ${it.key}" }
        service.eventTextsSince(since).firstOrNull { selector.matchesText(it.text) }?.let { return "이벤트(${it.pkg}): ${it.text}" }
        return null
    }

    /** 실행한 앱이 아닌 다른 앱이 [LEAVE_GRACE_MS] 넘게 앞에 있으면 사용자가 폰을 쓰는 것으로 보고 멈춘다 */
    protected fun checkUserLeft(fg: String?) {
        val expected = expectedPackage ?: return
        if (fg == null || fg == expected || fg in IGNORED_FOREGROUND) {
            awaySince = 0L
            return
        }
        val now = System.currentTimeMillis()
        if (awaySince == 0L) {
            awaySince = now
            note("다른 앱이 앞에 옴: $fg (계속되면 중단)")
        } else if (now - awaySince > LEAVE_GRACE_MS) {
            throw Interrupted("다른 앱($fg)으로 전환됨. 폰을 쓰는 중이라 멈춤")
        }
    }

    /** 스크린샷은 시스템이 1초에 1장으로 제한하므로 간격을 맞춰서 찍는다. */
    protected suspend fun captureScreenshot(): Bitmap? {
        val wait = 1100 - (System.currentTimeMillis() - lastScreenshotAt)
        if (wait > 0) delay(wait)
        return service.screenshot().also { lastScreenshotAt = System.currentTimeMillis() }
    }

    protected fun elapsedSec() = (System.currentTimeMillis() - startedAt - pausedTotal) / 1000

    companion object {
        const val TAG = "Runner"
        const val POLL_MS = 300L
        private const val MAX_SCROLLS = 12
        private const val LEAVE_GRACE_MS = 2_000L

        /** 녹화 때와 다른 화면이면 이만큼 찾아보고, 화면이 [STABLE_MS] 동안 그대로면 복구로 넘긴다 */
        private const val EARLY_GIVE_UP_MS = 5_000L
        private const val STABLE_MS = 2_000L

        /** 이 패키지가 앞에 와도 "사용자가 다른 앱으로 갔다"로 보지 않는다 (알림창 내리기, 우리 앱 토스트/알림) */
        val IGNORED_FOREGROUND = setOf("com.android.systemui", "io.nyangmeong.smartroutine")
    }
}
