package io.nyangmeong.smartroutine.ai

import android.content.Context
import io.nyangmeong.smartroutine.SrLog
import io.nyangmeong.smartroutine.recipe.RecipeRepository
import io.nyangmeong.smartroutine.recipe.ScreenHint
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

    /**
     * 확인 단계 앞에 "[labels] 첫 글자가 보이면 차례로 누르기" 블록을 넣는다 (목표 복구: 예를 들어 월요일에만 나오는
     * 이벤트 동의 → 동의 → 출석체크하기 다시). 가끔만 필요한 길이라 조건 블록으로 넣어 평소에는 건너뛴다
     */
    data class InsertGoalBlock(
        override val path: List<Int>,
        val labels: List<String>,
        /** 누를 것마다 찾는 조건 ([Selector.stableFor]) */
        val targets: List<Selector>,
        /** 누를 때마다의 화면 (상태 머신이 이 길을 그린다) */
        val screens: List<ScreenHint?>,
        override val summary: String,
    ) : Improvement()
}

object RecipeImprover {
    private const val TAG = "Improver"

    /** 성공하면 사용자에게 보여줄 요약, 실패하면 예외 */
    fun apply(context: Context, recipeId: String, items: List<Improvement>): Result<String> = runCatching {
        val src = RecipeRepository.source(context, recipeId) ?: error("레시피 '$recipeId' 원본을 찾지 못함")
        val root = JSONObject(src.json)
        val dismissLabels = HashSet<String>()
        // 뒤쪽 단계부터 고쳐야 앞에 블록을 끼워 넣어도 다른 경로가 밀리지 않는다.
        // 같은 단계면 조건 변경을 먼저, 블록 삽입을 나중에. 같은 자리에 넣는 블록은 나중에 넣은 것이 앞에 오므로
        // 팝업 닫기를 마지막에 넣어 맨 앞에 둔다 (팝업이 길 블록의 조건을 가리지 않게)
        val ordered = items.sortedWith(
            compareByDescending<Improvement> { it.path.joinToString(".") { i -> "%04d".format(i) } }
                .thenBy { when (it) { is Improvement.UpdateTarget -> 0; is Improvement.InsertGoalBlock -> 1; is Improvement.InsertDismiss -> 2 } }
        )
        val applied = mutableListOf<String>()
        for (imp in ordered) {
            val (arr, idx) = locate(root.getJSONArray("steps"), imp.path)
            when (imp) {
                is Improvement.UpdateTarget -> {
                    arr.getJSONObject(idx).put("target", newestFirst(imp.target).toJson())
                    applied += imp.summary
                }
                is Improvement.InsertDismiss -> {
                    if (!dismissLabels.add(imp.label)) continue
                    if (hasBlock(arr, Selector(textAny = listOf(imp.label)).toJson())) continue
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
                is Improvement.InsertGoalBlock -> {
                    if (hasBlock(arr, imp.targets.first().toJson(), imp.targets.map { it.toJson() })) {
                        SrLog.i(TAG, "같은 길 블록이 이미 있어 건너뜀: ${imp.labels}")
                        continue
                    }
                    val taps = JSONArray()
                    imp.targets.forEachIndexed { k, t ->
                        taps.put(JSONObject().put("action", "tap").put("target", t.toJson()).put("settleMs", 2000)
                            // AI가 넘겨서 찾았을 수도 있으니 안 보이면 넘기며 찾는다 (보이면 바로 누름)
                            .put("scroll", true).apply {
                            imp.screens.getOrNull(k)?.let { put("screen", it.toJson()) }
                        })
                    }
                    val block = JSONObject()
                        .put("action", "ifSeen")
                        .put("target", imp.targets.first().toJson())
                        .put("timeoutMs", 3000)
                        .put("note", "AI가 추가: 목표에 못 갔을 때 AI가 찾은 길")
                        .put("steps", taps)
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

    /**
     * 성공한 실행에서 단계마다 본 화면을 레시피의 `screen`에 적는다 (상태 머신은 레시피 JSON에서 그린다).
     * 구조 정보만이고 단계는 그대로라 백업하지 않는다. 바뀐 게 없으면 저장도 안 한다. 내장 레시피는 건드리지 않는다.
     * 바꾼 단계 수, 실패하면 예외
     */
    fun writeScreens(context: Context, recipeId: String, screens: Map<List<Int>, ScreenHint>): Result<Int> = runCatching {
        val src = RecipeRepository.source(context, recipeId) ?: error("레시피 '$recipeId' 원본을 찾지 못함")
        if (src.userFile == null) return@runCatching 0
        val root = JSONObject(src.json)
        var changed = 0
        for ((path, h) in screens) {
            val (arr, idx) = locate(root.getJSONArray("steps"), path)
            val o = arr.getJSONObject(idx)
            if (o.optString("action") !in setOf("tap", "verify")) continue
            if (o.optJSONObject("screen")?.let(ScreenHint::fromJson) == h) continue
            o.put("screen", h.toJson())
            changed++
        }
        if (changed > 0) {
            RecipeRepository.save(context, recipeId, root.toString(2), backup = false)
            SrLog.i(TAG, "단계 화면 ${changed}개 갱신: $recipeId")
        }
        changed
    }

    /** AI가 찾은 글자는 원래 글자 뒤에 붙는다: 앞으로 옮겨서 상태 머신 이름·탭 이동 판단이 실제로 누른 것을 따르게 (찾기는 순서와 상관없음) */
    private fun newestFirst(t: Selector) = t.copy(
        textAny = t.textAny.lastOrNull()?.let { listOf(it) + t.textAny.dropLast(1) } ?: t.textAny,
        textContains = t.textContains.lastOrNull()?.let { listOf(it) + t.textContains.dropLast(1) } ?: t.textContains,
    )

    /** [arr]에 같은 조건(과 같은 누르기들)의 ifSeen 블록이 이미 있는지 */
    private fun hasBlock(arr: JSONArray, target: JSONObject, taps: List<JSONObject>? = null): Boolean = (0 until arr.length()).any { k ->
        val o = arr.optJSONObject(k) ?: return@any false
        if (o.optString("action") != "ifSeen" || o.optJSONObject("target")?.toString() != target.toString()) return@any false
        if (taps == null) return@any true
        val inner = o.optJSONArray("steps") ?: return@any false
        inner.length() == taps.size && taps.indices.all { i -> inner.optJSONObject(i)?.optJSONObject("target")?.toString() == taps[i].toString() }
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
