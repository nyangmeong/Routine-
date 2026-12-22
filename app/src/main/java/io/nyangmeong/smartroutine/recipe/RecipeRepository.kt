package io.nyangmeong.smartroutine.recipe

import android.content.Context
import io.nyangmeong.smartroutine.SrLog
import io.nyangmeong.smartroutine.entry.ShortcutPublisher
import io.nyangmeong.smartroutine.runner.RunStorage
import java.io.File
import java.io.IOException

/**
 * 레시피를 두 곳에서 읽는다.
 *  1) 앱에 내장된 assets/recipes/ 폴더의 .json 파일
 *  2) 사용자 폴더 /sdcard/Android/data/io.nyangmeong.smartroutine/files/recipes/ 폴더의 .json 파일
 *     → PC에서 adb push로 레시피를 고치거나 추가할 수 있다. 같은 id면 이쪽이 내장본을 덮어쓴다.
 *
 * 형식이 틀린 파일은 건너뛰고 [LoadResult.errors]에 담아 화면에 보여준다.
 * 내장 레시피는 지울 수 없으므로 "숨김" 목록(설정 "recipes")에 넣어 목록에서 뺀다.
 */
object RecipeRepository {
    private const val TAG = "RecipeRepo"
    private const val ASSET_DIR = "recipes"

    private const val PREFS = "recipes"
    private const val KEY_HIDDEN = "hidden"

    data class LoadResult(val recipes: List<Recipe>, val errors: List<String>, val hidden: List<String> = emptyList())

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
                val r = RecipeParser.parse(json, "assets/$name")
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
            dir.listFiles { f -> f.isFile && f.name.endsWith(".json") }?.forEach { f ->
                try {
                    val r = RecipeParser.parse(f.readText(), f.name)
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
        SrLog.i(TAG, "loadAll: ${byId.size}개 로드 (${byId.keys}), 숨김 $hidden, 오류 ${errors.size}개")
        return LoadResult(byId.values.toList(), errors, hidden)
    }

    fun find(context: Context, id: String): Recipe? = loadAll(context).recipes.find { it.id == id }

    /** 레시피 원본 JSON과, 사용자 폴더 파일이면 그 파일 (내장 레시피면 null). 사용자 폴더가 내장본보다 우선 */
    data class Source(val json: String, val userFile: File?)

    fun source(context: Context, id: String): Source? {
        userRecipeDir(context)?.listFiles { f -> f.isFile && f.name.endsWith(".json") }?.forEach { f ->
            val json = runCatching { f.readText() }.getOrNull() ?: return@forEach
            if (runCatching { RecipeParser.parse(json, f.name).id }.getOrNull() == id) return Source(json, f)
        }
        val names = runCatching { context.assets.list(ASSET_DIR) }.getOrNull().orEmpty().filter { it.endsWith(".json") }
        for (name in names) {
            val json = runCatching { context.assets.open("$ASSET_DIR/$name").bufferedReader().use { it.readText() } }.getOrNull() ?: continue
            if (runCatching { RecipeParser.parse(json, name).id }.getOrNull() == id) return Source(json, null)
        }
        return null
    }

    fun isBuiltIn(context: Context, id: String): Boolean {
        val names = runCatching { context.assets.list(ASSET_DIR) }.getOrNull().orEmpty().filter { it.endsWith(".json") }
        return names.any { name ->
            runCatching { RecipeParser.parse(context.assets.open("$ASSET_DIR/$name").bufferedReader().use { it.readText() }, name).id }.getOrNull() == id
        }
    }

    /**
     * 레시피 JSON을 사용자 폴더에 저장한다. 형식을 먼저 검증하고, 기존 사용자 파일은 recipes/backup/에 남긴다.
     * 내장 레시피면 같은 id로 새 파일을 만들어 덮어쓴다. 숨겨 둔 id면 다시 보이게 한다.
     */
    fun save(context: Context, id: String, json: String): File {
        val parsed = RecipeParser.parse(json, "저장할 레시피 $id")
        require(parsed.id == id) { "레시피 id를 바꿀 수 없음 ($id → ${parsed.id})" }
        val dir = userRecipeDir(context) ?: throw IOException("외부 저장소를 쓸 수 없음")
        dir.mkdirs()
        val existing = source(context, id)?.userFile
        existing?.let { backup(dir, id, it) }
        val file = existing ?: File(dir, "$id.json")
        file.writeText(json)
        setHidden(context, id, false)
        SrLog.i(TAG, "save: $id → ${file.absolutePath}")
        ShortcutPublisher.publish(context, loadAll(context).recipes)
        return file
    }

    /**
     * 레시피를 지운다. 사용자 파일은 recipes/backup/으로 옮긴다(실수해도 되살릴 수 있게).
     * 내장 레시피는 파일을 지울 수 없으므로 숨긴다. 결과 설명을 돌려준다.
     */
    fun delete(context: Context, id: String): String {
        val dir = userRecipeDir(context)
        val userFile = source(context, id)?.userFile
        val builtIn = isBuiltIn(context, id)
        val parts = mutableListOf<String>()
        if (userFile != null && dir != null) {
            backup(dir, id, userFile)
            if (!userFile.delete()) throw IOException("파일을 지우지 못함: ${userFile.absolutePath}")
            parts += "파일은 recipes/backup/에 옮겨 둠"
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

    fun hidden(context: Context): Set<String> =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getStringSet(KEY_HIDDEN, emptySet()).orEmpty()

    fun unhideAll(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().remove(KEY_HIDDEN).apply()
        SrLog.i(TAG, "숨긴 내장 레시피 모두 다시 보이기")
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
    }
}
