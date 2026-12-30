package io.nyangmeong.smartroutine.recorder

import android.graphics.Bitmap
import android.media.MediaCodec
import android.media.MediaFormat
import android.os.SystemClock
import io.nyangmeong.smartroutine.SrLog
import java.io.InputStream
import java.nio.ByteBuffer

/**
 * 셸의 `screenrecord`로 화면을 동영상(H.264)으로 계속 받아, 손가락이 닿은 순간의 화면을 사진으로 내준다
 * (Shizuku = ADB 권한이 켜져 있을 때만).
 *
 * 접근성 스크린샷은 0.333초에 한 장이 한계라 터치 직전 사진이 최대 0.34초 낡는다. 동영상은 화면이 바뀔 때마다
 * 프레임이 나오므로(최대 60fps) 터치 바로 전 모습을 잡는다. 동의 창이 없고, 보안 화면은 스크린샷처럼 검게 나온다.
 *
 * - 크기: 화면의 절반(녹화 사진과 같은 크기). 키프레임은 처음에만 나오므로 계속 풀어 둔다.
 * - 풀린 프레임은 YUV 그대로 가장 최근 것 하나만 복사해 두고, [grab]할 때만 사진으로 바꾼다(평소엔 변환 안 함).
 *   디코더를 Surface에 그리면 하드웨어 전용 형식이라 CPU로 못 읽는 기기가 있어(S22에서 네이티브 오류) 버퍼로 받는다.
 * - 시각: 프레임이 풀려 나온 때(uptime). 인코딩·디코딩 지연(수십 ms)만큼 실제 화면보다 늦다.
 * - `screenrecord`는 시간 제한으로 끝나므로 끝나면 다시 켠다(그 사이 잠깐 빈다).
 */
class ScreenStream(private val width: Int, private val height: Int) {
    private companion object {
        const val TAG = "Stream"
        const val BIT_RATE = 6_000_000
        /** 읽은 자료 뒤에 이만큼 더 안 오면 한 프레임이 다 온 것으로 본다 (screenrecord는 프레임마다 한 번에 쓴다) */
        const val TAIL_WAIT_MS = 8L
    }

    /** 순간의 화면 (YUV 그대로 복사). [toBitmap]으로 사진이 된다 */
    class Raw(val at: Long, private val w: Int, private val h: Int, private val y: ByteArray, private val ys: Int, private val u: ByteArray, private val us: Int, private val up: Int, private val v: ByteArray, private val vs: Int, private val vp: Int) {
        fun toBitmap(): Bitmap {
            val out = IntArray(w * h)
            for (row in 0 until h) {
                val yr = row * ys
                val ur = (row shr 1) * us
                val vr = (row shr 1) * vs
                for (x in 0 until w) {
                    val yy = ((y[yr + x].toInt() and 0xff) - 16).coerceAtLeast(0) * 1192
                    val uu = (u[ur + (x shr 1) * up].toInt() and 0xff) - 128
                    val vv = (v[vr + (x shr 1) * vp].toInt() and 0xff) - 128
                    val r = ((yy + 1634 * vv) shr 10).coerceIn(0, 255)
                    val g = ((yy - 833 * vv - 400 * uu) shr 10).coerceIn(0, 255)
                    val b = ((yy + 2066 * uu) shr 10).coerceIn(0, 255)
                    out[row * w + x] = (0xff shl 24) or (r shl 16) or (g shl 8) or b
                }
            }
            return Bitmap.createBitmap(out, w, h, Bitmap.Config.ARGB_8888)
        }
    }

    @Volatile private var running = false
    /** 멈춤이 시작보다 먼저 불렸으면 시작하지 않는다 */
    @Volatile private var stopped = false
    private val lock = Any()
    /** 가장 최근 프레임의 YUV 복사 ([lock] 안에서만) */
    private var held: Raw? = null
    private var proc: Process? = null
    private var thread: Thread? = null
    @Volatile var frames = 0
        private set
    /** 프레임을 받고 있음 (아니면 녹화는 스크린샷으로) */
    val live: Boolean get() = running && frames > 0
    @Volatile var restarts = 0
        private set

    /** 시작. 첫 프레임이 [waitMs] 안에 오면 true (안 오면 멈추고 false) */
    fun start(waitMs: Long = 3_000): Boolean {
        if (stopped || !RawTouch.granted()) return false
        running = true
        thread = Thread({ loop() }, "sr-stream").also { it.start() }
        val until = SystemClock.uptimeMillis() + waitMs
        while (SystemClock.uptimeMillis() < until && frames == 0 && running) Thread.sleep(30)
        if (frames == 0) {
            if (stopped) return false
            SrLog.w(TAG, "${waitMs}ms 안에 첫 프레임이 안 옴 → 스크린샷으로")
            stop()
            return false
        }
        SrLog.i(TAG, "화면 동영상 받기 시작: ${width}x$height")
        return true
    }

    fun stop() {
        stopped = true
        if (!running && thread == null) return
        running = false
        runCatching { proc?.destroy() }
        thread?.interrupt()
        thread = null
        synchronized(lock) { held = null }
        SrLog.i(TAG, "화면 동영상 멈춤 (프레임 $frames, 다시 켬 $restarts)")
    }

    /** 지금 들고 있는 가장 최근 프레임의 복사(빠름, 변환은 [Raw.toBitmap]). 없으면 null */
    fun grab(): Raw? = synchronized(lock) { held }

    /** 디코더 스레드에서: 풀린 프레임을 복사해 [held]로 (새 배열이라 [grab]한 쪽은 그대로 쓸 수 있다) */
    private fun keep(img: android.media.Image) {
        val (yP, uP, vP) = img.planes.let { Triple(it[0], it[1], it[2]) }
        fun copy(b: ByteBuffer) = ByteArray(b.remaining()).also { b.duplicate().get(it) }
        val r = Raw(
            SystemClock.uptimeMillis(), minOf(img.width, width), minOf(img.height, height),
            copy(yP.buffer), yP.rowStride, copy(uP.buffer), uP.rowStride, uP.pixelStride, copy(vP.buffer), vP.rowStride, vP.pixelStride,
        )
        frames++
        synchronized(lock) { held = r }
    }

    private fun loop() {
        while (running) {
            try {
                val p = RawTouch.exec(
                    "screenrecord", "--output-format=h264", "--size", "${width}x$height",
                    "--bit-rate", "$BIT_RATE", "--time-limit", "180", "-",
                )
                proc = p
                decode(p.inputStream)
                runCatching { p.destroy() }
            } catch (e: InterruptedException) {
                break
            } catch (e: Exception) {
                if (running) SrLog.e(TAG, "화면 동영상 오류", e)
            }
            if (!running) break
            restarts++
            SrLog.i(TAG, "screenrecord 끝남 → 다시 켬 ($restarts)")
            try { Thread.sleep(100) } catch (_: InterruptedException) { break }
        }
    }

    /** Annex-B 흐름을 NAL 단위로 나눠 디코더에 넣는다. 풀린 프레임은 [reader]로 간다 */
    private fun decode(input: InputStream) {
        var codec: MediaCodec? = null
        var sps: ByteArray? = null
        var pps: ByteArray? = null
        val info = MediaCodec.BufferInfo()
        val buf = ByteArray(1 shl 16)
        var pending = ByteArray(0)
        var pts = 0L
        try {
            fun drain() {
                val c = codec ?: return
                while (true) {
                    val oi = c.dequeueOutputBuffer(info, 0)
                    if (oi < 0) break
                    runCatching { c.getOutputImage(oi)?.use(::keep) }.onFailure { if (frames == 0) SrLog.w(TAG, "프레임 읽기 실패: $it") }
                    c.releaseOutputBuffer(oi, false)
                }
            }
            fun feed(nal: ByteArray) {
                if (nal.size < 5) return
                val type = nal[if (nal[2].toInt() == 1) 3 else 4].toInt() and 0x1f
                if (type == 7) sps = nal
                if (type == 8) pps = nal
                if (codec == null) {
                    val s = sps ?: return
                    val q = pps ?: return
                    val f = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
                        setByteBuffer("csd-0", ByteBuffer.wrap(s))
                        setByteBuffer("csd-1", ByteBuffer.wrap(q))
                        setInteger(MediaFormat.KEY_COLOR_FORMAT, android.media.MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
                    }
                    codec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC).also { it.configure(f, null, null, 0); it.start() }
                    SrLog.d(TAG, "디코더 시작: ${codec!!.name}")
                    return
                }
                if (type == 7 || type == 8) return
                val c = codec!!
                var ii: Int
                do {
                    ii = c.dequeueInputBuffer(10_000)
                    if (ii < 0) drain()
                    if (!running) return
                } while (ii < 0)
                c.getInputBuffer(ii)!!.apply { clear(); put(nal) }
                pts += 16_666
                c.queueInputBuffer(ii, 0, nal.size, pts, 0)
                drain()
            }
            while (running) {
                val n = input.read(buf)
                if (n < 0) break
                val data = pending + buf.copyOf(n)
                // 시작 코드로 자른다. 마지막 조각은 뒤에 더 안 오면(잠깐 기다려 봄) 한 프레임이 다 온 것
                var start = findStart(data, 0)
                if (start < 0) {
                    pending = data
                    continue
                }
                var next = findStart(data, start + 3)
                while (next >= 0) {
                    feed(data.copyOfRange(start, next))
                    start = next
                    next = findStart(data, start + 3)
                }
                if (input.available() == 0) Thread.sleep(TAIL_WAIT_MS)
                if (input.available() == 0) {
                    feed(data.copyOfRange(start, data.size))
                    pending = ByteArray(0)
                } else pending = data.copyOfRange(start, data.size)
                drain()
            }
        } finally {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
        }
    }

    /** [from]부터 00 00 01 시작 코드의 자리(앞에 00이 하나 더 있으면 그 자리부터) */
    private fun findStart(d: ByteArray, from: Int): Int {
        var i = from
        while (i + 2 < d.size) {
            if (d[i].toInt() == 0 && d[i + 1].toInt() == 0 && d[i + 2].toInt() == 1) return if (i - 1 >= from && d[i - 1].toInt() == 0) i - 1 else i
            i++
        }
        return -1
    }
}
