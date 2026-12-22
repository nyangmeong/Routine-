package io.nyangmeong.smartroutine.ai

import android.content.Context
import io.nyangmeong.smartroutine.SrLog
import io.nyangmeong.smartroutine.recipe.RecipeRepository
import io.nyangmeong.smartroutine.recipe.Selector
import org.json.JSONArray
import org.json.JSONObject

/**
 * AI 복구로 알게 된 것을 레시피 파일에 반영한다.
 * - 실행이 **성공했을 때만** 반영한다 (중간에 실패한 실행의 추측은 저장하지 않음)
 * - 고치기 전 파일은 recipes/backup/에 남긴다 (사용자 폴더의 하위 폴더라 레시피로 읽히지 않음)
 * - 내장 레시피면 사용자 폴더에 같은 id로 저장해서 덮어쓴다
 *
 * [path]는 단계 위치: [2]는 3번째 단계, [1, 0]은 2번째 단계(ifSeen) 안의 1번째 단계.
 */
sealed class Improvement {
    abstract val path: List<Int>
    abstract val summary: String

    /** 단계의 찾기 조건을 [target]으로 바꾼다 (글자가 바뀐 버튼) */
    data class UpdateTarget(override val path: List<Int>, val target: Selector, override val summary: String) : Improvement()

    /** 단계 앞에 "[label]이 보이면 누르기" 블록을 넣는다 (가끔 끼어드는 팝업) */
    data class InsertDismiss(override val path: List<Int>, val label: String, override val summary: String) : Improvement()
}

object RecipeImprover {
    private const val TAG = "Improver"

    /** 성공하면 사용자에게 보여줄 요약, 실패하면 예외 */
    fun apply(context: Context, recipeId: String, items: List<Improvement>): Result<String> = runCatching {
        val src = RecipeRepository.source(context, recipeId) ?: error("레시피 '$recipeId' 원본을 찾지 못함")
        val root = JSONObject(src.json)
        val dismissLabels = HashSet<String>()
        // 뒤쪽 단계부터 고쳐야 앞에 블록을 끼워 넣어도 다른 경로가 밀리지 않는다.
        // 같은 단계면 조건 변경을 먼저, 블록 삽입을 나중에.
        val ordered = items.sortedWith(
            compareByDescending<Improvement> { it.path.joinToString(".") { i -> "%04d".format(i) } }
                .thenBy { if (it is Improvement.UpdateTarget) 0 else 1 }
        )
        val applied = mutableListOf<String>()
        for (imp in ordered) {
            val (arr, idx) = locate(root.getJSONArray("steps"), imp.path)
            when (imp) {
                is Improvement.UpdateTarget -> {
                    arr.getJSONObject(idx).put("target", imp.target.toJson())
                    applied += imp.summary
                }
                is Improvement.InsertDismiss -> {
                    if (!dismissLabels.add(imp.label)) continue
                    val target = Selector(textAny = listOf(imp.label)).toJson()
                    val block = JSONObject()
                        .put("action", "ifSeen")
                        .put("target", target)
                        .put("timeoutMs", 1500)
                        .put("note", "AI가 추가: 가끔 끼어드는 화면 닫기")
                        .put("steps", JSONArray().put(JSONObject().put("action", "tap").put("target", target).put("settleMs", 1500)))
                    insert(arr, idx, block)
                    applied += imp.summary
                }
            }
        }
        val out = root.toString(2)

        val file = RecipeRepository.save(context, recipeId, out)
        SrLog.i(TAG, "레시피 개선 저장: ${file.absolutePath} — $applied")
        applied.joinToString("\n")
    }

    /** [path]가 가리키는 단계의 (그 단계가 들어 있는 배열, 배열 안 위치) */
    private fun locate(steps: JSONArray, path: List<Int>): Pair<JSONArray, Int> {
        var arr = steps
        for (i in 0 until path.size - 1) arr = arr.getJSONObject(path[i]).getJSONArray("steps")
        val idx = path.last()
        require(idx in 0 until arr.length()) { "단계 위치 ${path.map { it + 1 }}가 레시피에 없음 (레시피가 실행 중에 바뀌었나?)" }
        return arr to idx
    }

    private fun insert(arr: JSONArray, at: Int, value: JSONObject) {
        for (i in arr.length() downTo at + 1) arr.put(i, arr.get(i - 1))
        arr.put(at, value)
    }
}
