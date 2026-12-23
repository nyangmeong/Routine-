package io.nyangmeong.smartroutine.recipe

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/**
 * 레시피 = "목표" + "단계 목록". 파일 형식은 [RecipeJson].
 *
 * 단계는 좌표가 아니라 [Selector](텍스트/설명/id)로 화면 요소를 찾는다.
 * 그래서 해상도나 버튼 위치가 바뀌어도 같은 레시피가 동작한다.
 *
 * [goal]은 단계가 막혔을 때 AI 복구(단계 복구·목표 복구)에게 주는 목표 문장이다.
 */
data class Recipe(
    val id: String,
    val name: String,
    val goal: String,
    val steps: List<Step>,
    /** 이 레시피만의 결과 알림 문구. 없는 항목은 앱 설정값을 쓴다 (AppSettings 참고) */
    val notify: NotifyTexts = NotifyTexts(),
    /** 이 레시피의 AI 복구 방식. null이면 앱 설정값 (AiSettings.mode) */
    val ai: AiMode? = null,
    /** v3(상태 머신) 파일이면 그 내용. 이때 [steps]는 비어 있고 실행은 상태 머신으로 ([RecipeRepository.parseAny]) */
    val machine: Machine? = null,
)

/** AI 복구 방식. [key]는 레시피 JSON과 설정에 저장하는 값 */
enum class AiMode(val key: String, val label: String) {
    /**
     * 단계 복구: 글자 있는 화면은 로컬 먼저, 없으면(게임) 클라우드 먼저.
     * 목표 복구: 클라우드 먼저(여러 번 묻고 판단이 어려워서), 키가 없거나 오류면 로컬. 어느 쪽이든 안 되면 다른 쪽
     */
    AUTO("auto", "자동"),
    LOCAL("local", "로컬만"),
    CLOUD("cloud", "클라우드만"),
    OFF("off", "끄기");

    companion object {
        fun of(key: String?): AiMode? = entries.firstOrNull { it.key == key }
    }
}

/**
 * 녹화 때 이 단계를 한 화면 (화면 지문의 구조 부분만, ScreenPrint 참고).
 * 약한 조건이다: 앱은 마지막에 보던 탭으로 열리기도 하므로 달라도 실패시키지 않고,
 * 로그·빠른 AI 복구 전환·AI 프롬프트에만 쓴다.
 */
data class ScreenHint(
    val name: String,
    val activity: String? = null,
    val heading: String? = null,
    val selected: List<String> = emptyList(),
) {
    /**
     * 같은 화면인지 (경로 줄이기용, 양쪽을 똑같이 본다): 액티비티·제목이 같고, 선택된 탭이 절반 이상 겹침.
     * 액티비티를 모르면(앱 실행 직후 첫 화면) 액티비티는 비교하지 않는다.
     * 탭 목록은 읽는 순간에 따라 하나가 빠지기도 해서([혜택] / [갤럭시 스토어·혜택]) 절반 겹침까지 같게 본다
     */
    fun sameScreen(o: ScreenHint): Boolean {
        if (activity != null && o.activity != null && activity != o.activity) return false
        if (normHeading(heading) != normHeading(o.heading)) return false
        val a = selected.map(::normTab).filter { it.isNotEmpty() }.toSet()
        val b = o.selected.map(::normTab).filter { it.isNotEmpty() }.toSet()
        if (a.isEmpty() || b.isEmpty()) return a.isEmpty() && b.isEmpty()
        return (a intersect b).size.toFloat() / (a union b).size >= 0.5f
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put("name", name)
        activity?.let { put("activity", it) }
        heading?.let { put("heading", it) }
        if (selected.isNotEmpty()) put("selected", JSONArray(selected))
    }

    companion object {
        private val DIGITS = Regex("[0-9]+")

        /** 화면 위쪽 ←(위로/뒤로) 버튼의 설명 */
        val BACK_LABELS = setOf("위로 이동", "상위 메뉴로 이동", "뒤로", "뒤로 이동", "뒤로 가기", "Navigate up", "Back")

        /**
         * 탭 이름에서 바뀌는 부분을 뺀다: 배지 문구("메뉴, 새 콘텐츠 사용 가능" → "메뉴", "구독: 새로운 콘텐츠 이용 가능" → "구독"),
         * 숫자("알림 3개" → "알림 #개"). 화면 지문이 날마다 달라지지 않게
         */
        fun normTab(s: String): String = s.substringBefore(',').substringBefore(':').trim().replace(DIGITS, "#")

        private val BRACKETS = Regex("""\[[^\]]*]|\([^)]*\)""")
        private val SPACES = Regex("""\s+""")

        /**
         * 제목의 숫자(날짜, 개수)는 "#"으로, 괄호 속 글자는 뺀다.
         * 예: "위클리 출석체크 [명조 워더링 웨이브]" → "위클리 출석체크" (괄호 속 게임 이름이 주마다 바뀜)
         */
        fun normHeading(s: String?): String? =
            s?.replace(BRACKETS, " ")?.replace(DIGITS, "#")?.replace(SPACES, " ")?.trim()?.ifEmpty { null }

        fun fromJson(o: JSONObject): ScreenHint = ScreenHint(
            name = o.optString("name"),
            activity = o.optString("activity").ifBlank { null },
            heading = o.optString("heading").ifBlank { null },
            selected = o.optJSONArray("selected")?.let { a -> (0 until a.length()).map { a.getString(it) } } ?: emptyList(),
        )
    }
}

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

    /** 요소 하나가 맞는지 ([index]는 보지 않음). 화면 읽기와 상태 인식이 같이 쓴다 */
    fun matches(text: String, desc: String, id: String, cls: String): Boolean {
        if (textAny.isNotEmpty()) {
            val t = text.trim()
            val d = desc.trim()
            if (textAny.none { want -> want.trim().let { it == t || it == d } }) return false
        }
        if (textContains.isNotEmpty() && textContains.none { text.contains(it) || desc.contains(it) }) return false
        if (resourceId != null) {
            val ok = if (resourceId.contains(":id/")) id == resourceId else id.endsWith(":id/$resourceId") || id == resourceId
            if (!ok) return false
        }
        if (className != null && !cls.endsWith(className)) return false
        return true
    }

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

    /** 레시피 JSON의 "target" 형식 (녹화·AI 개선이 저장할 때 씀) */
    fun toJson(): JSONObject = JSONObject().apply {
        if (textAny.isNotEmpty()) put("textAny", JSONArray(textAny))
        if (textContains.isNotEmpty()) put("textContains", if (textContains.size == 1) textContains[0] else JSONArray(textContains))
        resourceId?.let { put("resourceId", it) }
        className?.let { put("className", it) }
        if (index != 0) put("index", index)
    }

    companion object {
        /** 실행할 때마다 바뀌는 id(갤스 WebView의 gmp-uuid 등)는 레시피에 쓰지 않는다 */
        fun isStableId(id: String) =
            !id.startsWith("gmp-") && !Regex("[0-9a-f]{8}-[0-9a-f]{4}").containsMatchIn(id) && !Regex("\\d{5,}").containsMatchIn(id)

        /**
         * AI가 누른 요소의 글자로 다음에도 찾을 수 있는 조건. 짧고 숫자 없는 글자는 그대로(textAny).
         * 길거나 숫자(개수·날짜)가 든 카드 설명은 " - "·"·"로 나눠 숫자 없는 가장 긴 조각을 포함 조건으로
         * (YouTube 재생목록 카드 "재생목록 - 보컬로이드, 우타이테 - 공개 - 동영상 553개 - 오늘 업데이트됨" → '보컬로이드, 우타이테').
         * 쓸 조각이 없으면 null (예: "동영상 553개")
         */
        fun stableFor(label: String): Selector? {
            val t = label.trim()
            if (t.isEmpty()) return null
            if (t.length <= 30 && t.none(Char::isDigit)) return Selector(textAny = listOf(t))
            val part = t.split(Regex("\\s+[-·|•]\\s+|\\n"))
                .map { it.trim() }
                .filter { p -> p.length in 2..30 && p.none(Char::isDigit) }
                .maxByOrNull { it.length } ?: return null
            return Selector(textContains = listOf(part))
        }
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
    /** 사람이 읽을 수 있는 단계 설명 (로그, 실행 기록, AI 프롬프트의 레시피 흐름) */
    abstract val label: String

    /**
     * 앱 실행 후 그 앱이 화면 앞에 올 때까지 대기.
     * [fresh]=true(기본)면 남아 있던 화면을 지우고 첫 화면부터 연다. 이전에 보던 화면으로 복귀하면 레시피가 엉뚱한 곳에서 시작한다.
     */
    data class Launch(val packageName: String, val timeoutMs: Long, val fresh: Boolean = true) : Step() {
        override val label get() = "앱 실행: $packageName" + if (fresh) "" else " (이어서)"
    }

    /**
     * 링크를 앱으로 연다 (예: YouTube 재생목록 https://www.youtube.com/playlist?list=…).
     * 이름 없는 카드처럼 눌러서 찾기 어려운 화면을 바로 열 때 쓴다. [packageName]을 주면 그 앱으로만 연다.
     */
    data class Open(val url: String, val packageName: String?, val timeoutMs: Long) : Step() {
        override val label get() = "링크 열기: $url" + (packageName?.let { " ($it)" } ?: "")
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
        /** 이 단계를 누르는 화면 (녹화 때 적고, 성공한 실행이 실제로 본 화면으로 고친다. 상태 머신은 이것으로 그린다) */
        val screen: ScreenHint? = null,
    ) : Step() {
        override val label get() = (if (optional) "[선택] " else "") + "누르기: $target"
    }

    /**
     * 요소가 화면에 보이는지 확인. 시간 안에 안 보이면 실패 (최종 성공 확인용).
     * [recentMs] > 0이면 지금 화면에 없어도 최근 그 시간 안에 화면/이벤트로 본 글자면 통과
     * (누르면 2~3초 뜨고 사라지는 "출석 체크가 완료되었습니다" 팝업 같은 것).
     */
    data class Verify(
        val target: Selector,
        val timeoutMs: Long,
        val recentMs: Long = 0,
        /** 확인하는 화면 = 앞 누르기가 도착한 화면 (상태 머신이 마지막 누르기의 도착점을 안다). 성공한 실행이 적는다 */
        val screen: ScreenHint? = null,
    ) : Step() {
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
    // 기본값 (RecipeJson이 저장할 때 이 값과 같으면 뺀다)
    const val DEFAULT_LAUNCH_TIMEOUT = 10_000L
    const val DEFAULT_FIND_TIMEOUT = 8_000L
    const val DEFAULT_OPTIONAL_TIMEOUT = 3_000L
    const val DEFAULT_SETTLE = 1_000L
    const val DEFAULT_UPDATE_TIMEOUT = 180_000L

    fun parse(json: String, source: String): Recipe {
        try {
            val raw = JSONObject(json)
            if (MachineJson.isV3(raw)) throw RecipeFormatException("$source: v3(상태 머신) 형식은 아직 실행할 수 없음")
            val o = RecipeJson.expand(raw)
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
                ai = o.optString("ai").ifBlank { null }?.let { AiMode.of(it) ?: throw RecipeFormatException("$source: ai는 auto/local/cloud/off 중 하나") },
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
        "open" -> Step.Open(o.getString("url"), o.optString("package").ifBlank { null }, o.optLong("timeoutMs", DEFAULT_LAUNCH_TIMEOUT))
        "tap" -> {
            val optional = o.optBoolean("optional", false)
            Step.Tap(
                target = parseSelector(o.getJSONObject("target")),
                optional = optional,
                scroll = o.optBoolean("scroll", false),
                timeoutMs = o.optLong("timeoutMs", if (optional) DEFAULT_OPTIONAL_TIMEOUT else DEFAULT_FIND_TIMEOUT),
                settleMs = o.optLong("settleMs", DEFAULT_SETTLE),
                screen = o.optJSONObject("screen")?.let(ScreenHint::fromJson),
            )
        }
        "verify" -> Step.Verify(
            parseSelector(o.getJSONObject("target")),
            o.optLong("timeoutMs", DEFAULT_FIND_TIMEOUT),
            o.optLong("recentMs", 0),
            o.optJSONObject("screen")?.let(ScreenHint::fromJson),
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

    /** 찾기 조건 하나 (v3 [MachineJson]도 씀) */
    fun selector(o: JSONObject): Selector = parseSelector(o)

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
