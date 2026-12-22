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
}
