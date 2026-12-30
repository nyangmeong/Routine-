package io.nyangmeong.smartroutine.recipe

import android.content.Context
import io.nyangmeong.smartroutine.SrLog
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 화면 모델 파일: files/screens/<앱 패키지>.json ([ScreenModel]). 같은 앱의 레시피들이 함께 쓴다.
 * 앞으로 화면 사진·트리 표본도 files/screens/<앱 패키지>/ 아래에 둔다.
 */
object ScreenStore {
    private const val TAG = "Screens"
    private val lock = Any()

    fun dir(context: Context): File? = context.getExternalFilesDir(null)?.let { File(it, "screens") }

    private fun file(context: Context, pkg: String): File? = dir(context)?.let { File(it, "$pkg.json") }

    /** 앱의 화면 모델. 없으면 null, 읽지 못하면 로그를 남기고 null (레시피 안의 예전 특징으로 돈다) */
    fun load(context: Context, pkg: String): AppScreens? = synchronized(lock) {
        val f = file(context, pkg)?.takeIf { it.isFile } ?: return null
        return try {
            val warns = mutableListOf<String>()
            ScreenModel.parse(JSONObject(f.readText()), warns).also {
                if (warns.isNotEmpty()) SrLog.w(TAG, "화면 모델 $pkg: $warns")
            }
        } catch (e: Exception) {
            SrLog.e(TAG, "화면 모델 읽기 실패: ${f.absolutePath}", e)
            null
        }
    }

    /** 레시피에 화면 모델의 특징을 붙인다 */
    fun attach(context: Context, m: Machine): Machine = ScreenModel.attach(m) { load(context, it) }

    /**
     * 없는 레시피의 흔적을 모든 앱의 화면 모델에서 뺀다([ScreenModel.forget]). 고친 파일마다 "앱: 화면 N개 → M개".
     * 쓰기에 실패하면 예외(부른 쪽이 알림)
     */
    fun forget(context: Context, keep: Set<String>): List<String> = synchronized(lock) {
        val d = dir(context)?.takeIf { it.isDirectory } ?: return emptyList()
        val done = mutableListOf<String>()
        for (f in d.listFiles { f -> f.isFile && f.name.endsWith(".json") }.orEmpty().sortedBy { it.name }) {
            val pkg = f.name.removeSuffix(".json")
            val a = load(context, pkg) ?: continue
            val b = ScreenModel.forget(a, keep) ?: continue
            write(d, b)
            done += "$pkg: 화면 ${a.screens.size}개 → ${b.screens.size}개"
        }
        if (done.isNotEmpty()) SrLog.i(TAG, "화면 모델에서 없는 레시피의 흔적을 뺌: $done")
        return done
    }

    private fun write(d: File, a: AppScreens) {
        val f = File(d, "${a.pkg}.json")
        val tmp = File(d, "${a.pkg}.json.tmp")
        tmp.writeText(ScreenModel.toJson(a).toString(1) + "\n")
        if (!tmp.renameTo(f)) {
            f.delete()
            if (!tmp.renameTo(f)) throw java.io.IOException("화면 모델 저장 실패: $f")
        }
    }

    /**
     * 레시피의 특징을 화면 모델에 반영한다. 바뀐 앱 목록. 쓰기에 실패하면 예외(부른 쪽이 알림)
     */
    fun absorb(context: Context, m: Machine, mode: ScreenModel.Mode): List<String> = synchronized(lock) {
        val today = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
        val changed = ScreenModel.absorb(m, { load(context, it) }, mode, today)
        if (changed.isEmpty()) return emptyList()
        val d = dir(context) ?: throw java.io.IOException("외부 저장소를 쓸 수 없음")
        if (!d.exists() && !d.mkdirs()) throw java.io.IOException("폴더를 만들 수 없음: $d")
        for (a in changed) write(d, a)
        SrLog.i(TAG, "화면 모델 반영 ($mode): ${m.id} → ${changed.joinToString { "${it.pkg} 화면 ${it.screens.size}개" }}")
        return changed.map { it.pkg }
    }
}
