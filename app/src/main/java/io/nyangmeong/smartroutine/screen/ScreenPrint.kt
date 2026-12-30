package io.nyangmeong.smartroutine.screen

import io.nyangmeong.smartroutine.recipe.ScreenHint
import io.nyangmeong.smartroutine.recipe.Selector

/**
 * 화면 지문: "지금 어느 화면인지"를 비교하기 위한 요약.
 *
 * 두 단계로 나눈다 (S25 갤스·설정 덤프로 정함, QA.md I1).
 * - **구조 열쇠** ([key]): 앱 + 액티비티 + 선택된 탭 + 화면 제목. 짧고 개인 정보가 없어 레시피에 저장해도 된다
 *   - 갤스는 탭이 모두 같은 액티비티라 선택된 탭('혜택', '게임')이 화면을 가른다
 *   - WebView 화면은 액티비티(GmpWebViewActivity)와 툴바 제목(이벤트 이름)이 가른다
 *   - 설정은 화면마다 액티비티와 창 제목(폰 정보, Wi-Fi)이 다르다
 * - **내용** ([ids], [texts]): 고정 id와 짧은 글자. 같은 구조 안에서 미세하게 비교할 때만 쓰고 저장하지 않는다
 *   (계정 이름, Wi-Fi 이름 같은 개인 정보가 섞인다)
 *
 * 같은 혜택 탭을 스크롤해도 같은 화면으로, 구조가 비슷한 앱/게임 탭은 다른 화면으로 나와야 한다.
 */
data class ScreenPrint(
    val pkg: String?,
    val activity: String?,
    /** 창 제목. 앱 이름과 같으면 정보가 없으므로 그대로 두되 이름에는 [heading]을 우선 */
    val title: String?,
    /** 화면 위쪽의 제목 글자 (툴바 제목 등) */
    val heading: String?,
    /** 선택된 탭·항목 글자 (정렬, 최대 4개) */
    val selected: List<String>,
    val ids: Set<String>,
    val texts: Set<String>,
) {
    /** 저장·비교용 구조 열쇠 */
    data class Key(val pkg: String?, val activity: String?, val heading: String?, val selected: List<String>) {
        /** [other]가 이 열쇠의 조건을 만족하는지. 이 열쇠에 없는 항목(null/빈 목록)은 따지지 않는다 */
        fun matches(other: Key): Boolean {
            if (pkg != null && pkg != other.pkg) return false
            if (activity != null && other.activity != null && activity != other.activity) return false
            if (heading != null && other.heading != null && heading != other.heading) return false
            if (selected.isNotEmpty() && jaccard(selected.toSet(), other.selected.toSet()) < 0.5f) return false
            return true
        }
    }

    val key get() = Key(pkg, activity, heading, selected)

    /** 레시피에 저장할 구조 정보 (내용은 넣지 않는다) */
    fun hint() = ScreenHint(name, activity, heading, selected)

    /**
     * 녹화 때 화면과 같은지. [withTabs]=false면 액티비티·제목만 본다
     * (앱이 마지막에 보던 탭으로 열리므로 탭은 달라도 "엉뚱한 화면"은 아니다)
     */
    fun matches(h: ScreenHint, withTabs: Boolean = true): Boolean {
        if (h.activity != null && activity != null && h.activity != activity) return false
        if (h.heading != null && heading != null && h.heading != heading) return false
        if (withTabs && h.selected.isNotEmpty() && jaccard(h.selected.toSet(), selected.toSet()) < 0.5f) return false
        return true
    }

    /** 사람이 읽는 이름. 로그와 AI 프롬프트에 쓴다. 예: "스토어 [혜택·갤럭시 스토어]", "프로모션 상세정보: 위클리 출석체크" */
    val name: String
        get() = buildString {
            append((title?.takeIf { it.isNotBlank() } ?: activity?.substringAfterLast('.')?.removeSuffix("Activity") ?: pkg ?: "?").take(40))
            heading?.takeIf { it != title }?.let { append(": ").append(it.take(30)) }
            if (selected.isNotEmpty()) append(" [").append(selected.joinToString("·") { it.take(20) }).append(']')
        }

    /**
     * 같은 화면일 가능성 (0~1). 구조 열쇠가 다르면 낮은 값, 같으면 내용이 겹치는 정도
     * (탭·제목까지 같으면 0.6 이상).
     * 내용은 글자 쪽에 무게를 둔다: 갤스 앱/게임 탭은 id가 74% 같지만 글자는 31%만 같다
     */
    fun similarity(o: ScreenPrint): Float {
        if (pkg != o.pkg) return 0f
        if (activity != null && o.activity != null && activity != o.activity) return 0.05f
        if (selected.isNotEmpty() && o.selected.isNotEmpty() && jaccard(selected.toSet(), o.selected.toSet()) < 0.5f) return 0.1f
        if (heading != null && o.heading != null && heading != o.heading) return 0.2f
        val content = 0.3f * jaccard(ids, o.ids) + 0.7f * jaccard(texts, o.texts)
        // 선택된 탭이나 제목이 같으면 그 자체로 같은 화면: 불러오는 중에 내용이 크게 바뀌어도 나뉘지 않게 (QA.md I2)
        val informative = (selected.isNotEmpty() && o.selected.isNotEmpty()) || (heading != null && o.heading != null)
        return if (informative) 0.6f + 0.4f * content else content
    }

    fun sameScreen(o: ScreenPrint) = similarity(o) >= SAME

    companion object {
        /** 이 값 이상이면 같은 화면. 덤프 실측: 혜택 탭 스크롤 전후 0.72, 앱/게임 탭은 구조에서 갈림, 첫 화면/혜택 0.31 */
        const val SAME = 0.55f

        private const val MAX_TEXT = 20
        private const val MAX_TAB = 30
        private const val HEADING_TOP_RATIO = 0.13f

        /**
         * 제목으로 볼 id: 툴바·앱바의 제목만 (갤스 actionbar_title). 그냥 "title"은 목록 항목이라 안 된다:
         * 설정 첫 화면을 스크롤하면 목록의 '디스플레이'가 위로 올라와 제목처럼 보였다 (QA.md I3)
         */
        private val HEADING_ID = Regex("(?i).*(action_?bar|tool_?bar|app_?bar|header|page)_?title")

        /** 툴바의 ←·✕ 버튼 설명. id 없는 툴바 제목(YouTube 재생목록 화면, YT Music 계정 화면의 ✕ '닫기')은 이 버튼 오른쪽 글자로 찾는다 */
        private val UP_DESC = ScreenHint.BACK_LABELS + setOf("닫기", "Close")

        fun of(snap: ScreenSnapshot): ScreenPrint {
            val els = snap.elements
            val screenBottom = els.maxOfOrNull { it.bounds.bottom }?.takeIf { it > 0 } ?: 1
            // 바뀌는 부분(배지 문구, 숫자)은 빼고 (ScreenHint.normTab)
            // 탭 글자는 짧다. 긴 글자의 선택 표시는 흐르는 글자(marquee)용이다: Chrome 주소창이 URL 전체로 잡혀
            // 주소 끝만 바뀌어도 다른 화면이 되고 녹화 카드가 화면보다 커졌다 (2026-12-24)
            val selected = els.filter { it.selected && isTabSelection(it.className) }.map { ScreenHint.normTab(label(it)) }
                .filter { it.isNotEmpty() && it.length <= MAX_TAB }.distinct().sorted().take(4)
            val ids = els.mapNotNull { e -> e.resourceId.takeIf { it.isNotEmpty() && Selector.isStableId(it) }?.substringAfter(":id/") }.toSet()
            // 숫자가 든 글자(날짜, 개수, 시각, 가격)는 매번 바뀌므로 뺀다
            val texts = els.map(::label).filter { it.isNotEmpty() && it.length <= MAX_TEXT && it.none(Char::isDigit) }.toSet()
            val heading = els.firstOrNull { e ->
                e.text.isNotBlank() && e.bounds.top < screenBottom * HEADING_TOP_RATIO &&
                    HEADING_ID.matches(e.resourceId.substringAfter(":id/"))
            }?.text?.trim()?.take(40) ?: headingNextToUp(els, screenBottom)
            val headingKey = ScreenHint.normHeading(heading)
            return ScreenPrint(snap.foregroundPackage, snap.activity, snap.windowTitle, headingKey, selected, ids, texts)
        }

        /**
         * 선택 표시가 탭의 것인지. 아이콘 하나(ImageView·ImageButton)에 붙은 선택은 켜고 끄는 버튼이다:
         * YouTube 재생 화면의 켜진 '자막' 버튼이 탭으로 잡혀 지문이 'YouTube [자막]'이 됐다 (2026-12-23 덤프).
         * 탭의 선택은 탭 묶음(LinearLayout 등)이나 글자(TextView)에 붙는다 (시계, 갤스, YouTube 하단 탭, HoYoLAB)
         */
        fun isTabSelection(className: String): Boolean {
            val c = className.substringAfterLast('.')
            return c != "ImageView" && c != "ImageButton" && !c.endsWith("ImageView")
        }

        private fun headingNextToUp(els: List<UiElement>, screenBottom: Int): String? {
            val up = els.firstOrNull { it.clickable && it.desc.trim() in UP_DESC && it.bounds.top < screenBottom * HEADING_TOP_RATIO } ?: return null
            return els.firstOrNull { e ->
                e.text.isNotBlank() && e.bounds.left >= up.bounds.right - 8 &&
                    e.bounds.centerY() in up.bounds.top..up.bounds.bottom
            }?.text?.trim()?.take(40)
        }

        private fun label(e: UiElement) = e.text.ifBlank { e.desc }.trim().replace('\n', ' ')

        fun jaccard(a: Set<String>, b: Set<String>): Float {
            if (a.isEmpty() && b.isEmpty()) return 1f
            return a.intersect(b).size.toFloat() / a.union(b).size
        }
    }
}

/**
 * 한 실행 동안 본 화면들. 새 화면이면 번호(S1, S2…)를 붙이고, 화면이 바뀔 때마다 이력에 남긴다.
 * 이력으로 "같은 화면들을 계속 오감"(루프)을 찾는다.
 */
class ScreenTracker {
    class Seen(val no: Int, val print: ScreenPrint) {
        val label get() = "S$no ${print.name}"

        /** 이 화면으로 본 지문들 (스크롤한 모습 포함, 최근 6개) */
        val prints = mutableListOf(print)

        fun similarity(p: ScreenPrint) = prints.maxOf { it.similarity(p) }

        fun add(p: ScreenPrint) {
            prints += p
            if (prints.size > 6) prints.removeAt(1) // 처음 지문은 남긴다
        }
    }

    private val known = mutableListOf<Seen>()
    private val history = mutableListOf<Int>()

    /** 마지막으로 본 지문. 스크롤로 조금씩 바뀌어도 처음 지문과 멀어지지 않게 이것과도 비교한다 */
    private var last: ScreenPrint? = null

    val current: Seen? get() = history.lastOrNull()?.let { n -> known.first { it.no == n } }
    val transitions get() = (history.size - 1).coerceAtLeast(0)

    /** 화면을 보고 어느 화면인지 정한다. 바뀌었으면 (이전, 지금)을 돌려준다 */
    fun observe(snap: ScreenSnapshot, scrolled: Boolean = false): Pair<Seen?, Seen>? = observe(ScreenPrint.of(snap), scrolled)

    /**
     * [scrolled]=true: 우리가 방금 스크롤해서 바뀐 것. 앱·액티비티·탭이 그대로면 같은 화면의 다른 부분으로 본다
     * (탭도 제목도 없는 긴 목록은 스크롤하면 내용이 통째로 바뀐다: 설정 첫 화면, QA.md I3)
     */
    fun observe(p: ScreenPrint, scrolled: Boolean = false): Pair<Seen?, Seen>? {
        val cur = current
        val prev = last
        last = p
        if (cur != null && (cur.similarity(p) >= ScreenPrint.SAME || prev?.sameScreen(p) == true)) {
            cur.add(p)
            return null
        }
        if (cur != null && scrolled && cur.print.key.matches(p.key)) {
            cur.add(p)
            return null
        }
        val match = known.filter { it !== cur }.map { it to it.similarity(p) }.filter { it.second >= ScreenPrint.SAME }.maxByOrNull { it.second }?.first
        val seen = match ?: Seen(known.size + 1, p).also { known += it }
        history += seen.no
        return cur to seen
    }

    /**
     * 끝부분이 같은 순서를 [repeats]번 넘게 되풀이하면 그 순서 (예: S3 → S4 가 3번).
     * 주기는 2~3 화면만 본다. 1이면 같은 화면이라 이력에 안 쌓인다
     */
    fun loop(repeats: Int = 3): List<Seen>? {
        for (period in 2..3) {
            val need = period * repeats
            if (history.size < need) continue
            val tail = history.takeLast(need)
            val unit = tail.take(period)
            if (unit.toSet().size == period && tail.chunked(period).all { it == unit }) return unit.map { n -> known.first { it.no == n } }
        }
        return null
    }

    fun summary(): String = history.joinToString(" → ") { "S$it" } + "\n" + known.joinToString("\n") { "  ${it.label}" }
}
