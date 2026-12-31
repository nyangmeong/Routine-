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

    data class LoadResult(val recipes: List<Machine>, val errors: List<String>, val hidden: List<String> = emptyList())

    /** 레시피 파일(상태 머신, format 3)을 읽는다. 형식이 틀리면 [RecipeFormatException] */
    fun parse(json: String, source: String): Machine {
        val o = try { JSONObject(json) } catch (e: Exception) { throw RecipeFormatException("$source: JSON이 아님 (${e.message})", e) }
        return MachineJson.parse(o, source)
    }

    fun userRecipeDir(context: Context): File? =
        context.getExternalFilesDir(null)?.let { File(it, "recipes") }

    fun loadAll(context: Context): LoadResult {
        val byId = linkedMapOf<String, Machine>()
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
                val r = parse(json, "assets/$name")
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
                    val r = parse(f.readText(), f.name)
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
        val list = byId.values.withIndex().sortedBy { (i, r) -> order[r.id] ?: (order.size + i) }.map { ScreenStore.attach(context, it.value) }
        SrLog.i(TAG, "loadAll: ${list.size}개 로드 (${list.map { it.id }}), 숨김 $hidden, 오류 ${errors.size}개")
        return LoadResult(list, errors, hidden)
    }

    fun find(context: Context, id: String): Machine? = loadAll(context).recipes.find { it.id == id }

    /** 레시피 JSON과, 사용자 폴더 파일이면 그 파일 (내장 레시피면 null). 사용자 폴더가 내장본보다 우선 */
    data class Source(val json: String, val userFile: File?)

    fun source(context: Context, id: String): Source? {
        userRecipeDir(context)?.listFiles { f -> f.isFile && f.name.endsWith(".json") }?.forEach { f ->
            val json = runCatching { f.readText() }.getOrNull() ?: return@forEach
            if (runCatching { JSONObject(json).optString("id") }.getOrNull() == id) return Source(json, f)
        }
        val names = runCatching { context.assets.list(ASSET_DIR) }.getOrNull().orEmpty().filter { it.endsWith(".json") }
        for (name in names) {
            val json = runCatching { context.assets.open("$ASSET_DIR/$name").bufferedReader().use { it.readText() } }.getOrNull() ?: continue
            if (runCatching { JSONObject(json).optString("id") }.getOrNull() == id) return Source(json, null)
        }
        return null
    }

    /** 실행할 레시피와 그 파일. [file]이 있을 때만(사용자 폴더) 배운 것을 파일에 저장한다 */
    class MachineSource(val machine: Machine, val file: File?)

    /**
     * 실행할 레시피. 사용자 폴더가 내장본보다 우선. 없거나 숨긴 레시피면 null, 형식이 틀리면 [RecipeFormatException]
     */
    fun machine(context: Context, id: String): MachineSource? {
        if (id in hidden(context)) return null
        fun of(json: String, name: String, file: File?): MachineSource? {
            val o = runCatching { JSONObject(json) }.getOrNull() ?: return null
            if (o.optString("id") != id) return null
            return MachineSource(ScreenStore.attach(context, MachineJson.parse(o, name)), file)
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

    /** 레시피 JSON을 읽고 화면 모델의 특징을 붙인다 (편집 화면) */
    fun parseWithScreens(context: Context, json: String, source: String): Machine = ScreenStore.attach(context, parse(json, source))

    /**
     * 실행이 배운 것을 쓴다 (백업 없음: 단계 구성이 아니라 기록이라서). 화면 특징은 화면 모델에, 나머지는 레시피 파일에
     */
    fun saveMachine(context: Context, file: File, m: Machine): Result<Unit> = runCatching {
        val text = MachineJson.write(ScreenStore.store(context, m, ScreenModel.Mode.UPDATE).recipe)
        MachineJson.parse(text, file.name) // 다시 읽히는지 확인하고 쓴다
        file.writeText(text)
        SrLog.i(TAG, "saveMachine: ${m.id} → ${file.name}")
    }

    fun isBuiltIn(context: Context, id: String): Boolean {
        val names = runCatching { context.assets.list(ASSET_DIR) }.getOrNull().orEmpty().filter { it.endsWith(".json") }
        return names.any { name ->
            runCatching { JSONObject(context.assets.open("$ASSET_DIR/$name").bufferedReader().use { it.readText() }).optString("id") }.getOrNull() == id
        }
    }

    /**
     * 레시피 JSON을 사용자 폴더에 저장한다. 형식을 먼저 검증하고, 기존 사용자 파일은 recipes/backup/에 남긴다.
     * 내장 레시피면 같은 id로 새 파일을 만들어 덮어쓴다. 숨겨 둔 id면 다시 보이게 한다.
     * [backup]이 false면 백업 없이 덮어쓴다 (편집 화면의 자동 저장: 편집을 시작할 때 한 번만 백업)
     */
    fun save(context: Context, id: String, json: String, backup: Boolean = true): File {
        val parsed = parse(json, "저장할 레시피 $id")
        require(parsed.id == id) { "레시피 id를 바꿀 수 없음 ($id → ${parsed.id})" }
        // 화면 조건·특징은 앱별 화면 모델로, 레시피 파일에는 상태 이름·끝 표시·전이만
        val stored = ScreenStore.store(context, parsed, ScreenModel.Mode.UPDATE).recipe
        val dir = userRecipeDir(context) ?: throw IOException("외부 저장소를 쓸 수 없음")
        dir.mkdirs()
        val existing = source(context, id)?.userFile
        if (backup) existing?.let { backup(dir, id, it) }
        val file = existing ?: File(dir, "$id.json")
        file.writeText(MachineJson.write(stored))
        setHidden(context, id, false)
        SrLog.i(TAG, "save: $id → ${file.absolutePath}")
        ShortcutPublisher.publish(context, loadAll(context).recipes)
        return file
    }

    /** 예전 버전이 만든 경로 파일(files/graphs/, files/paths/)을 지운다 */
    fun removeOldGraphFiles(context: Context) {
        val base = context.getExternalFilesDir(null) ?: return
        for (name in listOf("graphs", "paths")) {
            val d = java.io.File(base, name)
            if (d.exists() && d.deleteRecursively()) SrLog.i(TAG, "예전 상태 머신 파일 지움: $name/")
        }
    }

    /**
     * 레시피를 지운다. 사용자 파일은 recipes/backup/으로 옮긴다(실수해도 되살릴 수 있게).
     * 내장 레시피는 파일을 지울 수 없으므로 숨긴다. 결과 설명을 돌려준다.
     */
    /**
     * 내장 레시피를 덮어쓴 사용자 사본만 휴지통(backup/)으로 옮겨 내장본을 다시 쓰게 한다.
     * [delete]와 달리 내장본을 숨기지 않아 바로가기(모드 및 루틴에 넣은 것)는 그대로다
     */
    fun restoreBuiltIn(context: Context, id: String): String {
        if (!isBuiltIn(context, id)) throw IOException("내장 레시피가 아님: $id")
        val dir = userRecipeDir(context) ?: throw IOException("사용자 레시피 폴더를 열 수 없음")
        val userFile = source(context, id)?.userFile ?: throw IOException("덮어쓴 사본이 없음: $id")
        backup(dir, id, userFile)
        if (!userFile.delete()) throw IOException("파일을 지우지 못함: ${userFile.absolutePath}")
        SrLog.i(TAG, "restoreBuiltIn: $id — 사본을 backup/에 옮기고 내장본 사용")
        ShortcutPublisher.publish(context, loadAll(context).recipes)
        return "사본은 recipes/backup/에 옮겨 둠 (${BACKUP_KEEP_DAYS}일 보관)"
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
    data class Backup(val file: File, val id: String, val name: String, val transitions: Int, val at: Long, val deleted: Boolean)

    /** recipes/backup/의 백업들 (새것부터). 읽을 수 없는 파일은 건너뛰고 로그 */
    fun listBackups(context: Context): List<Backup> {
        val bdir = userRecipeDir(context)?.let { File(it, "backup") } ?: return emptyList()
        val live = loadAll(context).let { r -> r.recipes.map { it.id }.toSet() + r.hidden }
        return bdir.listFiles { f -> f.isFile && f.name.endsWith(".json") }.orEmpty().mapNotNull { f ->
            runCatching {
                val o = org.json.JSONObject(f.readText())
                val id = o.getString("id")
                val n = o.optJSONArray("transitions")?.length() ?: 0
                Backup(f, id, o.optString("name", id), n, f.lastModified(), id !in live)
            }.onFailure { SrLog.w(TAG, "백업 읽기 실패: ${f.name} — ${it.message}") }.getOrNull()
        }.sortedByDescending { it.at }
    }

    /**
     * 백업을 되살린다: 같은 id의 지금 파일은 백업으로 남기고(바꿔치기), 되살린 백업 파일은 휴지통에서 뺀다.
     * 되살린 레시피 id를 돌려준다
     */
    fun restoreBackup(context: Context, file: File): String {
        val json = file.readText()
        val r = parse(json, file.name)
        save(context, r.id, json)
        if (!file.delete()) SrLog.w(TAG, "되살린 백업을 지우지 못함: ${file.name}")
        SrLog.i(TAG, "백업 되살림: ${file.name} → ${r.id}")
        return r.id
    }

    fun deleteBackups(context: Context, files: List<File>): Int {
        val n = files.count { it.delete() }
        SrLog.i(TAG, "백업 영구 삭제: $n/${files.size}개")
        pruneScreens(context)
        return n
    }

    /**
     * 화면 조건이 아직 레시피 안에 있는 사용자 레시피(예전 파일, 앱 밖에서 넣은 파일)를 화면 모델로 옮기고,
     * 내장 레시피의 화면을 화면 모델에 씨앗으로 넣는다(녹화가 같은 화면을 같은 이름으로 쓰게). 바뀐 파일만 쓴다(백업 후).
     * 한 레시피가 실패하면 그것만 건너뛰고 로그, 끝에 모아서 예외
     */
    fun migrateScreens(context: Context) {
        val failed = mutableListOf<String>()
        val dir = userRecipeDir(context)
        for (f in dir?.listFiles { f -> f.isFile && f.name.endsWith(".json") }.orEmpty().sortedBy { it.name }) {
            try {
                val text = f.readText()
                val raw = parse(text, f.name)
                if (raw.allStates.none { it.conds.copy(app = null) != StateConds() || it.sig != null }) continue
                val next = MachineJson.write(ScreenStore.store(context, ScreenStore.attach(context, raw), ScreenModel.Mode.UPDATE).recipe)
                if (next == text) continue
                backup(dir!!, raw.id, f)
                f.writeText(next)
                SrLog.i(TAG, "화면 조건을 화면 모델로 옮김: ${f.name}")
            } catch (e: RecipeFormatException) {
                SrLog.w(TAG, "화면 모델로 옮기기 건너뜀(형식 오류): ${f.name} — ${e.message}")
            } catch (e: Exception) {
                SrLog.e(TAG, "화면 모델로 옮기기 실패: ${f.name}", e)
                failed += "${f.name}: ${e.message}"
            }
        }
        val names = runCatching { context.assets.list(ASSET_DIR) }.getOrNull().orEmpty().filter { it.endsWith(".json") }
        for (name in names) {
            try {
                val m = parse(context.assets.open("$ASSET_DIR/$name").bufferedReader().use { it.readText() }, "assets/$name")
                ScreenStore.store(context, ScreenStore.attach(context, m), ScreenModel.Mode.SEED)
            } catch (e: Exception) {
                SrLog.e(TAG, "내장 레시피 화면 씨앗 실패: $name", e)
                failed += "assets/$name: ${e.message}"
            }
        }
        if (failed.isNotEmpty()) throw IOException("화면 모델로 옮기지 못함: " + failed.joinToString("; "))
        // 모든 레시피를 옮겼으니 예전 형식의 특징은 더 쓸 데가 없다
        ScreenStore.dropLegacy(context)
    }

    /**
     * 상태 이름 바꾸기. 화면 모델이 맡은 화면이면 화면 이름을 바꾸고, 그 화면을 쓰는 다른 사용자 레시피의 상태 이름도 바꾼다
     * (같은 화면은 어느 레시피에서나 같은 이름). 내장 레시피는 앱에 든 파일이라 조건으로 다시 맞춘다.
     * 다른 레시피에서도 바꾼 이름 목록을 돌려준다
     */
    fun renameState(context: Context, id: String, path: String, newName: String): List<String> {
        val src = machine(context, id) ?: throw IOException("레시피 '$id'를 찾지 못함")
        val m = src.machine
        val s = m.state(path) ?: throw IOException("상태 '$path' 없음")
        val next = MachineEdit.rename(m, path, newName).getOrThrow()
        val newPath = s.parentPath?.let { "$it/${newName.trim()}" } ?: newName.trim()
        val others = mutableListOf<String>()
        val app = ScreenModel.appOf(m, s)
        val model = app?.let { ScreenStore.load(context, it) }
        if (app != null && ScreenModel.isShared(model, path)) {
            val users = ScreenModel.usersOf(model!!, path) - id
            ScreenStore.rename(context, app, path, newPath)
            val dir = userRecipeDir(context)
            for (f in dir?.listFiles { f -> f.isFile && f.name.endsWith(".json") }.orEmpty()) {
                val raw = runCatching { parse(f.readText(), f.name) }.getOrNull() ?: continue
                if (raw.id !in users || raw.state(path) == null) continue
                val renamed = MachineEdit.rename(raw, path, newName).getOrElse { throw IOException("'${raw.name}'의 상태 이름을 바꾸지 못함: ${it.message}") }
                backup(dir!!, raw.id, f)
                f.writeText(MachineJson.write(renamed))
                others += raw.name
            }
        }
        save(context, id, MachineJson.write(next), backup = true)
        SrLog.i(TAG, "상태 이름 바꿈: $id '$path' → '$newPath'" + if (others.isNotEmpty()) " (함께: $others)" else "")
        return others
    }

    /**
     * 완전히 지운 레시피(목록·숨긴 내장·휴지통 어디에도 없음)의 흔적을 화면 모델에서 빼고, 그 레시피의 그림 폴더(`img/<id>`)를 지운다.
     * 읽지 못한 레시피·백업이 있으면 그 id를 몰라 흔적을 잘못 지울 수 있으므로 건너뛴다.
     * 앱을 열 때와 휴지통에서 영구 삭제할 때 부른다. 실패는 예외(부른 쪽이 알림)
     */
    fun pruneScreens(context: Context) {
        migrateScreens(context)
        val loaded = loadAll(context)
        if (loaded.errors.isNotEmpty()) {
            SrLog.w(TAG, "화면 모델 정리 건너뜀: 읽지 못한 레시피가 있음 (${loaded.errors.size}개)")
            return
        }
        val bdir = userRecipeDir(context)?.let { File(it, "backup") }
        val backupIds = mutableSetOf<String>()
        for (f in bdir?.listFiles { f -> f.isFile && f.name.endsWith(".json") }.orEmpty()) {
            val id = runCatching { org.json.JSONObject(f.readText()).getString("id") }.getOrNull()
            if (id == null) {
                SrLog.w(TAG, "화면 모델 정리 건너뜀: 백업을 읽지 못함 ${f.name}")
                return
            }
            backupIds += id
        }
        val keep = loaded.recipes.map { it.id }.toSet() + loaded.hidden + backupIds
        ScreenStore.forget(context, keep)
        val img = userRecipeDir(context)?.let { File(it, "img") }
        for (d in img?.listFiles { f -> f.isDirectory && f.name !in keep }.orEmpty()) {
            if (d.deleteRecursively()) SrLog.i(TAG, "지운 레시피의 그림 폴더를 지움: img/${d.name}")
            else throw IOException("그림 폴더를 지우지 못함: ${d.absolutePath}")
        }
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
