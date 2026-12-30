package io.nyangmeong.smartroutine.runner

import android.content.Context
import android.graphics.Bitmap
import io.nyangmeong.smartroutine.SrLog
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 실행 기록, 스크린샷, 화면 덤프를 저장한다.
 * 위치: /sdcard/Android/data/io.nyangmeong.smartroutine/files/{runs,dumps}/
 *   → PC에서 `adb pull /sdcard/Android/data/io.nyangmeong.smartroutine/files/runs` 로 꺼낼 수 있다.
 * 마지막 실행 결과는 SharedPreferences에도 남겨 메인 화면에 표시한다.
 */
object RunStorage {
    private const val TAG = "RunStorage"
    private const val PREFS = "run_history"
    private const val KEY_LAST = "last_result"

    data class LastResult(val recipeId: String, val success: Boolean, val message: String, val at: Long, val files: String)

    /** 실행 기록(runs/) 보관: 이 날수가 지나거나, 이 개수(같은 시각에 생긴 파일 묶음)를 넘으면 오래된 것부터 지운다 */
    const val RUNS_KEEP_DAYS = 30
    const val RUNS_MAX = 200
    private val TS = Regex("""^(\d{8}_\d{6})_""")

    fun timestamp(): String = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())

    private fun dir(context: Context, name: String): File? {
        val base = context.getExternalFilesDir(null) ?: run {
            SrLog.e(TAG, "외부 저장소를 사용할 수 없음")
            return null
        }
        val d = File(base, name)
        if (!d.exists() && !d.mkdirs()) {
            SrLog.e(TAG, "폴더 생성 실패: $d")
            return null
        }
        return d
    }

    fun saveText(context: Context, folder: String, fileName: String, text: String): File? {
        val d = dir(context, folder) ?: return null
        return try {
            File(d, fileName).apply { writeText(text) }
        } catch (e: IOException) {
            SrLog.e(TAG, "텍스트 저장 실패: $folder/$fileName", e)
            null
        }
    }

    fun saveBytes(context: Context, folder: String, fileName: String, bytes: ByteArray): File? {
        val d = dir(context, folder) ?: return null
        return try {
            File(d, fileName).apply { writeBytes(bytes) }
        } catch (e: IOException) {
            SrLog.e(TAG, "파일 저장 실패: $folder/$fileName", e)
            null
        }
    }

    /** 실행 결과 스크린샷: 가로세로 절반, JPEG 80% (원본 PNG 약 700KB → 약 100KB 안팎) */
    const val SHOT_SCALE = 0.5f
    const val SHOT_QUALITY = 80

    fun saveShot(context: Context, folder: String, fileName: String, bmp: Bitmap): File? {
        val d = dir(context, folder) ?: return null
        val f = File(d, fileName)
        return try {
            writeJpeg(bmp, f)
            f
        } catch (e: IOException) {
            SrLog.e(TAG, "스크린샷 저장 실패: $folder/$fileName", e)
            null
        }
    }

    /** [bmp]를 [SHOT_SCALE] 크기, JPEG [SHOT_QUALITY]로 [f]에 쓴다. 실패하면 IOException */
    fun writeJpeg(bmp: Bitmap, f: File, scale: Float = SHOT_SCALE) {
        val small = if (scale == 1f) bmp else Bitmap.createScaledBitmap(
            bmp, (bmp.width * scale).toInt().coerceAtLeast(1), (bmp.height * scale).toInt().coerceAtLeast(1), true,
        )
        try {
            f.outputStream().use { out ->
                if (!small.compress(Bitmap.CompressFormat.JPEG, SHOT_QUALITY, out)) throw IOException("compress()가 false 반환")
            }
        } finally {
            if (small !== bmp) small.recycle()
        }
    }

    fun savePng(context: Context, folder: String, fileName: String, bmp: Bitmap): File? {
        val d = dir(context, folder) ?: return null
        val f = File(d, fileName)
        return try {
            f.outputStream().use { out ->
                if (!bmp.compress(Bitmap.CompressFormat.PNG, 100, out)) throw IOException("compress()가 false 반환")
            }
            f
        } catch (e: IOException) {
            SrLog.e(TAG, "스크린샷 저장 실패: $folder/$fileName", e)
            null
        }
    }

    fun saveLast(context: Context, r: LastResult) {
        val json = JSONObject()
            .put("recipeId", r.recipeId).put("success", r.success)
            .put("message", r.message).put("at", r.at).put("files", r.files)
        val ok = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_LAST, json.toString()).commit()
        if (!ok) SrLog.e(TAG, "마지막 실행 결과 저장 실패")
    }

    fun loadLast(context: Context): LastResult? {
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_LAST, null) ?: return null
        return try {
            val o = JSONObject(raw)
            LastResult(o.getString("recipeId"), o.getBoolean("success"), o.getString("message"), o.getLong("at"), o.optString("files"))
        } catch (e: Exception) {
            SrLog.e(TAG, "마지막 실행 결과 파싱 실패: $raw", e)
            null
        }
    }

    /** runs/ 정리 ([RUNS_KEEP_DAYS]일·[RUNS_MAX]개). 지운 파일 수 */
    fun pruneRuns(context: Context, now: Long = System.currentTimeMillis()): Int {
        val d = context.getExternalFilesDir(null)?.let { File(it, "runs") } ?: return 0
        return pruneRuns(d, now)
    }

    /**
     * [dir]의 기록을 시각 접두사(yyyyMMdd_HHmmss_)로 묶어 새것부터 [RUNS_MAX]묶음, [RUNS_KEEP_DAYS]일까지 남긴다.
     * 한 실행의 .txt·.jpg(.png)·_step.png는 같은 시각이라 함께 남거나 함께 지워진다. 이름 형식이 다른 파일은 건드리지 않는다
     */
    fun pruneRuns(dir: File, now: Long): Int {
        val fmt = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)
        val groups = dir.listFiles { f -> f.isFile }.orEmpty()
            .mapNotNull { f -> TS.find(f.name)?.let { it.groupValues[1] to f } }
            .groupBy({ it.first }, { it.second })
            .toSortedMap(compareByDescending { it })
        val maxAge = RUNS_KEEP_DAYS * 24L * 3600 * 1000
        var removed = 0
        groups.entries.forEachIndexed { i, (ts, files) ->
            val at = runCatching { fmt.parse(ts)!!.time }.getOrElse { files.maxOf { it.lastModified() } }
            if (i >= RUNS_MAX || now - at > maxAge) files.forEach { f ->
                if (f.delete()) removed++ else SrLog.w(TAG, "기록 정리: 지우지 못함 ${f.name}")
            }
        }
        if (removed > 0) SrLog.i(TAG, "기록 정리: ${removed}개 지움 (${RUNS_KEEP_DAYS}일·${RUNS_MAX}개 초과)")
        return removed
    }
}
