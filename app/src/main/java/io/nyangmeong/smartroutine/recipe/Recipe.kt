package io.nyangmeong.smartroutine.recipe

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/**
 * 레시피 = "목표" + "단계 목록".
 *
 * 단계는 좌표가 아니라 [Selector](텍스트/설명/id)로 화면 요소를 찾는다.
 * 그래서 해상도나 버튼 위치가 바뀌어도 같은 레시피가 동작한다.
 *
 * goal은 지금은 기록용이고, 3단계(AI 복구)에서 "요소를 못 찾았을 때
 * AI에게 넘길 목표 문장"으로 쓰인다.
 */
data class Recipe(
    val id: String,
    val name: String,
    val goal: String,
    val steps: List<Step>,
    /** 이 레시피만의 결과 알림 문구. 없는 항목은 앱 설정값을 쓴다 (AppSettings 참고) */
    val notify: NotifyTexts = NotifyTexts(),
)

data class NotifyTexts(val success: String? = null, val fail: String? = null, val stopped: String? = null)

/**
 * 화면 요소를 찾는 조건. 지정한 필드는 모두 만족해야(AND) 매치된다.
 *
 * - textAny: 요소의 text 또는 contentDescription이 이 중 하나와 "정확히" 같으면 매치 (앞뒤 공백 무시)
 * - textContains: text 또는 contentDescription에 이 문자열(배열이면 그중 하나)이 포함되면 매치
 * - resourceId: viewIdResourceName과 같으면 매치 (예: "com.sec.android.app.samsungapps:id/btn")
 *               ":id/" 없이 "btn"만 적으면 끝부분만 비교
 * - className: 클래스 이름 끝부분 비교 (예: "Button")
 * - index: 매치된 요소가 여러 개일 때 몇 번째를 쓸지 (0부터, 기본 0)
 */
data class Selector(
    val textAny: List<String> = emptyList(),
    val textContains: List<String> = emptyList(),
    val resourceId: String? = null,
    val className: String? = null,
    val index: Int = 0,
) {
    fun isEmpty() = textAny.isEmpty() && textContains.isEmpty() && resourceId == null && className == null

    /**
     * 화면 요소 없이 글자 하나만으로 매치되는지. 금방 사라진 팝업/토스트 글자를 확인할 때 쓴다.
     * id나 class 조건이 있으면 글자만으로는 판단할 수 없으므로 false.
     */
    fun matchesText(s: String): Boolean {
        if (resourceId != null || className != null) return false
        if (textAny.isEmpty() && textContains.isEmpty()) return false
        val t = s.trim()
        if (textAny.isNotEmpty() && textAny.none { it.trim() == t }) return false
        if (textContains.isNotEmpty() && textContains.none { t.contains(it) }) return false
        return true
    }

    override fun toString(): String = buildList {
        if (textAny.isNotEmpty()) add("textAny=$textAny")
        if (textContains.isNotEmpty()) add("textContains=$textContains")
        resourceId?.let { add("id='$it'") }
        className?.let { add("class='$it'") }
        if (index != 0) add("index=$index")
    }.joinToString(", ", "{", "}")
}

sealed class Step {
    /** 사람이 읽을 수 있는 단계 설명 (로그, 실행 기록, 나중에 AI 프롬프트에 사용) */
    abstract val label: String

    /**
     * 앱 실행 후 그 앱이 화면 앞에 올 때까지 대기.
     * [fresh]=true(기본)면 남아 있던 화면을 지우고 첫 화면부터 연다. 이전에 보던 화면으로 복귀하면 레시피가 엉뚱한 곳에서 시작한다.
     */
    data class Launch(val packageName: String, val timeoutMs: Long, val fresh: Boolean = true) : Step() {
        override val label get() = "앱 실행: $packageName" + if (fresh) "" else " (이어서)"
    }

    /**
     * 요소를 찾아서 누른다.
     * - optional=true: 시간 안에 못 찾으면 실패가 아니라 건너뜀 (월요일 동의 팝업처럼 가끔만 나오는 것)
     * - scroll=true: 안 보이면 화면을 아래로 넘기면서 찾음
     */
    data class Tap(
        val target: Selector,
        val optional: Boolean,
        val scroll: Boolean,
        val timeoutMs: Long,
        val settleMs: Long,
    ) : Step() {
        override val label get() = (if (optional) "[선택] " else "") + "누르기: $target"
    }

    /**
     * 요소가 화면에 보이는지 확인. 시간 안에 안 보이면 실패 (최종 성공 확인용).
     * [recentMs] > 0이면 지금 화면에 없어도 최근 그 시간 안에 화면/이벤트로 본 글자면 통과
     * (누르면 2~3초 뜨고 사라지는 "출석 체크가 완료되었습니다" 팝업 같은 것).
     */
    data class Verify(val target: Selector, val timeoutMs: Long, val recentMs: Long = 0) : Step() {
        override val label get() = "확인: $target"
    }

    data class Wait(val ms: Long) : Step() {
        override val label get() = "대기: ${ms}ms"
    }

    data class Scroll(val forward: Boolean) : Step() {
        override val label get() = "스크롤: " + if (forward) "아래" else "위"
    }

    /**
     * 조건 블록: [target]이 [timeoutMs] 안에 보이면 안쪽 [steps]를 차례로 실행하고, 안 보이면 통째로 건너뛴다.
     * 가끔만 나오는 화면(앱 업데이트 안내, 월요일 이벤트 참여/동의)을 처리할 때 쓴다.
     */
    data class IfSeen(
        val target: Selector,
        val timeoutMs: Long,
        val scroll: Boolean,
        val steps: List<Step>,
    ) : Step() {
        override val label get() = "조건: $target 보이면 ${steps.size}단계 실행"
    }

    /** [packageName] 앱의 업데이트 설치가 끝날 때까지 대기 (레시피 시작 이후 설치 시각이 바뀌면 완료로 본다) */
    data class WaitAppUpdated(val packageName: String, val timeoutMs: Long) : Step() {
        override val label get() = "업데이트 완료 대기: $packageName"
    }

    object Back : Step() {
        override val label get() = "뒤로가기"
    }

    object Home : Step() {
        override val label get() = "홈으로"
    }

    object Screenshot : Step() {
        override val label get() = "스크린샷"
    }
}

/** 레시피 JSON 파서. 형식이 틀리면 어느 부분이 틀렸는지 담아 [RecipeFormatException]을 던진다. */
object RecipeParser {
    private const val DEFAULT_LAUNCH_TIMEOUT = 10_000L
    private const val DEFAULT_FIND_TIMEOUT = 8_000L
    private const val DEFAULT_OPTIONAL_TIMEOUT = 3_000L
    private const val DEFAULT_SETTLE = 1_000L
    private const val DEFAULT_UPDATE_TIMEOUT = 180_000L

    fun parse(json: String, source: String): Recipe {
        try {
            val o = JSONObject(json)
            val id = o.getString("id")
            val steps = o.getJSONArray("steps")
            return Recipe(
                id = id,
                name = o.optString("name", id),
                goal = o.optString("goal", ""),
                steps = parseSteps(steps, "$source: steps"),
                notify = o.optJSONObject("notify")?.let { n ->
                    NotifyTexts(
                        success = n.optString("success").ifBlank { null },
                        fail = n.optString("fail").ifBlank { null },
                        stopped = n.optString("stopped").ifBlank { null },
                    )
                } ?: NotifyTexts(),
            )
        } catch (e: RecipeFormatException) {
            throw e
        } catch (e: JSONException) {
            throw RecipeFormatException("$source: JSON 형식 오류: ${e.message}", e)
        }
    }

    private fun parseSteps(arr: JSONArray, where: String): List<Step> = (0 until arr.length()).map { i ->
        try {
            parseStep(arr.getJSONObject(i), "$where[$i]")
        } catch (e: RecipeFormatException) {
            throw e
        } catch (e: Exception) {
            throw RecipeFormatException("$where[$i] 형식 오류: ${e.message}", e)
        }
    }

    private fun parseStep(o: JSONObject, where: String): Step = when (val action = o.getString("action")) {
        "launch" -> Step.Launch(o.getString("package"), o.optLong("timeoutMs", DEFAULT_LAUNCH_TIMEOUT), o.optBoolean("fresh", true))
        "tap" -> {
            val optional = o.optBoolean("optional", false)
            Step.Tap(
                target = parseSelector(o.getJSONObject("target")),
                optional = optional,
                scroll = o.optBoolean("scroll", false),
                timeoutMs = o.optLong("timeoutMs", if (optional) DEFAULT_OPTIONAL_TIMEOUT else DEFAULT_FIND_TIMEOUT),
                settleMs = o.optLong("settleMs", DEFAULT_SETTLE),
            )
        }
        "verify" -> Step.Verify(
            parseSelector(o.getJSONObject("target")),
            o.optLong("timeoutMs", DEFAULT_FIND_TIMEOUT),
            o.optLong("recentMs", 0),
        )
        "wait" -> Step.Wait(o.getLong("ms"))
        "scroll" -> Step.Scroll(o.optString("direction", "down") != "up")
        "ifSeen" -> Step.IfSeen(
            target = parseSelector(o.getJSONObject("target")),
            timeoutMs = o.optLong("timeoutMs", DEFAULT_OPTIONAL_TIMEOUT),
            scroll = o.optBoolean("scroll", false),
            steps = parseSteps(o.getJSONArray("steps"), "$where.steps"),
        )
        "waitAppUpdated" -> Step.WaitAppUpdated(o.getString("package"), o.optLong("timeoutMs", DEFAULT_UPDATE_TIMEOUT))
        "back" -> Step.Back
        "home" -> Step.Home
        "screenshot" -> Step.Screenshot
        else -> throw RecipeFormatException("알 수 없는 action '$action'")
    }

    private fun parseSelector(o: JSONObject): Selector {
        val s = Selector(
            textAny = o.optJSONArray("textAny")?.toStringList() ?: emptyList(),
            textContains = when (val tc = o.opt("textContains")) {
                is JSONArray -> tc.toStringList()
                is String -> listOf(tc).filter { it.isNotBlank() }
                null -> emptyList()
                else -> throw RecipeFormatException("textContains는 문자열이나 문자열 배열이어야 함")
            },
            resourceId = o.optString("resourceId").ifBlank { null },
            className = o.optString("className").ifBlank { null },
            index = o.optInt("index", 0),
        )
        if (s.isEmpty()) throw RecipeFormatException("target에 조건이 하나도 없음")
        return s
    }

    private fun JSONArray.toStringList() = (0 until length()).map { getString(it) }
}

class RecipeFormatException(message: String, cause: Throwable? = null) : Exception(message, cause)
