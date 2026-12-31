package io.nyangmeong.smartroutine.recipe

import io.nyangmeong.smartroutine.screen.ScreenPrint
import io.nyangmeong.smartroutine.screen.ScreenSnapshot
import java.security.MessageDigest

/**
 * 상태 인식에 쓰는 화면 요약. 안드로이드 객체가 없어 단위 테스트에서 덤프로 만들 수 있다.
 * [heading]·[selected]는 화면 지문과 같은 규칙으로 정리한 값 ([ScreenPrint]).
 */
data class ScreenView(
    val pkg: String?,
    val activity: String?,
    val popup: Boolean,
    val heading: String?,
    val selected: List<String>,
    val items: List<Item>,
) {
    /** [inList]: 되풀이되는 목록(컬렉션) 안의 요소. 그 글자는 내용이라 화면 틀 특징으로 배우지 않는다 ([SigFeatures.frame]) */
    data class Item(val text: String, val desc: String, val id: String, val cls: String, val clickable: Boolean, val top: Int, val inList: Boolean = false) {
        val label get() = text.ifBlank { desc }.trim()
    }

    fun has(s: Selector) = items.any { s.matches(it.text, it.desc, it.id, it.cls) }

    companion object {
        fun of(snap: ScreenSnapshot): ScreenView {
            val p = ScreenPrint.of(snap)
            val inList = snap.inCollection()
            return ScreenView(
                pkg = snap.foregroundPackage,
                activity = snap.activity,
                popup = snap.popup,
                heading = p.heading,
                selected = p.selected,
                items = snap.meaningful().map { Item(it.text, it.desc, it.resourceId, it.className, it.clickable, it.bounds.top, it.index in inList) },
            )
        }
    }
}

/**
 * 화면 특징 뽑기. 버튼 이름·id는 그대로, 그 밖의 글자는 해시.
 * [of]는 화면에 있는 특징 전부(점수 매기기·센 특징이 이번에 있었는지), [frame]은 그중 화면 **틀**만(새 특징으로 넣을 것, 화면 비교):
 * 되풀이되는 목록 안의 글자(추천 목록, 셔플한 재생 목록, 검색 결과)는 매번 바뀌는 내용이라 뺀다. 목록 칸의 id는 남긴다(칸 모양은 틀)
 */
object SigFeatures {
    private const val MAX_LEN = 30

    /** 글자 특징 해시에 섞는 값. 화면 모델을 같은 앱의 레시피들이 함께 쓰므로 레시피와 상관없이 하나 */
    const val SALT = "screen"

    fun of(v: ScreenView, salt: String): List<String> = features(v, salt, frameOnly = false)

    fun frame(v: ScreenView, salt: String): List<String> = features(v, salt, frameOnly = true)

    /** 한 번 본 화면의 특징 둘 ([Sig.observe]에 같이 넘긴다) */
    data class Seen(val all: Collection<String>, val frame: Collection<String>) {
        companion object {
            fun of(v: ScreenView, salt: String): Seen = Seen(SigFeatures.of(v, salt), SigFeatures.frame(v, salt))
        }
    }

    private fun features(v: ScreenView, salt: String, frameOnly: Boolean): List<String> {
        val byTop = v.items.sortedBy { it.top }
        val ids = byTop.mapNotNull { e ->
            e.id.substringAfter(":id/").takeIf { e.id.isNotEmpty() && Selector.isStableId(e.id) && "obfuscated" !in it && usable(it) }?.let { "id:$it" }
        }
        val texts = if (frameOnly) byTop.filter { !it.inList } else byTop
        val named = listOfNotNull(v.heading) + v.selected + texts.filter { it.clickable }.map { it.label }
        val t = named.filter(::usable).map { "t:$it" }
        val tSet = named.toSet()
        val h = texts.filter { !it.clickable }.map { it.label }.filter { usable(it) && it !in tSet }.map { "h:" + hash(salt, it) }
        return (ids + t + h).distinct().take(Sig.MAX)
    }

    /** 앞뒤 공백 지우고, 비었거나 숫자가 들었거나 30자 넘으면 안 씀 (매번 바뀌는 시각·개수·긴 글) */
    private fun usable(s: String) = s.isNotBlank() && s.length <= MAX_LEN && s.none(Char::isDigit) && '\n' !in s

    /** [salt]를 섞은 SHA-256 앞 10자리: 같은 글자인지만 알 수 있고 원문은 남지 않는다 */
    fun hash(salt: String, text: String): String =
        MessageDigest.getInstance("SHA-256").digest("$salt\u0000${text.trim()}".toByteArray()).joinToString("") { "%02x".format(it) }.take(10)
}

/**
 * 화면 → 상태.
 * 굳은 조건이 맞고 특징 점수가 기준 이상인 상태 중 가장 깊은 것. 같은 깊이에서 여럿이면 예상 상태, 점수 차이, 아니면 애매함.
 * 끝 상태가 맞으면 다른 상태보다 먼저 고른다(끝났으면 더 할 일이 없다).
 * 구조 조건(액티비티·제목·탭·팝업)도 sig도 없이 글자만으로 알아보는 상태(조상 포함)는 예상 상태일 때만 본다:
 * '확인'·'참여하기' 같은 글자는 다른 화면에도 있어서, 아무 때나 맞으면 엉뚱한 갈래를 탄다
 */
class Recognizer(val m: Machine, private val salt: String = SigFeatures.SALT) {
    sealed interface Result {
        val key: String

        data class Known(val state: MState, val score: Float) : Result {
            override val key get() = state.path
        }

        data class Ambiguous(val states: List<MState>) : Result {
            override val key get() = "애매함(" + states.joinToString(", ") { it.path } + ")"
        }

        data object Unknown : Result {
            override val key get() = "모르는 상태"
        }
    }

    private class Cand(val s: MState, val depth: Int, val score: Float)

    /**
     * 형제(같은 부모의 자식, 또는 최상위끼리)의 sig에 있는 특징(버릴 것 빼고) 합: 이 상태 점수에서 무게 0.
     * 형제와 같이 가진 특징은 둘을 가르지 못한다 (내용으로 나눈 형제는 머리·하단 탭이 같다).
     * 조건 없는 끝 상태(`완료`)는 빼고 셈: 그 sig는 지나온 화면의 것이라 그 화면과 똑같고, 따로 화면 비교에만 쓴다
     */
    private val siblingShared: Map<String, Set<String>> = m.allStates.associate { s ->
        val sibs = (s.parentPath?.let { m.state(it)?.children } ?: m.states).filter { it !== s && !it.isBareFinal }
        s.path to sibs.flatMap { sib -> sib.sig?.let { g -> g.f.keys.filter { g.kind(it) != Sig.Kind.DROP } }.orEmpty() }.toSet()
    }

    /**
     * 구조 조건(선택된 탭·제목·액티비티)만으로 형제와 갈리는 상태: sig는 글자 말고 화면 구조(id) 특징으로만 본다.
     * 탭으로 나뉜 화면(스토어 발견·게임·혜택)은 내용(추천 게임 이름)이 매번 바뀌어, 몇 번 본 내용을 필수 특징으로 배우면
     * 다음 실행에서 탭이 맞는데도 그 상태로 못 알아봤다 (2026-12-30). 구조 특징은 남기는 까닭: 탭 안에서 더 들어간 화면은
     * 탭 선택이 그대로라 구조 조건으로는 못 가르고, 화면 구조(id)가 다르다
     */
    val structural: Set<String> = m.allStates.filter { s ->
        val c = s.conds
        if (s.final != null || (c.selected.isEmpty() && c.heading == null)) return@filter false
        val sibs = (s.parentPath?.let { m.state(it)?.children } ?: m.states).filter { it !== s && !it.isBareFinal && it.final == null }
        sibs.all { o -> structurallyApart(c, o.conds) }
    }.map { it.path }.toSet()

    private fun structurallyApart(a: StateConds, b: StateConds): Boolean {
        if (a.activity != null && b.activity != null && a.activity != b.activity) return true
        if (a.heading != null && b.heading != null && ScreenHint.normHeading(a.heading) != ScreenHint.normHeading(b.heading)) return true
        if (a.selected.isNotEmpty() && b.selected.isNotEmpty()) {
            val x = a.selected.map(ScreenHint::normTab).toSet()
            val y = b.selected.map(ScreenHint::normTab).toSet()
            if (x.intersect(y).isEmpty()) return true
        }
        return false
    }

    /** 글자만으로 알아보는 상태: 자신과 조상에 구조 조건도 sig도 없음 (끝 상태는 빼고) */
    val weak: Set<String> = m.allStates.filter { s ->
        s.final == null && generateSequence(s) { it.parentPath?.let(m::state) }.none { it.conds.hasStructure() || it.sig != null }
    }.map { it.path }.toSet()

    /**
     * @param expected 방금 실행한 전이의 `to` (예상 상태 우선)
     * @param finals 끝 상태를 볼지 (마지막 이정표 뒤). `anytime` 끝 상태는 늘 본다
     * @param bareFinals 조건 없는 끝 상태(화면 비교로만 알아봄)를 볼지. 기본은 [finals]와 같음
     * @param recent `recentMs` 안에 그 글자를 화면·토스트로 봤는지
     */
    fun recognize(
        v: ScreenView,
        expected: Collection<String> = emptyList(),
        finals: Boolean = true,
        bareFinals: Boolean = finals,
        recent: (Selector, Long) -> Boolean = { _, _ -> false },
    ): Result {
        val feats = if (m.allStates.any { it.sig != null }) SigFeatures.of(v, salt).toSet() else emptySet()
        val out = mutableListOf<Cand>()
        visit(m.states, m.app, 0, v, feats, finals && bareFinals, finals, recent, expected, out)
        val (ends, others) = out.partition { it.s.final != null }
        return choose(ends.ifEmpty { others }, expected)
    }

    private fun visit(
        states: List<MState>, parentApp: String?, depth: Int, v: ScreenView, feats: Set<String>, bareFinals: Boolean, finals: Boolean,
        recent: (Selector, Long) -> Boolean, expected: Collection<String>, out: MutableList<Cand>,
    ) {
        for (s in states) {
            val app = s.conds.app ?: parentApp
            if (s.isProgress) continue
            if (s.final != null && !finals && !s.anytime) continue
            if (s.isBareFinal && !bareFinals) continue
            if (s.path in weak && expected.none { Machine.within(s.path, it) }) continue
            if (!hardMatch(s, app, v, recent)) continue
            val sc = if (s.path in structural) score(s, feats, idsOnly = true) else score(s, feats)
            // 아직 후보뿐인 sig(녹화 직후 등)는 예상 상태(와 그 조상)를 막지 않는다: 첫 화면의 추천 목록은 다음엔 다르다.
            // 자기 seen 조건이 맞은 상태도 (내용으로 나눈 자식: 게임 이름 글자가 맞으면 그 화면)
            // 조건 없는 끝 상태는 화면 비교(점수)가 유일한 증거라 봐주지 않는다
            val lenient = !s.isBareFinal && s.sig?.required.isNullOrEmpty() && (expected.any { Machine.within(it, s.path) } || s.conds.seen.isNotEmpty())
            if (sc < threshold(s) && !lenient) continue
            out += Cand(s, depth, sc)
            visit(s.children, app, depth + 1, v, feats, bareFinals, finals, recent, expected, out)
        }
    }

    /** 굳은 조건. 액티비티를 모르면(앱 실행 직후) 액티비티는 비교하지 않는다 */
    fun hardMatch(s: MState, app: String?, v: ScreenView, recent: (Selector, Long) -> Boolean = { _, _ -> false }): Boolean {
        val c = s.conds
        if (app != null && v.pkg != app) return false
        if (c.activity != null && v.activity != null && c.activity != v.activity) return false
        if (c.heading != null && ScreenHint.normHeading(c.heading) != v.heading) return false
        if (c.selected.isNotEmpty()) {
            val want = c.selected.map(ScreenHint::normTab).toSet()
            if (ScreenPrint.jaccard(want, v.selected.toSet()) < 0.5f) return false
        }
        if (c.popup != null && c.popup != v.popup) return false
        if (c.seen.any { sel -> !v.has(sel) && !(s.recentMs > 0 && recent(sel, s.recentMs)) }) return false
        if (c.notSeen.any { v.has(it) }) return false
        return true
    }

    /** 특징 점수: 있는 특징의 무게 합 ÷ 전체 무게 합. sig가 없거나 무게 합이 0이면 1. [idsOnly]: 화면 구조(id) 특징만 */
    fun score(s: MState, feats: Set<String>, idsOnly: Boolean = false): Float {
        val sig = s.sig ?: return 1f
        val zero = if (s.isBareFinal) emptySet() else siblingShared[s.path].orEmpty()
        var all = 0f
        var got = 0f
        for (k in sig.f.keys) {
            if (idsOnly && !k.startsWith("id:")) continue
            val w = if (k in zero) 0f else sig.kind(k).weight
            all += w
            if (k in feats) got += w
        }
        return if (all == 0f) 1f else got / all
    }

    private fun threshold(s: MState): Float = when {
        s.sig == null -> 0f
        s.sig.required.isNotEmpty() -> 0.8f
        else -> 0.5f
    }

    private fun choose(cands: List<Cand>, expected: Collection<String>): Result {
        if (cands.isEmpty()) return Result.Unknown
        val deepest = cands.maxOf { it.depth }
        val top = cands.filter { it.depth == deepest }
        if (top.size == 1) return top[0].known()
        top.filter { c -> expected.any { Machine.within(c.s.path, it) } }.singleOrNull()?.let { return it.known() }
        val sorted = top.sortedByDescending { it.score }
        if (sorted[0].score - sorted[1].score > 0.1f) return sorted[0].known()
        return Result.Ambiguous(top.map { it.s })
    }

    private fun Cand.known() = Result.Known(s, score)
}

/** 인식 결과가 [holdMs] 동안 같아야 확정 (화면이 바뀌는 중: 팝업 애니메이션, WebView 로딩) */
class Stabilizer(private val holdMs: Long) {
    private var lastKey: String? = null
    private var since = 0L

    /** 확정이면 그 결과, 아직이면 null */
    fun feed(r: Recognizer.Result, nowMs: Long): Recognizer.Result? {
        if (r.key != lastKey) {
            lastKey = r.key
            since = nowMs
        }
        return r.takeIf { nowMs - since >= holdMs }
    }

    fun reset() {
        lastKey = null
    }
}
