package io.nyangmeong.smartroutine.ai

import android.content.Context
import io.nyangmeong.smartroutine.SrLog
import io.nyangmeong.smartroutine.runner.Notifier
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import kotlin.coroutines.coroutineContext

/**
 * 로컬 AI 모델(Gemma 4 E2B, 2.5GB)을 Hugging Face에서 받는다.
 * - 화면을 나가도 계속 받도록 앱 전체 범위에서 돈다 (진행률은 [progress])
 * - .part로 받고, 끊기면 다음에 이어서 받는다 (HTTP Range). 크기가 맞을 때만 모델로 바꾼다
 * - 끝나거나 실패하면 알림
 */
object ModelDownloader {
    private const val TAG = "ModelDl"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null

    /** 받는 중이면 0~100, 아니면 null */
    private val _progress = MutableStateFlow<Int?>(null)
    val progress: StateFlow<Int?> = _progress

    /** 시작했으면 true (이미 받는 중이면 false) */
    fun start(context: Context): Boolean {
        if (job?.isActive == true) return false
        val app = context.applicationContext
        _progress.value = 0
        job = scope.launch {
            val r = runCatching { download(app) }
            _progress.value = null
            r.fold(
                onSuccess = { Notifier.info(app, "로컬 AI 모델 준비됨", "Gemma 4 E2B (${it.length() / 1_000_000}MB)") },
                onFailure = {
                    SrLog.e(TAG, "모델 다운로드 실패", it)
                    Notifier.info(app, "로컬 AI 모델 받기 실패", (it.message ?: it.javaClass.simpleName) + "\n다시 누르면 이어서 받습니다.")
                },
            )
        }
        return true
    }

    fun cancel() {
        job?.cancel()
        _progress.value = null
    }

    private suspend fun download(context: Context): File {
        val target = GemmaLocal.modelFile(context) ?: error("외부 저장소를 쓸 수 없음")
        val dir = target.parentFile ?: error("모델 폴더 없음")
        dir.mkdirs()
        val part = File(target.path + ".part")
        val have = if (part.exists()) part.length() else 0L
        val need = GemmaLocal.MODEL_BYTES - have
        if (dir.usableSpace < need + 200_000_000L) {
            error("저장 공간 부족 (필요 ${need / 1_000_000}MB, 남은 공간 ${dir.usableSpace / 1_000_000}MB)")
        }
        SrLog.i(TAG, "다운로드 시작: ${GemmaLocal.MODEL_URL} (이미 받은 것 ${have / 1_000_000}MB)")

        var conn = open(URL(GemmaLocal.MODEL_URL), have)
        // Hugging Face는 CDN 주소로 넘겨준다. 리다이렉트를 직접 따라가야 Range 헤더가 유지된다
        var hops = 0
        while (conn.responseCode in 300..399) {
            if (++hops > 5) error("리다이렉트가 너무 많음")
            val next = URL(conn.url, conn.getHeaderField("Location") ?: error("리다이렉트 주소 없음"))
            conn.disconnect()
            conn = open(next, have)
        }
        val code = conn.responseCode
        val append = code == 206
        if (code != 200 && code != 206) error("다운로드 실패: HTTP $code")
        if (!append && have > 0) SrLog.w(TAG, "서버가 이어받기를 거부 → 처음부터")
        var done = if (append) have else 0L
        var lastPct = -1
        try {
            conn.inputStream.use { input ->
                FileOutputStream(part, append).use { out ->
                    val buf = ByteArray(512 * 1024)
                    while (true) {
                        coroutineContext.ensureActive()
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        done += n
                        val pct = (done * 100 / GemmaLocal.MODEL_BYTES).toInt()
                        if (pct != lastPct) {
                            lastPct = pct
                            _progress.value = pct
                        }
                    }
                }
            }
        } finally {
            conn.disconnect()
        }
        if (part.length() != GemmaLocal.MODEL_BYTES) {
            if (part.length() > GemmaLocal.MODEL_BYTES) part.delete()
            error("받은 크기가 다름 (${part.length() / 1_000_000} / ${GemmaLocal.MODEL_BYTES / 1_000_000}MB)")
        }
        if (!part.renameTo(target)) error("파일 이름 바꾸기 실패: $target")
        SrLog.i(TAG, "다운로드 완료: $target")
        return target
    }

    private fun open(url: URL, from: Long) = (url.openConnection() as HttpURLConnection).apply {
        instanceFollowRedirects = false
        connectTimeout = 15_000
        readTimeout = 30_000
        if (from > 0) setRequestProperty("Range", "bytes=$from-")
    }
}
