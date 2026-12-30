package io.nyangmeong.smartroutine.recipe

import org.json.JSONArray
import org.json.JSONObject

/** AI 복구 방식. [key]는 레시피 JSON과 설정에 저장하는 값 */
enum class AiMode(val key: String, val label: String) {
    /** 클라우드 먼저(여러 번 묻고 판단이 어려워서), 키가 없거나 오류면 로컬 */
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
 * - near: 이 조건의 요소와 같은 묶음(카드·줄) 안에 있는 것만. 같은 글자의 버튼이 여럿일 때('받기'가 카드마다) 어느 카드인지로 고른다.
 *         화면 트리에서 둘의 가장 가까운 공통 부모 안에 다른 후보가 없으면 같은 묶음. 상태 조건(seen)에서는 보지 않는다
 */
data class Selector(
    val textAny: List<String> = emptyList(),
    val textContains: List<String> = emptyList(),
    val resourceId: String? = null,
    val className: String? = null,
    val index: Int = 0,
    val near: Selector? = null,
    /**
     * 그림으로 찾기: 레시피 그림 폴더(`recipes/img/<레시피 id>/`)의 파일 이름. 화면 읽기로는 이름이 없는 것(그림만 있는 버튼,
     * 게임 화면)을 녹화 때 사진에서 잘라 둔 것. 실행 때 스크린샷에서 이 그림을 찾아 [imageAt] 자리를 누른다
     */
    val image: String? = null,
    /** 그림 안에서 누를 자리 (그림 왼쪽 위부터 화면 px). 없으면 가운데 */
    val imageAt: List<Int>? = null,
) {
    fun isEmpty() = textAny.isEmpty() && textContains.isEmpty() && resourceId == null && className == null && image == null

    /** 요소 하나가 맞는지 ([index]는 보지 않음). 화면 읽기와 상태 인식이 같이 쓴다. 그림 조건은 요소로 맞추지 않는다 */
    fun matches(text: String, desc: String, id: String, cls: String): Boolean {
        if (image != null) return false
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
        if (resourceId != null || className != null || image != null) return false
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
        near?.let { n -> put("near", if (n.textAny.size == 1 && n.textContains.isEmpty() && n.resourceId == null && n.className == null && n.index == 0 && n.near == null) n.textAny[0] else n.toJson()) }
        image?.let { put("image", it) }
        imageAt?.let { put("imageAt", JSONArray(it)) }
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

        /** 레시피 JSON의 찾기 조건. 조건이 하나도 없으면 [RecipeFormatException] */
        fun fromJson(o: JSONObject): Selector {
            fun JSONArray.strings() = (0 until length()).map { getString(it) }
            val s = Selector(
                textAny = o.optJSONArray("textAny")?.strings() ?: emptyList(),
                textContains = when (val tc = o.opt("textContains")) {
                    is JSONArray -> tc.strings()
                    is String -> listOf(tc).filter { it.isNotBlank() }
                    null -> emptyList()
                    else -> throw RecipeFormatException("textContains는 문자열이나 문자열 배열이어야 함")
                },
                resourceId = o.optString("resourceId").ifBlank { null },
                className = o.optString("className").ifBlank { null },
                index = o.optInt("index", 0),
                near = when (val n = o.opt("near")) {
                    null -> null
                    is String -> Selector(textAny = listOf(n))
                    is JSONObject -> fromJson(n)
                    else -> throw RecipeFormatException("near는 글자나 찾기 조건")
                },
                image = o.optString("image").ifBlank { null },
                imageAt = o.optJSONArray("imageAt")?.let { a -> (0 until a.length()).map { a.getInt(it) } }?.takeIf { it.size == 2 },
            )
            if (s.isEmpty()) throw RecipeFormatException("target에 조건이 하나도 없음")
            return s
        }
    }

    override fun toString(): String = buildList {
        if (textAny.isNotEmpty()) add("textAny=$textAny")
        if (textContains.isNotEmpty()) add("textContains=$textContains")
        resourceId?.let { add("id='$it'") }
        className?.let { add("class='$it'") }
        if (index != 0) add("index=$index")
        near?.let { add("near=$it") }
        image?.let { add("image='$it'") }
    }.joinToString(", ", "{", "}")
}

/** 레시피 파일 오류. 어느 부분이 틀렸는지 담는다 */
class RecipeFormatException(message: String, cause: Throwable? = null) : Exception(message, cause)
