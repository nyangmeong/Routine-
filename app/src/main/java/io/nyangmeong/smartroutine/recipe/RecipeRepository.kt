package io.nyangmeong.smartroutine.recipe

import android.content.Context
import io.nyangmeong.smartroutine.SrLog
import java.io.File
import java.io.IOException

/**
 * 레시피를 두 곳에서 읽는다.
 *  1) 앱에 내장된 assets/recipes/ 폴더의 .json 파일
 *  2) 사용자 폴더 /sdcard/Android/data/io.nyangmeong.smartroutine/files/recipes/ 폴더의 .json 파일
 *     → PC에서 adb push로 레시피를 고치거나 추가할 수 있다. 같은 id면 이쪽이 내장본을 덮어쓴다.
 *
 * 형식이 틀린 파일은 건너뛰고 [LoadResult.errors]에 담아 화면에 보여준다.
 */
object RecipeRepository {
    private const val TAG = "RecipeRepo"
    private const val ASSET_DIR = "recipes"

    data class LoadResult(val recipes: List<Recipe>, val errors: List<String>)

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

        SrLog.i(TAG, "loadAll: ${byId.size}개 로드 (${byId.keys}), 오류 ${errors.size}개")
        return LoadResult(byId.values.toList(), errors)
    }

    fun find(context: Context, id: String): Recipe? = loadAll(context).recipes.find { it.id == id }
}
