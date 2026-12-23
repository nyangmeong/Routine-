package io.nyangmeong.smartroutine.recipe

import android.content.Context
import io.nyangmeong.smartroutine.SrLog
import io.nyangmeong.smartroutine.entry.ShortcutPublisher
import io.nyangmeong.smartroutine.runner.RunStorage
import java.io.File
import java.io.IOException
import org.json.JSONObject

/**
 * 레시피를 두 곳에서 읽는다.
 *  1) 앱에 내장된 assets/recipes/ 폴더의 .json 파일
 *  2) 사용자 폴더 /sdcard/Android/data/io.nyangmeong.smartroutine/files/recipes/ 폴더의 .json 파일
 *     → PC에서 adb push로 레시피를 고치거나 추가할 수 있다. 같은 id면 이쪽이 내장본을 덮어쓴다.
 *
 * 형식이 틀린 파일은 건너뛰고 [LoadResult.errors]에 담아 화면에 보여준다.
 * 내장 레시피는 지울 수 없으므로 "숨김" 목록(설정 "recipes")에 넣어 목록에서 뺀다.
 *
 * recipes/backup/ (고치기 전 파일, 지운 레시피)만 [BACKUP_KEEP_DAYS]일·[BACKUP_MAX_BYTES]까지 둔다.
 * 지우지 않은 레시피 파일은 기한 없이 그대로 있다.
 */
object RecipeRepository {
    private const val TAG = "RecipeRepo"
    private const val ASSET_DIR = "recipes"

    private const val PREFS = "recipes"
    private const val KEY_HIDDEN = "hidden"
    private const val KEY_ORDER = "order"

    const val BACKUP_KEEP_DAYS = 30
    const val BACKUP_MAX_BYTES = 2L * 1024 * 1024

    data class LoadResult(val recipes: List<Recipe>, val errors: List<String>, val hidden: List<String> = emptyList())

    /**
     * v2·v3 어느 형식이든 읽는다. v3면 [Recipe.machine]에 상태 머신을 담고 단계는 비운다.
     * 형식이 틀리면 [RecipeFormatException]
     */
    fun parseAny(json: String, source: String): Recipe {
        val o = try { JSONObject(json) } catch (e: Exception) { throw RecipeFormatException("$source: JSON이 아님 (${e.message})", e) }
        if (!MachineJson.isV3(o)) return RecipeParser.parse(json, source)
        val m = MachineJson.parse(o, source)
        return Recipe(m.id, m.name, m.goal, emptyList(), m.notify, m.ai, machine = m)
    }

    fun userRecipeDir(context: Context): File? =
        context.getExternalFilesDir(null)?.let { File(it, "recipes") }

    fun loadAll(context: Context): LoadResult {
        val byId = linkedMapOf<String, Recipe>()
        val errors = mutableListOf<String>()

        val assetFiles = try {
            context.assets.list(ASSET_DIR)?.filter { it.endsWith(".json") }.orEmpty()
        } catch (e: IOException) {
            SrLog.e(TAG, "assets/$ASSET_DIR 목록 읽기 실패", e)
            errors += "내장 레시피 목록을 읽지 못함: ${e.message}"
            emptyList()
        }
        for (name in assetFiles) {
            try {
                val json = context.assets.open("$ASSET_DIR/$name").bufferedReader().use { it.readText() }
                val r = parseAny(json, "assets/$name")
                byId[r.id] = r
            } catch (e: Exception) {
                SrLog.e(TAG, "내장 레시피 로드 실패: $name", e)
                errors += e.message ?: "assets/$name 로드 실패"
            }
        }

        val dir = userRecipeDir(context)
        if (dir == null) {
            SrLog.w(TAG, "외부 저장소를 쓸 수 없어 사용자 레시피 폴더를 건너뜀")
        } else {
            if (!dir.exists() && !dir.mkdirs()) SrLog.w(TAG, "사용자 레시피 폴더 생성 실패: $dir")
            dir.listFiles { f -> f.isFile && f.name.endsWith(".json") }?.sortedBy { it.name }?.forEach { f ->
                try {
                    val r = parseAny(f.readText(), f.name)
                    if (byId.containsKey(r.id)) SrLog.i(TAG, "사용자 레시피가 내장 레시피를 덮어씀: ${r.id}")
                    byId[r.id] = r
                } catch (e: Exception) {
                    SrLog.e(TAG, "사용자 레시피 로드 실패: ${f.absolutePath}", e)
                    errors += e.message ?: "${f.name} 로드 실패"
                }
            }
        }

        val hidden = hidden(context).filter { byId.containsKey(it) }
        hidden.forEach { byId.remove(it) }
        // 사용자가 끌어서 정한 순서. 순서에 없는 레시피(새로 녹화한 것 등)는 뒤에
        val order = order(context).withIndex().associate { (i, id) -> id to i }
        val list = byId.values.withIndex().sortedBy { (i, r) -> order[r.id] ?: (order.size + i) }.map { it.value }
        SrLog.i(TAG, "loadAll: ${list.size}개 로드 (${list.map { it.id }}), 숨김 $hidden, 오류 ${errors.size}개")
        return LoadResult(list, errors, hidden)
    }

    fun find(context: Context, id: String): Recipe? = loadAll(context).recipes.find { it.id == id }

    /**
     * 레시피 JSON과, 사용자 폴더 파일이면 그 파일 (내장 레시피면 null). 사용자 폴더가 내장본보다 우선.
     * [json]은 화면 참조를 펼친 형태(RecipeJson.read)라 단계마다 screen 객체가 있다
     */
    data class Source(val json: String, val userFile: File?)

    fun source(context: Context, id: String): Source? {
        userRecipeDir(context)?.listFiles { f -> f.isFile && f.name.endsWith(".json") }?.forEach { f ->
            val json = runCatching { f.readText() }.getOrNull() ?: return@forEach
            if (runCatching { parseAny(json, f.name).id }.getOrNull() == id) return Source(RecipeJson.read(json).toString(), f)
        }
        val names = runCatching { context.assets.list(ASSET_DIR) }.getOrNull().orEmpty().filter { it.endsWith(".json") }
        for (name in names) {
            val json = runCatching { context.assets.open("$ASSET_DIR/$name").bufferedReader().use { it.readText() } }.getOrNull() ?: continue
            if (runCatching { parseAny(json, name).id }.getOrNull() == id) return Source(RecipeJson.read(json).toString(), null)
        }
        return null
    }

    /** 상태 머신으로 실행할 레시피와 그 출처. [file]이 있고 [isV3]일 때만 배운 것을 파일에 저장한다 */
    class MachineSource(val machine: Machine, val notes: List<String>, val file: File?, val isV3: Boolean)

    /**
     * 상태 머신(v3)으로 실행할 레시피. v3 파일이면 그대로, v2면 바꿔서 (파일은 그대로 둠).
     * 사용자 폴더가 내장본보다 우선. 없거나 숨긴 레시피면 null, 형식이 틀리면 [RecipeFormatException]
     */
    fun machine(context: Context, id: String): MachineSource? {
        if (id in hidden(context)) return null
        fun of(json: String, name: String, file: File?): MachineSource? {
            val o = runCatching { JSONObject(json) }.getOrNull() ?: return null
            if (o.optString("id") != id) return null
            if (MachineJson.isV3(o)) return MachineSource(MachineJson.parse(o, name), emptyList(), file, true)
            val r = V2ToV3.convert(o)
            return MachineSource(r.machine, r.notes, file, false)
        }
        userRecipeDir(context)?.listFiles { f -> f.isFile && f.name.endsWith(".json") }?.sortedBy { it.name }?.forEach { f ->
            runCatching { f.readText() }.getOrNull()?.let { of(it, f.name, f) }?.let { return it }
        }
        val names = runCatching { context.assets.list(ASSET_DIR) }.getOrNull().orEmpty().filter { it.endsWith(".json") }
        for (name in names) {
            val json = runCatching { context.assets.open("$ASSET_DIR/$name").bufferedReader().use { it.readText() } }.getOrNull() ?: continue
            of(json, name, null)?.let { return it }
        }
        return null
    }

    /** 실행이 배운 것을 v3 파일에 쓴다 (백업 없음: 명세 5.5 사용 기록과 같은 기준) */
    fun saveMachine(file: File, m: Machine): Result<Unit> = runCatching {
        val text = MachineJson.write(m)
        MachineJson.parse(text, file.name) // 다시 읽히는지 확인하고 쓴다
        file.writeText(text)
        SrLog.i(TAG, "saveMachine: ${m.id} → ${file.name}")
    }

    fun isBuiltIn(context: Context, id: String): Boolean {
        val names = runCatching { context.assets.list(ASSET_DIR) }.getOrNull().orEmpty().filter { it.endsWith(".json") }
        return names.any { name ->
            runCatching { parseAny(context.assets.open("$ASSET_DIR/$name").bufferedReader().use { it.readText() }, name).id }.getOrNull() == id
        }
    }

    /**
     * 레시피 JSON을 사용자 폴더에 저장한다. 형식을 먼저 검증하고, 기존 사용자 파일은 recipes/backup/에 남긴다.
     * 내장 레시피면 같은 id로 새 파일을 만들어 덮어쓴다. 숨겨 둔 id면 다시 보이게 한다.
     * [backup]이 false면 백업 없이 덮어쓴다 (편집 화면의 자동 저장: 편집을 시작할 때 한 번만 백업)
     */
    fun save(context: Context, id: String, json: String, backup: Boolean = true): File {
        val parsed = parseAny(json, "저장할 레시피 $id")
        require(parsed.id == id) { "레시피 id를 바꿀 수 없음 ($id → ${parsed.id})" }
        val dir = userRecipeDir(context) ?: throw IOException("외부 저장소를 쓸 수 없음")
        dir.mkdirs()
        val existing = source(context, id)?.userFile
        if (backup) existing?.let { backup(dir, id, it) }
        val file = existing ?: File(dir, "$id.json")
        file.writeText(RecipeJson.write(JSONObject(json)))
        setHidden(context, id, false)
        SrLog.i(TAG, "save: $id → ${file.absolutePath}")
        ShortcutPublisher.publish(context, loadAll(context).recipes)
        return file
    }

    /**
     * 레시피를 지운다. 사용자 파일은 recipes/backup/으로 옮긴다(실수해도 되살릴 수 있게).
     * 내장 레시피는 파일을 지울 수 없으므로 숨긴다. 결과 설명을 돌려준다.
     */
    /**
     * 예전 상태 머신 파일(files/graphs/, files/paths/)을 지운다. 이제 상태 머신은 레시피 JSON의 단계 화면에서 그린다.
     * 성공한 실행이 단계 화면을 다시 적으므로 옮기지 않는다
     */
    fun removeOldGraphFiles(context: Context) {
        val base = context.getExternalFilesDir(null) ?: return
        for (name in listOf("graphs", "paths")) {
            val d = java.io.File(base, name)
            if (d.exists() && d.deleteRecursively()) SrLog.i(TAG, "예전 상태 머신 파일 지움: $name/")
        }
    }

    fun delete(context: Context, id: String): String {
        val dir = userRecipeDir(context)
        val userFile = source(context, id)?.userFile
        val builtIn = isBuiltIn(context, id)
        val parts = mutableListOf<String>()
        if (userFile != null && dir != null) {
            backup(dir, id, userFile)
            if (!userFile.delete()) throw IOException("파일을 지우지 못함: ${userFile.absolutePath}")
            parts += "파일은 recipes/backup/에 옮겨 둠 (${BACKUP_KEEP_DAYS}일 보관)"
        }
        if (builtIn) {
            setHidden(context, id, true)
            parts += "내장 레시피라 목록에서 숨김 (메인 화면에서 다시 보이게 할 수 있음)"
        }
        if (parts.isEmpty()) throw IOException("레시피 '$id'를 찾지 못함")
        SrLog.i(TAG, "delete: $id — $parts")
        ShortcutPublisher.publish(context, loadAll(context).recipes)
        return parts.joinToString(", ")
    }

    private fun order(context: Context): List<String> =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_ORDER, null)
            ?.split('\n')?.filter { it.isNotBlank() }.orEmpty()

    /** 메인 화면 목록 순서를 저장한다 (바로가기 순서도 따라감) */
    fun setOrder(context: Context, ids: List<String>) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY_ORDER, ids.joinToString("\n")).apply()
        SrLog.i(TAG, "순서 저장: $ids")
        ShortcutPublisher.publish(context, loadAll(context).recipes)
    }

    fun hidden(context: Context): Set<String> =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getStringSet(KEY_HIDDEN, emptySet()).orEmpty()

    fun unhide(context: Context, id: String) {
        setHidden(context, id, false)
        SrLog.i(TAG, "숨긴 내장 레시피 다시 보이기: $id")
        ShortcutPublisher.publish(context, loadAll(context).recipes)
    }

    private fun setHidden(context: Context, id: String, value: Boolean) {
        val now = hidden(context)
        if ((id in now) == value) return
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putStringSet(KEY_HIDDEN, if (value) now + id else now - id).apply()
    }

    private fun backup(dir: File, id: String, file: File) {
        val backupDir = File(dir, "backup").apply { mkdirs() }
        file.copyTo(File(backupDir, "${id}_${RunStorage.timestamp()}.json"), overwrite = true)
        pruneBackups(context = null, backupDir = backupDir)
    }

    /**
     * 휴지통·이전 버전에 보일 백업 하나. [deleted] = 같은 id의 레시피가 지금 없음(지운 레시피)
     */
    data class Backup(val file: File, val id: String, val name: String, val steps: Int, val at: Long, val deleted: Boolean, val v3: Boolean = false)

    /** recipes/backup/의 백업들 (새것부터). 읽을 수 없는 파일은 건너뛰고 로그 */
    fun listBackups(context: Context): List<Backup> {
        val bdir = userRecipeDir(context)?.let { File(it, "backup") } ?: return emptyList()
        val live = loadAll(context).let { r -> r.recipes.map { it.id }.toSet() + r.hidden }
        return bdir.listFiles { f -> f.isFile && f.name.endsWith(".json") }.orEmpty().mapNotNull { f ->
            runCatching {
                val o = org.json.JSONObject(f.readText())
                val id = o.getString("id")
                val v3 = MachineJson.isV3(o)
                val n = (if (v3) o.optJSONArray("transitions") else o.optJSONArray("steps"))?.length() ?: 0
                Backup(f, id, o.optString("name", id), n, f.lastModified(), id !in live, v3)
            }.onFailure { SrLog.w(TAG, "백업 읽기 실패: ${f.name} — ${it.message}") }.getOrNull()
        }.sortedByDescending { it.at }
    }

    /**
     * 백업을 되살린다: 같은 id의 지금 파일은 백업으로 남기고(바꿔치기), 되살린 백업 파일은 휴지통에서 뺀다.
     * 되살린 레시피 id를 돌려준다
     */
    fun restoreBackup(context: Context, file: File): String {
        val json = file.readText()
        val r = parseAny(json, file.name)
        save(context, r.id, json)
        if (!file.delete()) SrLog.w(TAG, "되살린 백업을 지우지 못함: ${file.name}")
        SrLog.i(TAG, "백업 되살림: ${file.name} → ${r.id}")
        return r.id
    }

    fun deleteBackups(files: List<File>): Int {
        val n = files.count { it.delete() }
        SrLog.i(TAG, "백업 영구 삭제: $n/${files.size}개")
        return n
    }

    /**
     * 백업 정리: [BACKUP_KEEP_DAYS]일 지난 것을 지우고, 합이 [BACKUP_MAX_BYTES]를 넘으면 오래된 것부터 지운다.
     * 앱을 열 때와 백업을 만들 때 부른다. 지운 개수
     */
    fun pruneBackups(context: Context?, backupDir: File? = null, now: Long = System.currentTimeMillis()): Int {
        val bdir = backupDir ?: context?.let { userRecipeDir(it) }?.let { File(it, "backup") } ?: return 0
        val files = bdir.listFiles { f -> f.isFile }?.sortedByDescending { it.lastModified() } ?: return 0
        val maxAge = BACKUP_KEEP_DAYS * 24L * 3600 * 1000
        var total = 0L
        var removed = 0
        for (f in files) {
            total += f.length()
            val old = now - f.lastModified() > maxAge
            if (old || total > BACKUP_MAX_BYTES) {
                if (f.delete()) removed++ else SrLog.w(TAG, "백업 정리: 지우지 못함 ${f.name}")
            }
        }
        if (removed > 0) SrLog.i(TAG, "백업 정리: ${removed}개 지움 (${BACKUP_KEEP_DAYS}일·${BACKUP_MAX_BYTES / 1024}KB 넘은 것)")
        return removed
    }
}
