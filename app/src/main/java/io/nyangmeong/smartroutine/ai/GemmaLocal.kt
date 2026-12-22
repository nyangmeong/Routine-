package io.nyangmeong.smartroutine.ai

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.Content
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.ResponseFormat
import com.google.ai.edge.litertlm.SamplerConfig
import io.nyangmeong.smartroutine.SrLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File

/**
 * 로컬 AI: Gemma 4 E2B (LiteRT-LM, 2.5GB, Apache 2.0).
 * 텍스트(접근성 요소 목록)와 이미지(스크린샷)를 받아 짧은 답을 낸다.
 * 엔진은 한 번 만들어 두고 재사용한다 (만들 때 수 초). [close]로 메모리를 돌려준다.
 */
object GemmaLocal {
    private const val TAG = "Gemma"
    const val MODEL_FILE = "gemma-4-E2B-it.litertlm"
    const val MODEL_URL = "https://huggingface.co/litert-community/gemma-4-E2B-it-litert-lm/resolve/main/$MODEL_FILE"
    const val MODEL_BYTES = 2_481_831_936L

    private val lock = Mutex()
    private var engine: Engine? = null
    var backendName: String = "-"
        private set

    fun modelFile(context: Context): File? = context.getExternalFilesDir("models")?.let { File(it, MODEL_FILE) }

    fun isReady(context: Context) = modelFile(context)?.let { it.exists() && it.length() == MODEL_BYTES } == true

    /** 엔진 준비. GPU를 먼저 시도하고 안 되면 CPU */
    private fun engine(context: Context, note: (String) -> Unit): Engine {
        engine?.let { return it }
        val path = modelFile(context)?.takeIf { it.exists() }?.absolutePath ?: throw AiException("Gemma 모델 파일 없음")
        var last: Throwable? = null
        for ((name, backend) in listOf("GPU" to Backend.GPU(), "CPU" to Backend.CPU())) {
            val t = System.currentTimeMillis()
            try {
                val e = Engine(EngineConfig(path, backend, backend, null, 4096, 1, context.cacheDir.absolutePath))
                e.initialize()
                note("Gemma 엔진 준비 ($name) ${System.currentTimeMillis() - t}ms")
                backendName = name
                engine = e
                return e
            } catch (ex: Throwable) {
                SrLog.w(TAG, "$name 엔진 실패", ex)
                note("Gemma $name 엔진 실패 (${System.currentTimeMillis() - t}ms): ${ex.message}")
                last = ex
            }
        }
        throw AiException("Gemma 엔진을 만들지 못함: ${last?.message}", last)
    }

    /**
     * 짧은 답 생성 (greedy). [image]가 있으면 함께 넣는다 (이미지는 대화 API가 전처리해 줌).
     * [pattern]을 주면 답이 그 정규식 형식에서 벗어나지 않게 강제한다 (작은 모델의 형식 이탈 방지).
     */
    suspend fun generate(
        context: Context, prompt: String, image: ByteArray?, maxTokens: Int, note: (String) -> Unit, pattern: String? = null,
    ): String = lock.withLock {
        withContext(Dispatchers.Default) {
            val e = engine(context, note)
            val sampler = SamplerConfig(1, 1.0, 0.0, 0)
            e.createConversation(ConversationConfig(samplerConfig = sampler, maxOutputToken = maxTokens, enableResponseFormat = pattern != null)).use { c ->
                val contents = if (image != null) Contents.of(Content.ImageBytes(image), Content.Text(prompt)) else Contents.of(prompt)
                val msg = c.sendMessage(contents, emptyMap(), null, null, null, maxTokens, null, pattern?.let { ResponseFormat.regex(it) })
                msg.contents.contents.filterIsInstance<Content.Text>().joinToString("") { it.text }.trim()
            }
        }
    }

    /** 엔진이 메모리에 올라가 있는지 (약 3GB) */
    val isLoaded get() = engine != null

    /** 메모리 돌려주기. 레시피 실행이 끝나면 부른다 */
    suspend fun close() = lock.withLock {
        engine?.let {
            it.close()
            SrLog.i(TAG, "엔진 닫음")
        }
        engine = null
    }

    /**
     * 스크린샷에 칸 번호를 그린다 (가로 [cols] × 세로 [rows], 왼쪽 위부터 1번).
     * 작은 모델은 좌표를 숫자로 답하는 데 약하므로, 그려진 번호를 읽게 한다.
     */
    fun gridImage(src: Bitmap, cols: Int, rows: Int, width: Int = 768): ByteArray {
        val scale = width.toFloat() / src.width
        val bmp = Bitmap.createScaledBitmap(src, width, (src.height * scale).toInt(), true).copy(Bitmap.Config.ARGB_8888, true)
        val c = Canvas(bmp)
        val cw = bmp.width / cols.toFloat()
        val ch = bmp.height / rows.toFloat()
        val line = Paint().apply { color = Color.argb(160, 255, 0, 0); strokeWidth = 2f }
        val box = Paint().apply { color = Color.argb(190, 0, 0, 0) }
        val text = Paint().apply { color = Color.YELLOW; textSize = ch * 0.28f; isAntiAlias = true; isFakeBoldText = true }
        for (i in 1 until cols) c.drawLine(i * cw, 0f, i * cw, bmp.height.toFloat(), line)
        for (j in 1 until rows) c.drawLine(0f, j * ch, bmp.width.toFloat(), j * ch, line)
        for (r in 0 until rows) for (col in 0 until cols) {
            val n = (r * cols + col + 1).toString()
            val x = col * cw + 4
            val y = r * ch + 4
            c.drawRect(x, y, x + text.measureText(n) + 6, y + text.textSize + 6, box)
            c.drawText(n, x + 3, y + text.textSize, text)
        }
        return ByteArrayOutputStream().use { bmp.compress(Bitmap.CompressFormat.JPEG, 80, it); it.toByteArray() }
    }
}
