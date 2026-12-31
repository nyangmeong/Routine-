package io.nyangmeong.smartroutine.ai

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import io.nyangmeong.smartroutine.SrLog
import io.nyangmeong.smartroutine.recipe.Machine
import kotlinx.coroutines.CancellationException
import java.io.ByteArrayOutputStream

/**
 * 애매한 화면 판정: 인식 후보가 여럿이고 그림 비교로도 못 가를 때만 AI에게 묻는다.
 * 대화 문맥은 없다(로컬 Gemma도 질문마다 새 대화). 그래서 필요한 것을 그림 한 장에 다 담는다:
 * 맨 왼쪽 "NOW"(지금 화면), 그 오른쪽 1~N(후보 상태의 표본 사진). 질문은 "어느 번호가 같은 화면인가, 번호만".
 * 목록 내용은 달라도 같은 화면으로 보라고 적는다(셔플한 재생 목록 등).
 */
object ScreenJudge {
    private const val TAG = "Judge"
    private const val PANEL_W = 270
    private const val GAP = 12

    /** 클라우드 답을 믿는 확률 */
    private const val CLOUD_SURE = 0.6f

    sealed interface Answer {
        /** 후보 번호(0부터) */
        data class Picked(val index: Int, val how: String) : Answer
        data class NoPick(val why: String) : Answer
    }

    /** [current]: 지금 화면, [options]: 후보마다 (이름, 표본 사진) */
    suspend fun judge(context: Context, recipe: Machine, current: Bitmap, options: List<Pair<String, Bitmap>>, note: (String) -> Unit): Answer {
        val (eng, why) = AiRecovery.engines(context, recipe)
        if (eng == null) return Answer.NoPick(why ?: "AI 없음")
        val n = options.size
        val img = composite(current, options.map { it.second })
        val prompt = "그림 맨 왼쪽 NOW는 지금 폰 화면이고, 오른쪽 1~$n 은 앱의 서로 다른 화면 예시다.\n" +
            "NOW와 같은 화면(위쪽 제목·탭·버튼 배치 같은 화면 틀)은 몇 번인가? 목록·추천 내용은 달라도 같은 화면이다.\n" +
            "같은 것이 없으면 none. 번호나 none만 답하라."
        if (eng.useLocal) {
            val t = System.currentTimeMillis()
            try {
                val jpeg = ByteArrayOutputStream().use { img.compress(Bitmap.CompressFormat.JPEG, 85, it); it.toByteArray() }
                val a = GemmaLocal.generate(context, prompt, jpeg, 4, note, (1..n).joinToString("|") + "|none")
                note("화면 판정: 로컬 Gemma (${System.currentTimeMillis() - t}ms): $a")
                a.toIntOrNull()?.takeIf { it in 1..n }?.let { return Answer.Picked(it - 1, "로컬 Gemma") }
                if (!eng.useCloud) return Answer.NoPick("로컬 Gemma: $a")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                SrLog.w(TAG, "로컬 판정 실패", e)
                note("화면 판정: 로컬 Gemma 오류: ${e.message}")
                if (!eng.useCloud) return Answer.NoPick("로컬 Gemma 오류: ${e.message}")
            }
        }
        // 그림만으로 묻는 질문이라, 클라우드에 스크린샷 보내기를 끈 사용자(기본값)에게는 클라우드로 묻지 않는다
        if (!eng.useCloud) return Answer.NoPick("쓸 AI 없음")
        if (!eng.settings.sendScreenshot) return Answer.NoPick("클라우드에 스크린샷 보내기가 꺼져 있음 (AI 설정)")
        val choices = options.mapIndexed { i, (name, _) -> Choice("s${i + 1}", "${i + 1}번 화면 ($name)") } + Choice("none", "같은 화면 없음")
        return try {
            val a = CloudDecider.decide(eng.settings, prompt, img, listOf(CloudDecider.Question("same", "NOW와 같은 화면은?", choices))).getValue("same")
            note("화면 판정: 클라우드: ${a.top(3)}")
            val i = a.selected.removePrefix("s").toIntOrNull()
            if (i != null && i in 1..n && a.probability >= CLOUD_SURE) Answer.Picked(i - 1, "클라우드 ${"%.2f".format(a.probability)}")
            else Answer.NoPick("클라우드: ${a.selected} ${"%.2f".format(a.probability)}")
        } catch (e: AiException) {
            note("화면 판정: 클라우드 오류: ${e.message}")
            Answer.NoPick("클라우드 오류: ${e.message}")
        }
    }

    /** NOW + 1~N 을 가로로 붙이고 위에 번호를 쓴다 */
    fun composite(current: Bitmap, options: List<Bitmap>): Bitmap {
        val all = listOf(current) + options
        val panels = all.map { b -> Bitmap.createScaledBitmap(b, PANEL_W, (b.height * PANEL_W.toFloat() / b.width).toInt().coerceAtLeast(1), true) }
        val label = 44
        val h = panels.maxOf { it.height } + label
        val out = Bitmap.createBitmap(panels.size * PANEL_W + (panels.size - 1) * GAP, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(out)
        c.drawColor(Color.DKGRAY)
        val text = Paint().apply { color = Color.YELLOW; textSize = 34f; isAntiAlias = true; isFakeBoldText = true }
        panels.forEachIndexed { i, p ->
            val x = i * (PANEL_W + GAP).toFloat()
            c.drawText(if (i == 0) "NOW" else "$i", x + 10, 36f, text)
            c.drawBitmap(if (p.config == Bitmap.Config.HARDWARE) p.copy(Bitmap.Config.ARGB_8888, false) else p, x, label.toFloat(), null)
        }
        return out
    }
}
