package io.nyangmeong.smartroutine.recorder

import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.os.SystemClock
import io.nyangmeong.smartroutine.SrLog
import io.nyangmeong.smartroutine.runner.Notifier
import io.nyangmeong.smartroutine.service.RoutineAccessibilityService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.File

/**
 * 시험 도구: 녹화 자료의 원시 터치(모든 손가락의 경로·시간)를 그대로 다시 넣는다. 녹화 자료만으로 같은 환경에서 재현되는지 확인용.
 * 녹화 팝업·카드를 누른 터치는 뺀다. 화면을 보지 않으므로 녹화를 시작한 화면에서 시작해야 한다.
 *
 * - 동시에 닿아 있던 손가락들은 한 제스처(여러 획)로 묶는다. 제스처 사이 간격은 녹화 때 그대로.
 * - 획 안의 속도는 고르게 넣는다(접근성 제스처는 경로를 시간에 고르게 나눈다). 휙 넘기기의 끝 속도는 조금 다를 수 있다.
 */
object TraceReplay {
    private const val TAG = "Replay"
    private var job: Job? = null

    private class Finger(val down: Long, val up: Long, val pts: List<Triple<Long, Float, Float>>, val touch: Int?)

    /** 재생 시작. 시작하면 null, 못 하면 이유 */
    /** [fromTouch]: 이 번호의 터치부터 (앞은 건너뜀, 예: 홈 화면 조작) */
    fun start(service: RoutineAccessibilityService, id: String, delaySec: Int, fromTouch: Int = 0): String? {
        if (job?.isActive == true) return "이미 재생 중"
        val f = File(service.getExternalFilesDir(null), "recordings/$id/trace.json")
        if (!f.exists()) return "녹화 자료 없음: $id"
        val fingers = try {
            parse(JSONObject(f.readText())).let { all ->
                val from = all.firstOrNull { (it.touch ?: -1) >= fromTouch }?.down ?: Long.MAX_VALUE
                all.filter { it.down >= from }
            }
        } catch (e: Exception) {
            SrLog.e(TAG, "녹화 자료 읽기 실패", e)
            return "녹화 자료를 읽지 못함: ${e.message}"
        }
        if (fingers.isEmpty()) return "터치 경로 없음 (Shizuku를 켜고 녹화한 자료만 재생할 수 있음)"
        val groups = group(fingers)
        job = service.scope.launch {
            try {
                SrLog.i(TAG, "재생 시작: $id 터치 #${fromTouch}부터 (제스처 ${groups.size}개, 손가락 ${fingers.size}개), ${delaySec}초 뒤")
                delay(delaySec * 1000L)
                val start = SystemClock.uptimeMillis()
                val base = groups.first().minOf { it.down }
                var failed = 0
                for ((i, g) in groups.withIndex()) {
                    val due = start + (g.minOf { it.down } - base)
                    val wait = due - SystemClock.uptimeMillis()
                    if (wait > 0) delay(wait)
                    val ok = service.gesture(build(g))
                    if (!ok) failed++
                    SrLog.d(TAG, "제스처 ${i + 1}/${groups.size}: 손가락 ${g.size}개, ${g.maxOf { it.up } - g.minOf { it.down }}ms → $ok")
                }
                val msg = "제스처 ${groups.size}개 재생" + if (failed > 0) ", ${failed}개 실패" else ""
                SrLog.i(TAG, "재생 끝: $msg")
                Notifier.info(service, "녹화 재생 끝", msg)
            } catch (e: CancellationException) {
                SrLog.i(TAG, "재생 중단")
                throw e
            } catch (e: Exception) {
                SrLog.e(TAG, "재생 오류", e)
                Notifier.info(service, "녹화 재생 실패", e.message ?: e.toString())
            }
        }
        return null
    }

    fun stop(): Boolean {
        val j = job ?: return false
        if (!j.isActive) return false
        j.cancel()
        return true
    }

    private fun parse(o: JSONObject): List<Finger> {
        val arr = o.optJSONObject("raw")?.optJSONArray("fingers") ?: return emptyList()
        val out = mutableListOf<Finger>()
        for (i in 0 until arr.length()) {
            val f = arr.getJSONObject(i)
            if (f.optString("kind") == "overlay") continue // 녹화 팝업·카드
            val pa = f.getJSONArray("pts")
            if (pa.length() == 0) continue
            val down = f.getLong("down")
            val pts = (0 until pa.length()).map { j -> pa.getJSONArray(j).let { Triple(it.getLong(0), it.getDouble(1).toFloat(), it.getDouble(2).toFloat()) } }
            val up = if (f.isNull("up")) down + pts.last().first else f.getLong("up")
            out += Finger(down, up, pts, if (f.isNull("touch")) null else f.getInt("touch"))
        }
        return out.sortedBy { it.down }
    }

    /** 시간이 겹치는 손가락끼리 한 제스처로 */
    private fun group(fs: List<Finger>): List<List<Finger>> {
        val groups = mutableListOf<MutableList<Finger>>()
        var end = Long.MIN_VALUE
        for (f in fs) {
            if (groups.isEmpty() || f.down > end) groups += mutableListOf(f) else groups.last() += f
            end = maxOf(if (groups.last().size == 1) f.up else end, f.up)
        }
        return groups
    }

    private fun build(g: List<Finger>): GestureDescription {
        val base = g.minOf { it.down }
        val b = GestureDescription.Builder()
        for (f in g.take(GestureDescription.getMaxStrokeCount())) {
            val path = Path()
            f.pts.forEachIndexed { i, p -> if (i == 0) path.moveTo(p.second, p.third) else path.lineTo(p.second, p.third) }
            val dur = (f.up - f.down).coerceIn(1, GestureDescription.getMaxGestureDuration())
            b.addStroke(GestureDescription.StrokeDescription(path, f.down - base, dur))
        }
        return b.build()
    }
}
