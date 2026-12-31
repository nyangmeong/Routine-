package io.nyangmeong.smartroutine.recipe

import io.nyangmeong.smartroutine.screen.ScreenPrint

/** AI가 본 화면: 아는 상태면 [state], 아니면 화면 요약으로 새 상태를 만든다 */
data class SeenScreen(val state: String?, val view: ScreenView, val name: String)

/**
 * AI 행동 하나: [action] = 누른 글자, "back", "scroll"(아래·위로 넘기기. 화면을 옮기지 않아 전이로 만들지 않음),
 * "swipe"(옆으로 넘기기. 다른 상태(옆 탭 페이지)로 가면 넘기기 전이, 같은 상태면 다음 누르기에 '옆으로 넘겨 찾기')
 */
data class TraceStep(val from: SeenScreen, val action: String, val to: SeenScreen)

/**
 * 성공한 실행에서 배우기. 레시피 파일을 쓰지 않는 순수 계산이라 단위 테스트한다.
 * - [learnPath]: AI가 지나간 길 → 고리 지우기 → 새 상태(구조 + sig) → 새 갈래 전이(`by: ai`). 이정표 글자 바뀜은 그 이정표에 글자를 더함
 * - [stats]: 전이 사용·실패 기록
 * - [sigs]: 확실한 방문마다 화면 특징 세기
 */
object Learner {
    class Result(val machine: Machine, val changes: List<String>)

    const val BACK = "back"
    const val SCROLL = "scroll"
    const val SWIPE = "swipe"

    private class Node(val key: String, val seen: SeenScreen, var scrolled: Boolean = false, var swiped: Boolean = false)

    /**
     * @param relabel 요소를 못 찾아 AI를 부른 이정표. AI가 그 출발 상태에서 한 번 눌러 그 도착 상태로 갔으면 새 전이 대신 그 이정표 글자에 더한다
     */
    fun learnPath(m: Machine, trace0: List<TraceStep>, salt: String, relabel: Transition? = null): Result {
        if (trace0.isEmpty()) return Result(m, emptyList())
        val trace = splitOverlays(m, trace0, salt)
        val unknowns = mutableListOf<SeenScreen>()
        fun key(s0: SeenScreen): String {
            val s = refine(m, s0)
            s.state?.let { return "S:$it" }
            val f = SigFeatures.frame(s.view, salt).toSet()
            val i = unknowns.indexOfFirst { u -> sameStructure(u.view, s.view) && ScreenPrint.jaccard(SigFeatures.frame(u.view, salt).toSet(), f) >= 0.5f }
            if (i >= 0) return "U:$i"
            unknowns += s
            return "U:${unknowns.lastIndex}"
        }

        // 고리 지우기: 같은 화면으로 돌아오면 그 사이를 버린다. 넘기기는 화면을 옮기지 않고 "넘겨서 찾음"만 남긴다
        val nodes = mutableListOf(Node(key(trace[0].from), refine(m, trace[0].from)))
        val actions = mutableListOf<String>()
        for (st in trace) {
            if (st.action == SCROLL) {
                nodes.last().scrolled = true
                continue
            }
            val k = key(st.to)
            if (st.action == SWIPE && k == nodes.last().key) {
                nodes.last().swiped = true
                continue
            }
            val at = nodes.indexOfFirst { it.key == k }
            if (at >= 0) {
                while (nodes.size > at + 1) nodes.removeAt(nodes.lastIndex)
                while (actions.size > at) actions.removeAt(actions.lastIndex)
                continue
            }
            actions += st.action
            nodes += Node(k, refine(m, st.to))
        }
        val changes = mutableListOf<String>()
        if (actions.isEmpty()) return Result(m, listOf("AI가 지나간 길이 고리뿐이라 배울 것 없음"))

        // 이정표 글자 바뀜: 출발 → (한 번 누름) → 도착
        if (relabel != null && actions.size == 1 && actions[0] != BACK && actions[0] != SWIPE) {
            val a = nodes[0].seen.state
            val b = nodes[1].seen.state
            val tap = relabel.action as? Action.Tap
            if (tap != null && a != null && b != null && relabel.from.any { Machine.within(a, it) } && relabel.to.orEmpty().any { Machine.within(b, it) }) {
                val label = actions[0].trim()
                if (label in tap.target.textAny) return Result(m, emptyList())
                val t2 = relabel.copy(action = Action.Tap(tap.target.copy(textAny = listOf(label) + tap.target.textAny)))
                return Result(m.copy(transitions = m.transitions.map { if (it.id == relabel.id) t2 else it }), listOf("이정표 [${relabel.id}]에 바뀐 글자 '$label' 추가"))
            }
        }

        // 새 상태
        var mm = m
        val pathOf = HashMap<String, String?>()
        for ((i, n) in nodes.withIndex()) {
            if (n.seen.state != null) {
                pathOf[n.key] = n.seen.state
                continue
            }
            val nextTap = actions.getOrNull(i)?.takeIf { it != BACK && it != SWIPE }?.let(Selector::stableFor)
            val made = newState(mm, n.seen, salt, nextTap)
            if (made == null) {
                pathOf[n.key] = null
                changes += "'${n.seen.name}' 화면은 아는 상태와 구분할 수 없어 상태로 만들지 않음 (그 화면을 지나는 길도 안 배움)"
                continue
            }
            mm = made.first
            pathOf[n.key] = made.second
            changes += "새 상태 '${made.second}'"
        }

        // 새 전이 (갈래, AI가 만듦)
        val used = mm.transitions.map { it.id }.toMutableSet()
        var no = 1
        for ((i, a) in actions.withIndex()) {
            val from = pathOf[nodes[i].key] ?: continue
            val to = pathOf[nodes[i + 1].key] ?: continue
            val action = when (a) {
                BACK -> Action.Back
                SWIPE -> Action.Scroll(Action.Scroll.Dir.NEXT)
                else -> Selector.stableFor(a)?.let { Action.Tap(it) }
            }
            if (action == null) {
                changes += "'$a' 은(는) 다음에 다시 찾을 수 없는 글자(숫자 등)라 길을 안 배움"
                continue
            }
            if (mm.transitions.any { it.action == action && from in it.from && to in it.to.orEmpty() }) continue
            while ("t$no" in used) no++
            used += "t$no"
            val t = Transition(
                id = "t$no", from = listOf(from), action = action, to = listOf(to), by = By.AI,
                scrollToFind = nodes[i].scrolled && action is Action.Tap,
                swipeToFind = nodes[i].swiped && action is Action.Tap,
            )
            val withT = mm.copy(transitions = mm.transitions + t)
            mm = withT.copy(transitions = withT.transitions.map { if (it.id == t.id) it.copy(effect = Effects.auto(withT, it)) else it })
            changes += "새 갈래 [${t.id}] '$from' → ${when (a) { BACK -> "뒤로"; SWIPE -> "옆으로 넘기기"; else -> "'$a'" }} → '$to'"
        }
        return Result(mm, changes)
    }

    /** 누르기 전·후가 같은 상태인데 특징이 이보다 적게 겹치면, 누르기 전 화면은 그 상태를 가린 다른 화면 */
    const val OVERLAY_JACCARD = 0.3f

    /**
     * 같은 상태로 인식된 두 화면 사이의 누르기인데 화면이 거의 다 바뀌었으면, 누르기 전 화면을 모르는 화면으로 본다.
     * 갤스 이벤트 광고는 창 팝업이 아니라 앱 화면 안의 뷰라 액티비티만으로 '스토어'로 인식된다. 그대로 두면
     * AI가 '닫기'를 눌러 '스토어'로 간 길이 고리로 지워져 아무것도 못 배운다 (QA.md AI5).
     * 이렇게 하면 그 화면이 '스토어'의 자식 상태(`seen` = 누른 글자)가 되고, 거기서 나가는 '닫기' 전이를 배운다
     */
    private fun splitOverlays(m: Machine, trace: List<TraceStep>, salt: String): List<TraceStep> {
        val out = trace.toMutableList()
        for (i in out.indices) {
            val st = out[i]
            if (st.action == BACK || st.action == SCROLL || st.action == SWIPE) continue
            val a = refine(m, st.from).state ?: continue
            if (refine(m, st.to).state != a) continue
            val fa = SigFeatures.frame(st.from.view, salt).toSet()
            val fb = SigFeatures.frame(st.to.view, salt).toSet()
            if (ScreenPrint.jaccard(fa, fb) >= OVERLAY_JACCARD) continue
            val cover = st.from.copy(state = null)
            out[i] = st.copy(from = cover)
            // 노드는 앞 행동(넘기기 빼고)의 도착 화면으로 만들므로 그것도 같은 화면으로. 앞 행동이 없으면 첫 출발
            val j = (i - 1 downTo 0).firstOrNull { out[it].action != SCROLL && out[it].action != SWIPE }
            if (j != null) out[j] = out[j].copy(to = cover) else out[0] = out[0].copy(from = cover)
        }
        return out
    }

    /**
     * 인식된 상태보다 화면 구조가 더 자세하면(상태와 조상에 없는 제목이 있음, 팝업인데 팝업 상태가 아님) 새 화면으로 본다.
     * YouTube 재생목록 화면은 '내 페이지' 탭 그대로라 그 상태로 인식되지만 제목(재생목록 이름)이 있다: 그대로 두면 고리로 지워진다
     */
    private fun refine(m: Machine, s: SeenScreen): SeenScreen {
        val st = s.state?.let(m::state) ?: return s
        if (st.final != null) return s
        val lineage = generateSequence(st) { it.parentPath?.let(m::state) }.toList()
        val extraHeading = s.view.heading != null && lineage.none { it.conds.heading != null }
        val extraPopup = s.view.popup && lineage.none { it.conds.popup == true }
        return if (extraHeading || extraPopup) s.copy(state = null) else s
    }

    private fun sameStructure(a: ScreenView, b: ScreenView) =
        a.pkg == b.pkg && a.activity == b.activity && a.heading == b.heading && a.popup == b.popup && a.selected.toSet() == b.selected.toSet()

    /**
     * 화면 [s]를 상태로 넣는다. 굳은 조건이 맞는 가장 깊은 아는 상태의 자식으로, 부모에 없는 구조만 적고 sig는 처음부터.
     * 구조로 형제와 갈리지 않으면 그 화면에서 누른 요소([nextTap])를 `seen`에 넣는다. 그것도 없고 특징도 없으면 null
     */
    private fun newState(m: Machine, s: SeenScreen, salt: String, nextTap: Selector?): Pair<Machine, String>? {
        val v = s.view
        val rec = Recognizer(m, salt)
        val parent = m.allStates
            .filter { it.final == null && !it.isProgress && it.path !in rec.weak && rec.hardMatch(it, appOf(m, it), v) }
            .maxByOrNull { it.path.count { c -> c == '/' } }
        val lineage = generateSequence(parent) { p -> p.parentPath?.let(m::state) }.toList()
        val app = lineage.firstNotNullOfOrNull { it.conds.app } ?: m.app
        var conds = StateConds(
            app = v.pkg.takeIf { it != app },
            activity = v.activity.takeIf { a -> a != null && lineage.none { it.conds.activity != null } },
            heading = v.heading.takeIf { h -> h != null && lineage.none { it.conds.heading != null } },
            selected = v.selected.takeIf { lineage.none { it.conds.selected.isNotEmpty() } }.orEmpty(),
            popup = true.takeIf { v.popup && lineage.none { it.conds.popup == true } },
        )
        val siblings = parent?.children ?: m.states
        if (!conds.hasStructure() || siblings.any { it.conds == conds }) {
            if (nextTap != null) conds = conds.copy(seen = listOf(nextTap))
        }
        // 부모가 이미 조건으로 가진 것(선택된 탭, 제목)과 부모의 특징은 구분에 쓸모없다
        val parentFeats = lineage.flatMap { p -> p.sig?.f?.keys.orEmpty() + (p.conds.selected + listOfNotNull(p.conds.heading)).map { "t:$it" } }.toSet()
        val feats = SigFeatures.frame(v, salt).filter { it !in parentFeats }
        if (conds.isEmpty() && feats.isEmpty()) return null
        if (siblings.any { it.conds == conds } && feats.isEmpty()) return null
        val base = s.name.replace('/', '／').let { if (it.startsWith("@")) "＠" + it.drop(1) else it }.ifBlank { "화면" }
        var name = base
        var k = 2
        while (siblings.any { it.name == name }) name = "$base ${k++}"
        val path = parent?.let { "${it.path}/$name" } ?: name
        val st = MState(name = name, path = path, conds = conds, sig = Sig.first(feats))
        val states = if (parent == null) m.states + st else m.states.map { insert(it, parent.path, st) }
        return m.copy(states = states) to path
    }

    /**
     * 진행 상태(조건도 sig도 없음: 편집 화면 템플릿으로 넣은 단계 뒤 화면)를 실행 때 본 화면 [v]로 채운다.
     * 녹화가 상태를 만드는 것과 같이: 조상에 없는 구조(액티비티·제목·탭·팝업·다른 앱)와 처음 sig.
     * 그 뒤로는 확실한 방문마다 sig를 세어 필수만 남는다. 조건 없는 끝 상태(`완료`)는 끝 화면 sig만 (화면 비교용).
     * 바꿀 것이 없으면 그대로
     */
    fun learnProgress(m: Machine, path: String, v: ScreenView, salt: String): Machine {
        val s = m.state(path) ?: return m
        if (!s.conds.isEmpty() || s.sig != null) return m
        val lineage = generateSequence(s.parentPath?.let(m::state)) { p -> p.parentPath?.let(m::state) }.toList()
        val parentFeats = lineage.flatMap { p -> p.sig?.f?.keys.orEmpty() + (p.conds.selected + listOfNotNull(p.conds.heading)).map { "t:$it" } }.toSet()
        val feats = SigFeatures.frame(v, salt).filter { it !in parentFeats }
        val filled = if (s.final != null) {
            if (feats.isEmpty()) return m
            s.copy(sig = Sig.first(feats))
        } else {
            val app = lineage.firstNotNullOfOrNull { it.conds.app } ?: m.app
            val conds = StateConds(
                app = v.pkg.takeIf { it != app },
                activity = v.activity.takeIf { a -> a != null && lineage.none { it.conds.activity != null } },
                heading = v.heading.takeIf { h -> h != null && lineage.none { it.conds.heading != null } },
                selected = v.selected.takeIf { lineage.none { it.conds.selected.isNotEmpty() } }.orEmpty(),
                popup = true.takeIf { v.popup && lineage.none { it.conds.popup == true } },
            )
            if (conds.isEmpty() && feats.isEmpty()) return m
            // 부모와 구조가 같은 자식(같은 화면 안의 중간 단계, 예: 동의 체크 뒤)은 특징만으로는 부모와 못 가른다.
            // 배우면 다음엔 들어오자마자 그 자식으로 알아봐 앞 단계를 건너뛰므로 진행 상태로 둔다
            if (lineage.isNotEmpty() && conds.isEmpty()) return m
            s.copy(conds = conds, sig = feats.takeIf { it.isNotEmpty() }?.let { Sig.first(it) })
        }
        fun put(list: List<MState>): List<MState> = list.map { if (it.path == path) filled else it.copy(children = put(it.children)) }
        return m.copy(states = put(m.states))
    }

    private fun insert(s: MState, parentPath: String, child: MState): MState =
        if (s.path == parentPath) s.copy(children = s.children + child)
        else if (parentPath.startsWith(s.path + "/")) s.copy(children = s.children.map { insert(it, parentPath, child) })
        else s

    /** 상태의 앱: 자신 → 조상 → 레시피 */
    fun appOf(m: Machine, s: MState): String? =
        generateSequence(s) { it.parentPath?.let(m::state) }.firstNotNullOfOrNull { it.conds.app } ?: m.app

    /** 전이 사용 기록. [skipped]: 그 화면이 안 나와 건너뛴 이정표 */
    fun stats(m: Machine, used: Map<String, Int>, failed: Map<String, Int>, date: String, skipped: Collection<String> = emptyList()): Machine =
        m.copy(transitions = m.transitions.map { t ->
            val u = used[t.id] ?: 0
            val f = failed[t.id] ?: 0
            val k = skipped.count { it == t.id }
            if (u == 0 && f == 0 && k == 0) t else {
                val s = t.stats ?: TStats()
                t.copy(stats = s.copy(uses = s.uses + u - f, fails = s.fails + f, skips = s.skips + k, last = date))
            }
        })

    /** 확실한 방문마다 특징 세기. sig가 있는 상태만 (사람이 쓴 상태에 해시를 넣지 않는다) */
    fun sigs(m: Machine, visits: Map<String, List<Collection<String>>>): Machine =
        sigsSeen(m, visits.mapValues { (_, l) -> l.map { SigFeatures.Seen(it, it) } })

    /** [sigs]와 같고, 새로 넣는 특징은 화면 틀만 ([SigFeatures.Seen.frame]) */
    fun sigsSeen(m: Machine, visits: Map<String, List<SigFeatures.Seen>>): Machine {
        if (visits.isEmpty()) return m
        fun upd(s: MState): MState {
            val sig = s.sig
            val v = visits[s.path]
            // 이미 굳은 조건(seen)인 글자·id는 세지 않는다. [조건으로] 올린 특징이 다음 방문에 후보로 되살아나지 않게
            val cond = conditionFeatures(s)
            val s2 = if (sig != null && !v.isNullOrEmpty()) s.copy(sig = v.fold(sig) { g, f -> g.observe(f.all.filterNot { it in cond }, f.frame.filterNot { it in cond }) }) else s
            return s2.copy(children = s2.children.map(::upd))
        }
        return m.copy(states = m.states.map(::upd))
    }

    /** 상태의 seen 조건이 이미 확인하는 특징(`t:글자`, `id:뷰id`) */
    fun conditionFeatures(s: MState): Set<String> = s.conds.seen.flatMap { sel ->
        sel.textAny.map { "t:$it" } + listOfNotNull(sel.resourceId?.substringAfter(":id/")?.let { "id:$it" })
    }.toSet()
}
