package io.nyangmeong.smartroutine.recorder

import android.content.Context
import android.content.pm.PackageManager
import android.hardware.display.DisplayManager
import android.util.DisplayMetrics
import android.view.Display
import android.view.Surface
import io.nyangmeong.smartroutine.SrLog
import rikka.shizuku.Shizuku
import java.io.BufferedReader
import java.io.InputStreamReader

/**
 * 터치스크린 원시 입력을 읽어 모든 손가락의 경로를 기록한다 (Shizuku = ADB 권한이 켜져 있을 때만).
 *
 * 접근성 서비스는 터치를 앱에 넘기면 그 뒤 움직임을 못 본다. 셸 권한으로 `getevent`를 읽으면 입력을 가로채지 않으므로
 * 앱은 평소대로 반응하고, 모든 손가락의 자리·경로·시간·뗀 순간이 다 들어온다(터치 매크로로 재현할 수 있는 정도).
 *
 * - 장치: `getevent -pl`에서 ABS_MT_POSITION_X가 있고 INPUT_PROP_DIRECT인 것(터치스크린).
 * - 형식: 멀티터치 프로토콜 B(ABS_MT_SLOT, ABS_MT_TRACKING_ID, 위치, SYN_REPORT). 시각은 커널의 단조 시계 = uptime.
 * - 좌표: 원시값(0~최댓값)을 화면 자연 방향 크기로 바꾼 뒤 그때의 화면 회전에 맞춘다.
 */
class RawTouch(private val context: Context) {
    data class Point(val t: Long, val x: Float, val y: Float)

    /** 손가락 하나가 닿아서 뗄 때까지. 시각은 uptime(ms) */
    class Finger(val downAt: Long) {
        val pts = mutableListOf<Point>()
        var upAt: Long? = null
    }

    companion object {
        private const val TAG = "RawTouch"
        const val PERMISSION_CODE = 4127

        /** Shizuku가 켜져 있음 */
        fun running(): Boolean = runCatching { Shizuku.pingBinder() }.getOrDefault(false)

        /** Shizuku가 켜져 있고 우리 앱에 권한을 줌 */
        fun granted(): Boolean = running() && runCatching {
            !Shizuku.isPreV11() && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)

        /** 권한 묻기 창을 띄운다 (Shizuku가 켜져 있을 때) */
        fun request() {
            runCatching { Shizuku.requestPermission(PERMISSION_CODE) }.onFailure { SrLog.e(TAG, "Shizuku 권한 요청 실패", it) }
        }

        /** 셸 권한으로 명령 실행. Shizuku 13의 newProcess는 공개 API가 아니라서 리플렉션으로 부른다 */
        internal fun exec(vararg cmd: String): Process {
            val m = Shizuku::class.java.getDeclaredMethod("newProcess", Array<String>::class.java, Array<String>::class.java, String::class.java)
            m.isAccessible = true
            return m.invoke(null, arrayOf(*cmd), null, null) as Process
        }
    }

    private val lock = Any()
    private val fingers = mutableListOf<Finger>()
    private var proc: Process? = null
    private var reader: Thread? = null
    @Volatile private var running = false
    private var device: String? = null
    private var maxX = 4095
    private var maxY = 4095

    /** 읽기 시작. 실패하면 이유를 남기고 false */
    fun start(): Boolean {
        if (!granted()) return false
        return try {
            if (!findDevice()) {
                SrLog.w(TAG, "터치스크린 장치를 못 찾음")
                return false
            }
            val p = exec("getevent", "-lt", device!!)
            proc = p
            running = true
            reader = Thread({ read(p) }, "sr-rawtouch").also { it.start() }
            SrLog.i(TAG, "원시 입력 읽기 시작: $device (최댓값 $maxX×$maxY)")
            true
        } catch (e: Exception) {
            SrLog.e(TAG, "원시 입력 읽기 시작 실패", e)
            stop()
            false
        }
    }

    fun stop() {
        running = false
        runCatching { proc?.destroy() }
        proc = null
        reader?.interrupt()
        reader = null
        SrLog.i(TAG, "원시 입력 읽기 끝 (손가락 ${synchronized(lock) { fingers.size }}번)")
    }

    /** 지금까지 기록한 손가락들 (복사본) */
    fun snapshot(): List<Finger> = synchronized(lock) {
        fingers.map { f -> Finger(f.downAt).also { c -> c.pts += f.pts; c.upAt = f.upAt } }
    }

    private fun findDevice(): Boolean {
        val p = exec("getevent", "-pl")
        val text = p.inputStream.bufferedReader().use { it.readText() }
        p.waitFor()
        // "add device N: /dev/input/eventX" 단위로 나눠, 다중 터치 위치가 있고 화면에 붙은(DIRECT) 장치
        for (block in text.split("add device").drop(1)) {
            val path = Regex("(/dev/input/event\\d+)").find(block)?.groupValues?.get(1) ?: continue
            if (!block.contains("ABS_MT_POSITION_X") || !block.contains("INPUT_PROP_DIRECT")) continue
            fun max(name: String) = Regex("$name\\s*:.*?max (\\d+)").find(block)?.groupValues?.get(1)?.toIntOrNull()
            maxX = max("ABS_MT_POSITION_X") ?: 4095
            maxY = max("ABS_MT_POSITION_Y") ?: 4095
            device = path
            SrLog.d(TAG, "터치스크린: $path ${Regex("name:\\s*\"([^\"]*)\"").find(block)?.groupValues?.get(1)}")
            return true
        }
        return false
    }

    private fun read(p: Process) {
        val line = Regex("""\[\s*(\d+)\.(\d+)]\s+(\S+)\s+(\S+)\s+(\S+)""")
        var slot = 0
        val open = HashMap<Int, Finger>()
        val pos = HashMap<Int, FloatArray>()
        val dirty = HashSet<Int>()
        try {
            BufferedReader(InputStreamReader(p.inputStream)).use { br ->
                while (running) {
                    val l = br.readLine() ?: break
                    val m = line.find(l) ?: continue
                    val t = m.groupValues[1].toLong() * 1000 + m.groupValues[2].padEnd(6, '0').take(6).toLong() / 1000
                    val code = m.groupValues[4]
                    val v = m.groupValues[5]
                    when (code) {
                        "ABS_MT_SLOT" -> slot = v.toInt(16)
                        "ABS_MT_TRACKING_ID" -> if (v == "ffffffff") {
                            open.remove(slot)?.let { f -> synchronized(lock) { f.upAt = t } }
                            pos.remove(slot)
                        } else {
                            val f = Finger(t)
                            open[slot] = f
                            synchronized(lock) { fingers += f }
                        }
                        "ABS_MT_POSITION_X" -> { pos.getOrPut(slot) { floatArrayOf(-1f, -1f) }[0] = v.toInt(16).toFloat(); dirty += slot }
                        "ABS_MT_POSITION_Y" -> { pos.getOrPut(slot) { floatArrayOf(-1f, -1f) }[1] = v.toInt(16).toFloat(); dirty += slot }
                        "SYN_REPORT" -> {
                            for (s in dirty) {
                                val f = open[s] ?: continue
                                val r = pos[s] ?: continue
                                if (r[0] < 0 || r[1] < 0) continue
                                val (x, y) = toScreen(r[0], r[1])
                                synchronized(lock) { f.pts += Point(t, x, y) }
                            }
                            dirty.clear()
                        }
                    }
                }
            }
        } catch (e: Exception) {
            if (running) SrLog.e(TAG, "원시 입력 읽기 오류", e)
        }
        if (running) SrLog.w(TAG, "원시 입력이 끊김")
    }

    /** 원시 좌표 → 지금 화면 좌표 (화면 회전 반영) */
    private fun toScreen(rx: Float, ry: Float): Pair<Float, Float> {
        val d = context.getSystemService(DisplayManager::class.java)?.getDisplay(Display.DEFAULT_DISPLAY)
        val rot = d?.rotation ?: Surface.ROTATION_0
        val dm = DisplayMetrics().also {
            @Suppress("DEPRECATION")
            d?.getRealMetrics(it)
        }
        // 자연 방향(세로) 크기
        val sideways = rot == Surface.ROTATION_90 || rot == Surface.ROTATION_270
        val nw = (if (sideways) dm.heightPixels else dm.widthPixels).toFloat()
        val nh = (if (sideways) dm.widthPixels else dm.heightPixels).toFloat()
        val nx = rx / maxX * nw
        val ny = ry / maxY * nh
        return when (rot) {
            Surface.ROTATION_90 -> ny to (nw - nx)
            Surface.ROTATION_180 -> (nw - nx) to (nh - ny)
            Surface.ROTATION_270 -> (nh - ny) to nx
            else -> nx to ny
        }
    }
}
