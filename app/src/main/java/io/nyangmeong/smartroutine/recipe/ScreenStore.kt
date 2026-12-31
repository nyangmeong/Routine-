package io.nyangmeong.smartroutine.recipe

import android.content.Context
import io.nyangmeong.smartroutine.SrLog
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 화면 모델 파일: files/screens/<앱 패키지>.json ([ScreenModel]). 같은 앱의 레시피들이 함께 쓴다.
 * 화면 조건이 여기 있으므로 레시피만큼 중요하다: 고치기 전 하루 한 번 screens/backup/에 남긴다(30일).
 * 화면 표본(트리·작은 사진)은 files/screens/<앱 패키지>/ 아래 ([ScreenSamples]).
 */
object ScreenStore {
    private const val TAG = "Screens"
    private const val BACKUP_KEEP_DAYS = 30
    private val lock = Any()

    fun dir(context: Context): File? = context.getExternalFilesDir(null)?.let { File(it, "screens") }

    private fun file(context: Context, pkg: String): File? = dir(context)?.let { File(it, "$pkg.json") }

    private fun today() = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())

    /** 앱의 화면 모델. 없으면 null. 읽지 못하면 예외 (고쳐 쓰다가 남의 화면을 잃지 않게) */
    private fun loadStrict(context: Context, pkg: String): AppScreens? {
        val f = file(context, pkg)?.takeIf { it.isFile } ?: return null
        val warns = mutableListOf<String>()
        return try {
            ScreenModel.parse(JSONObject(f.readText()), warns).also { if (warns.isNotEmpty()) SrLog.w(TAG, "화면 모델 $pkg: $warns") }
        } catch (e: Exception) {
            throw IOException("화면 모델을 읽지 못함: ${f.name} (${e.message})", e)
        }
    }

    /** 앱의 화면 모델. 없거나 읽지 못하면 null (읽지 못하면 로그. 레시피에는 "화면 모델에 없음" 경고가 붙는다) */
    fun load(context: Context, pkg: String): AppScreens? = synchronized(lock) {
        try {
            loadStrict(context, pkg)
        } catch (e: IOException) {
            SrLog.e(TAG, e.message ?: "화면 모델 읽기 실패", e)
            null
        }
    }

    /** 레시피에 화면 모델의 조건·특징을 붙인다 */
    fun attach(context: Context, m: Machine): Machine = ScreenModel.attach(m) { load(context, it) }

    /**
     * 레시피를 화면 모델에 반영하고 레시피 파일에 쓸 모습을 돌려준다([ScreenModel.store]).
     * 화면 모델을 읽거나 쓰지 못하면 예외(부른 쪽이 알림)
     */
    fun store(context: Context, m: Machine, mode: ScreenModel.Mode): ScreenModel.Stored = synchronized(lock) {
        val r = ScreenModel.store(m, { loadStrict(context, it) }, mode, today())
        if (r.models.isNotEmpty()) {
            val d = dirForWrite(context)
            for (a in r.models) write(d, a)
            SrLog.i(TAG, "화면 모델 반영 ($mode): ${m.id} → ${r.models.joinToString { "${it.pkg} 화면 ${it.screens.size}개" }}")
        }
        if (r.renamed.isNotEmpty() && (r.models.isNotEmpty() || mode == ScreenModel.Mode.UPDATE)) SrLog.i(TAG, "화면 이름에 맞춤: ${m.id} ${r.renamed}")
        return r
    }

    /** 화면 이름 바꾸기 ([ScreenModel.rename]). 바뀐 모델. 앱의 화면 모델이 없으면 null */
    fun rename(context: Context, pkg: String, from: String, to: String): AppScreens? = synchronized(lock) {
        val a = loadStrict(context, pkg) ?: return null
        val b = ScreenModel.rename(a, from, to)
        write(dirForWrite(context), b)
        ScreenSamples.rename(context, pkg, from, to)
        SrLog.i(TAG, "화면 이름 바꿈: $pkg '$from' → '$to'")
        return b
    }

    /**
     * 없는 레시피의 흔적을 모든 앱의 화면 모델에서 뺀다([ScreenModel.forget]). 고친 파일마다 "앱: 화면 N개 → M개".
     * 오래된 백업도 지운다. 읽거나 쓰지 못하면 예외(부른 쪽이 알림)
     */
    fun forget(context: Context, keep: Set<String>): List<String> = synchronized(lock) {
        val d = dir(context)?.takeIf { it.isDirectory } ?: return emptyList()
        val done = mutableListOf<String>()
        for (f in d.listFiles { f -> f.isFile && f.name.endsWith(".json") }.orEmpty().sortedBy { it.name }) {
            val pkg = f.name.removeSuffix(".json")
            val a = loadStrict(context, pkg) ?: continue
            val b = ScreenModel.forget(a, keep) ?: continue
            write(d, b)
            done += "$pkg: 화면 ${a.screens.size}개 → ${b.screens.size}개"
        }
        if (done.isNotEmpty()) SrLog.i(TAG, "화면 모델에서 없는 레시피의 흔적을 뺌: $done")
        // 모델을 읽지 못하면 예외로 멈춘다(표본을 잘못 지우지 않게). 모델 파일이 없는 앱의 표본은 지움
        ScreenSamples.prune(context) { pkg -> loadStrict(context, pkg)?.screens?.keys }
        pruneBackups(d)
        return done
    }

    /** 예전 형식(조건 열쇠)의 특징을 지운다. 모든 레시피를 화면 모델로 옮긴 뒤에 부른다 */
    fun dropLegacy(context: Context): Unit = synchronized(lock) {
        val d = dir(context)?.takeIf { it.isDirectory } ?: return
        for (f in d.listFiles { f -> f.isFile && f.name.endsWith(".json") }.orEmpty()) {
            val a = loadStrict(context, f.name.removeSuffix(".json")) ?: continue
            if (a.legacy.isEmpty()) continue
            write(d, a.copy(legacy = emptyMap()))
            SrLog.i(TAG, "예전 형식 특징 ${a.legacy.size}개 지움: ${a.pkg}")
        }
    }

    private fun dirForWrite(context: Context): File {
        val d = dir(context) ?: throw IOException("외부 저장소를 쓸 수 없음")
        if (!d.exists() && !d.mkdirs()) throw IOException("폴더를 만들 수 없음: $d")
        return d
    }

    private fun write(d: File, a: AppScreens) {
        val f = File(d, "${a.pkg}.json")
        if (f.isFile) {
            val b = File(d, "backup").apply { mkdirs() }
            val day = File(b, "${a.pkg}_${today()}.json")
            if (!day.exists()) f.copyTo(day)
        }
        val tmp = File(d, "${a.pkg}.json.tmp")
        tmp.writeText(ScreenModel.toJson(a).toString(1) + "\n")
        if (!tmp.renameTo(f)) {
            f.delete()
            if (!tmp.renameTo(f)) throw IOException("화면 모델 저장 실패: $f")
        }
    }

    private fun pruneBackups(d: File) {
        val old = System.currentTimeMillis() - BACKUP_KEEP_DAYS * 24L * 3600 * 1000
        val gone = File(d, "backup").listFiles { f -> f.isFile && f.lastModified() < old }.orEmpty().count { it.delete() }
        if (gone > 0) SrLog.i(TAG, "화면 모델 백업 정리: ${gone}개 지움 (${BACKUP_KEEP_DAYS}일 지난 것)")
    }
}
