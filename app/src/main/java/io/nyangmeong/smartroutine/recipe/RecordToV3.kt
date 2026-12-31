package io.nyangmeong.smartroutine.recipe

/**
 * 녹화 → v3 상태 머신. 안드로이드 객체 없이 화면 요약([ScreenView])만 받아 단위 테스트한다.
 *
 * - 동작마다 "하기 직전 화면" = `from`, 다음 동작의 직전 화면(마지막이면 녹화 끝 화면) = `to`.
 * - 화면 → 상태: 같은 앱·액티비티는 부모 하나, 제목·선택된 탭이 있으면 그 자식. 같은 구조면 같은 상태.
 *   단, 누르기 하나로 구조는 그대로인데 내용이 크게 바뀌면 내용 자식으로 나눈다([assignStates], 좌표는 쓰지 않는다).
 * - 팝업은 액티비티 부모의 자식(`popup: true` + 팝업 버튼 글자 하나를 `seen`). 덮인 화면의 제목·탭은 안 읽히기도 해서 액티비티 아래에 둔다.
 * - 상태마다 `sig`: 처음 본 화면의 특징을 후보로, 녹화 중 같은 상태를 다시 지나면 그것도 센다. 자식이 있는 상태는 sig를 두지 않는다
 *   (부모 sig가 한 자식 화면의 것이면 다른 자식 화면에서 부모가 안 맞아 자식까지 못 감).
 * - 전이는 모두 순서대로 `route`, `by: record`, 효과는 자동 판정(4.5).
 * - 끝: 마지막 동작 뒤 새로 나타난 글자가 있으면 그 글자가 보이는 끝 상태(`recentMs`).
 *   없으면 마지막 도착 상태가 녹화에서 처음 본 상태일 때 그것을 끝 상태로 하고 마지막 전이에 `assume`,
 *   아니면(지나온 화면으로 돌아옴, 화면 모름) 조건 없는 끝 상태 `완료`. 이것은 녹화 끝 화면의 특징을 `sig`로 가져
 *   실행 때 끝 화면과 비교해 알아본다(안 맞으면 반응으로 추정 성공).
 */
object RecordToV3 {
    /** 녹화한 화면: 상태 인식용 요약과 화면 지문 이름 */
    data class Screen(val view: ScreenView, val name: String)

    sealed class Act {
        data class Launch(val pkg: String, val fresh: Boolean) : Act()
        /**
         * @param tryEach 글자 없는 같은 id 요소 중 하나: 실행 때 도착할 때까지 차례로 ([Transition.tryEach])
         * @param swipe 누르기 전에 가로 목록을 넘김 ([Transition.swipeToFind]). @param long 길게 누르기
         */
        data class Tap(
            val target: Selector, val scroll: Boolean, val note: String?, val tryEach: Boolean = false,
            val swipe: Boolean = false, val long: Boolean = false,
        ) : Act()
        data object Back : Act()
        /** 넘기기 (카드에서 고름: 넘겨서 화면이 바뀜) */
        data class Scroll(val dir: Action.Scroll.Dir, val within: Selector?) : Act()
        /** 글자 넣기. @param enter 넣은 뒤 키보드 완료·검색 키 */
        data class Input(val text: String, val into: Selector?, val enter: Boolean) : Act()
    }

    /** 동작 하나와 그 직전 화면 (모르면 null: 너무 빨리 누름) */
    data class Step(val act: Act, val before: Screen?)

    class Result(val machine: Machine, val notes: List<String>)

    const val TIMEOUT_MS = 15_000L
    const val SETTLE_MS = 1_500L
    const val VERIFY_RECENT_MS = 20_000L
    const val FINAL = "완료"

    /** 누르기 하나 사이 두 화면의 특징 겹침이 이보다 작으면 내용이 바뀐 것으로 (구조가 같을 때) */
    const val SPLIT_JACCARD = 0.3f

    /** [v]에 한 번만 나오는 안정적인 id [id]의 글자 (없거나 여러 번이거나, 길거나, 글자 없이 숫자·기호뿐이면(좋아요 수) null) */
    fun onceText(v: ScreenView, id: String): String? =
        v.items.filter { it.id == id }.singleOrNull()?.label?.takeIf { it.isNotEmpty() && it.length <= 30 && '\n' !in it && it.any(Char::isLetter) }

    /** 두 화면 모두에 한 번씩 나오는 안정적인 id 중 글자가 바뀐 것, 위에서부터 */
    fun changedIds(a: ScreenView, b: ScreenView): List<String> =
        b.items.sortedBy { it.top }.map { it.id }.filter { it.isNotEmpty() && Selector.isStableId(it) }.distinct()
            .filter { id -> onceText(b, id).let { t -> t != null && onceText(a, id).let { it != null && it != t } } }

    fun jaccard(a: Set<String>, b: Set<String>): Float =
        if (a.isEmpty() && b.isEmpty()) 1f else a.intersect(b).size.toFloat() / a.union(b).size

    /**
     * @param end 녹화를 끝낼 때 화면 (마지막 동작의 도착)
     * @param verify 마지막 동작 뒤 새로 나타난 글자 (끝 확인)
     */
    fun build(id: String, name: String, goal: String, steps: List<Step>, end: Screen?, verify: String?): Result =
        Builder(id, name, goal, steps, end, verify).build()

    private class SB(val name: String, val parent: SB?, val conds: StateConds) {
        val children = LinkedHashMap<String, SB>()
        val views = mutableListOf<ScreenView>()
        var final: FinalKind? = null
        var recentMs = 0L
        val path: String get() = parent?.let { "${it.path}/$name" } ?: name
    }

    private class Builder(
        val id: String, val name: String, val goal: String, val steps: List<Step>, val end: Screen?, val verify: String?,
    ) {
        val notes = mutableListOf<String>()
        val app = steps.firstNotNullOfOrNull { (it.act as? Act.Launch)?.pkg } ?: steps.firstNotNullOfOrNull { it.before?.view?.pkg }
        val top = LinkedHashMap<String, SB>()
        val parents = HashMap<String, SB>()
        val byKey = HashMap<String, SB>()
        var progressNo = 0
        /** 내용 자식 경로 → 구조 상태(부모) 경로 (글자 있는 화면 중간 상태 아래면 그 중간 상태) */
        val contentParent = HashMap<String, String>()
        /** 글자 있는 내용 자식 경로 → 그 중간 상태 경로 */
        val keyedGroup = HashMap<String, String>()

        fun unique(map: Map<String, SB>, base: String): String {
            val clean = base.replace('/', '／').let { if (it.startsWith("@")) "＠" + it.drop(1) else it }.trim().ifBlank { "화면" }
            if (clean !in map) return clean
            var n = 2
            while ("$clean $n" in map) n++
            return "$clean $n"
        }

        fun add(parent: SB?, base: String, conds: StateConds): SB {
            val map = parent?.children ?: top
            return SB(unique(map, base), parent, conds).also { map[it.name] = it }
        }

        /** 화면 이름의 앞부분 (화면 지문 이름 "앱: 제목 [탭]"에서 앱) */
        fun prefix(s: Screen) = s.name.substringBefore(": ").substringBefore(" [").trim().ifEmpty { "화면" }

        fun parentFor(s: Screen): SB {
            val v = s.view
            val key = "${v.pkg}|${v.activity}"
            return parents.getOrPut(key) {
                val otherApp = v.pkg?.takeIf { it != app }
                add(null, prefix(s), StateConds(app = otherApp, activity = v.activity))
            }
        }

        /** 팝업에서 알아볼 버튼 글자: 누른 글자가 아니라 위에서 첫 번째 버튼(같은 팝업은 늘 같은 글자가 되게) */
        fun popupLabel(v: ScreenView): String? = v.items.sortedBy { it.top }
            .filter { it.clickable }.map { it.label }
            .firstOrNull { it.isNotEmpty() && it.length <= 30 && it.none(Char::isDigit) && '\n' !in it }

        /** 구조(앱·액티비티·제목·탭·팝업)로 고른 상태. 내용으로 나누기 전 */
        fun structFor(s: Screen): SB {
            val v = s.view
            val parent = parentFor(s)
            return if (v.popup) {
                val label = popupLabel(v)
                byKey.getOrPut("${parent.path}|popup|$label") {
                    add(parent, if (label != null) "팝업 '$label'" else "팝업", StateConds(popup = true, seen = listOfNotNull(label?.let { Selector(textAny = listOf(it)) })))
                }
            } else if (v.heading == null && v.selected.isEmpty()) {
                parent
            } else {
                val key = listOf(parent.path, v.heading, v.selected.map(ScreenHint::normTab).sorted()).toString()
                byKey.getOrPut(key) {
                    val rest = s.name.removePrefix(prefix(s)).trim().removePrefix(":").trim()
                        .let { if (it.startsWith("[") && it.endsWith("]") && it.count { c -> c == '[' } == 1) it.drop(1).dropLast(1) else it }
                    add(parent, rest.ifEmpty { v.heading ?: v.selected.joinToString() }, StateConds(heading = v.heading, selected = v.selected))
                }
            }
        }

        /** 같은 구조 안의 내용 묶음 */
        inner class Cluster(val first: ScreenView) {
            val views = mutableListOf(first)
            val feats = SigFeatures.frame(first, SigFeatures.SALT).toSet()
        }

        /**
         * 화면마다 최종 상태. 구조로 고른 뒤, 누르기 하나로 구조는 그대로인데 내용이 크게 바뀌면(한 번만 나오는 id의 글자가 바뀜,
         * 또는 특징이 거의 다 바뀜) 그 구조 상태 아래 내용 자식으로 나눈다 (HoYoLAB 게임 바꾸기: 액티비티·탭은 같고 게임 이름 글자만 다름).
         * 자식은 처음 본 화면의 특징 전부를 sig 후보로 갖고, 실행하며 세어 필수만 남는다. 바뀐 글자가 있으면 그 글자를 `seen`으로
         */
        fun assignStates(screens: List<Screen?>): List<SB?> {
            val structs = screens.map { it?.let(::structFor) }
            val clusters = HashMap<SB, MutableList<Cluster>>()
            val assign = arrayOfNulls<Cluster>(screens.size)
            fun selfTap(k: Int) = k > 0 && structs[k] != null && structs[k - 1] === structs[k] && steps.getOrNull(k - 1)?.act is Act.Tap &&
                !screens[k]!!.view.popup && !screens[k - 1]!!.view.popup
            // 나누는 글자 id: 같은 구조 안 누르기마다, 양쪽에 한 번씩 있던 글자 id 중 바뀐 비율이 가장 높은 것(같으면 위쪽).
            // 처음 바뀐 것을 쓰면 홈 탭 → 게임 탭처럼 게임 이름이 없는 화면과의 차이(글 제목 등)가 잡힌다
            val keyIds = HashMap<SB, String>()
            val votes = HashMap<SB, HashMap<String, Pair<Int, Int>>>() // id → (바뀜, 양쪽에 있음)
            val tops = HashMap<String, Int>()
            for (k in screens.indices) {
                if (!selfTap(k)) continue
                val a = screens[k - 1]!!.view
                val v = screens[k]!!.view
                val changed = changedIds(a, v).toSet()
                val m = votes.getOrPut(structs[k]!!) { HashMap() }
                v.items.map { it.id }.filter { it.isNotEmpty() && Selector.isStableId(it) }.distinct()
                    .filter { onceText(a, it) != null && onceText(v, it) != null }
                    .forEach { cid ->
                        val (c, n) = m[cid] ?: (0 to 0)
                        m[cid] = (c + if (cid in changed) 1 else 0) to n + 1
                        tops[cid] = minOf(tops[cid] ?: Int.MAX_VALUE, v.items.first { it.id == cid }.top)
                    }
            }
            for ((sb, m) in votes) m.filterValues { it.first > 0 }.entries
                .sortedWith(compareBy({ -it.value.first.toFloat() / it.value.second }, { tops[it.key] }))
                .firstOrNull()?.let { keyIds[sb] = it.key }
            for ((k, scr) in screens.withIndex()) {
                val sb = structs[k] ?: continue
                val v = scr!!.view
                val list = clusters.getOrPut(sb) { mutableListOf() }
                // 팝업은 나누지 않는다
                if (list.isEmpty() || v.popup) {
                    if (list.isEmpty()) list += Cluster(v) else list[0].views += v
                    assign[k] = list[0]
                    continue
                }
                // 바로 앞 화면이 같은 구조이고 그 사이가 누르기
                val prev = if (selfTap(k)) assign[k - 1] else null
                val chosen: Cluster? = if (prev != null) {
                    val pv = screens[k - 1]!!.view
                    // 사용자가 넘긴 뒤 누른 화면은 특징이 많이 바뀌어도 같은 내용일 수 있어 글자 바뀜만 본다
                    val scrolled = (steps.getOrNull(k)?.act as? Act.Tap)?.scroll == true
                    val changed = changedIds(pv, v)
                    val differs = changed.isNotEmpty() || (!scrolled && jaccard(SigFeatures.frame(pv, SigFeatures.SALT).toSet(), SigFeatures.frame(v, SigFeatures.SALT).toSet()) < SPLIT_JACCARD)
                    if (!differs) prev else match(list - prev, v, keyIds[sb], strict = true)
                } else match(list, v, keyIds[sb], strict = false)
                val c = chosen?.also { it.views += v } ?: Cluster(v).also { list += it }
                assign[k] = c
            }
            // 묶음이 하나면 구조 상태 그대로, 여럿이면 내용 자식
            val stateOf = HashMap<Cluster, SB>()
            for ((sb, list) in clusters) {
                if (list.size == 1) {
                    sb.views += list[0].views
                    stateOf[list[0]] = sb
                    continue
                }
                val keyId = keyIds[sb]
                val texts = list.associateWith { c -> keyId?.let { onceText(c.first, it) } }
                // 그 글자가 없는 화면(HoYoLAB 홈 탭)도 섞였으면, 글자가 있는 화면들을 중간 상태 "'id' 있는 화면"(어느 게임이든) 아래로.
                // 게임 탭을 누르면 마지막에 본 게임이 나와서, 그 누르기의 도착은 특정 게임이 아니라 이 중간 상태다
                val group = if (keyId != null && texts.values.any { it == null } && texts.values.count { it != null } > 1) {
                    add(sb, "'${keyId.substringAfter(":id/")}' 있는 화면", StateConds(seen = listOf(Selector(resourceId = keyId))))
                        .also { g -> contentParent[g.path] = sb.path }
                } else null
                var plain = 0
                for (c in list) {
                    val text = texts[c]
                    val under = if (text != null && group != null) group else sb
                    val child = add(under, text ?: "내용 ${++plain}", StateConds(seen = listOfNotNull(text?.let { Selector(resourceId = keyId, textAny = listOf(it)) })))
                    child.views += c.views
                    stateOf[c] = child
                    contentParent[child.path] = under.path
                    if (under === group) keyedGroup[child.path] = group.path
                }
                notes += "'${sb.path}': 구조는 같고 내용이 다른 화면 ${list.size}개로 나눔" +
                    (keyId?.let { " (글자 '${it.substringAfter(":id/")}')" } ?: " (특징이 거의 다 바뀜)")
            }
            return assign.map { it?.let(stateOf::getValue) }
        }

        /** [v]가 들어갈 묶음. 나누는 글자 id를 알면 그 글자가 같은 묶음만, 그중 특징이 가장 비슷한 것. [strict]면 비슷하지 않으면 새 묶음 */
        fun match(list: List<Cluster>, v: ScreenView, keyId: String?, strict: Boolean): Cluster? {
            val text = keyId?.let { onceText(v, it) }
            val ok = if (keyId != null && text != null) list.filter { onceText(it.first, keyId) == text } else list
            if (keyId != null && text != null && ok.isEmpty()) return null
            val f = SigFeatures.frame(v, SigFeatures.SALT).toSet()
            val best = ok.maxByOrNull { jaccard(it.feats, f) } ?: return null
            return best.takeIf { !strict || (keyId != null && text != null) || jaccard(best.feats, f) >= SPLIT_JACCARD }
        }

        fun progress(): SB = add(null, "#${++progressNo}", StateConds())

        fun build(): Result {
            // 화면마다 상태 (직전 화면을 모르는 동작은 앞 도착 상태에서 출발)
            // 끝 화면은 확인 글자가 없을 때만 상태로 (있으면 끝은 그 글자 상태라 끝 화면 상태는 아무도 안 씀)
            val all = assignStates(steps.map { it.before } + listOfNotNull(end.takeIf { verify == null }))
            val fromStates = all.take(steps.size)
            val endState = all.getOrNull(steps.size)
            val transitions = mutableListOf<Transition>()
            var prevTo: String? = null
            for ((i, st) in steps.withIndex()) {
                val from = when {
                    i == 0 && st.act is Act.Launch -> Machine.START
                    fromStates[i] != null -> fromStates[i]!!.path
                    prevTo != null -> prevTo
                    else -> Machine.START
                }
                // 도착: 다음 동작의 직전 화면, 마지막이면 끝 화면. 모르면 진행 상태
                val to = if (i + 1 < steps.size) (fromStates[i + 1]?.path ?: progress().path) else endState?.path
                val (action, extra) = when (val a = st.act) {
                    is Act.Launch -> Action.Launch(a.pkg, a.fresh) to emptyMap()
                    is Act.Tap -> (if (a.long) Action.LongPress(a.target) else Action.Tap(a.target)) to (a.note?.let { mapOf<String, Any>("_note" to it) } ?: emptyMap())
                    Act.Back -> Action.Back to mapOf<String, Any>("_note" to "녹화 때 휴대폰 뒤로가기 (직접 고름)")
                    is Act.Scroll -> Action.Scroll(a.dir, a.within) to mapOf<String, Any>("_note" to "녹화 때 넘겨서 화면이 바뀜 (직접 고름)")
                    is Act.Input -> Action.Input(a.text, a.into, a.enter) to emptyMap()
                }
                transitions += Transition(
                    id = "t${i + 1}",
                    from = listOf(from),
                    action = action,
                    to = to?.let { listOf(it) },
                    timeoutMs = if (action is Action.Back || action is Action.Scroll) Transition.DEFAULT_TIMEOUT else TIMEOUT_MS,
                    scrollToFind = (st.act as? Act.Tap)?.scroll == true,
                    swipeToFind = (st.act as? Act.Tap)?.swipe == true,
                    tryEach = (st.act as? Act.Tap)?.tryEach == true,
                    settleMs = if (action is Action.Tap || action is Action.LongPress || action is Action.Input) SETTLE_MS else Transition.DEFAULT_SETTLE,
                    route = i + 1,
                    by = By.RECORD,
                    extra = extra,
                )
                prevTo = to
            }

            // 내용 자식: 앱을 켜면 어느 내용이 열릴지 모르고(마지막에 본 게임 등), 차례로 누르기는 어느 내용에서든 된다 → 구조 상태로
            // 그 글자가 없던 화면(다른 탭·다른 화면)에서 글자 있는 내용 자식으로 가는 전이: 어느 내용이 나올지 모름 → 중간 상태로
            for ((i, t) in transitions.withIndex()) {
                var x = t
                if (x.action is Action.Launch) x = x.copy(to = x.to?.map { generateSequence(it) { p -> contentParent[p] }.last() })
                x = x.copy(to = x.to?.map { to ->
                    val g = keyedGroup[to]
                    if (g != null && x.from.none { Machine.within(it, g) }) g else to
                })
                if (x.tryEach) x = x.copy(from = x.from.map { contentParent[it] ?: it })
                transitions[i] = x
            }

            // 끝 상태
            val last = transitions.lastIndex
            if (verify != null) {
                val f = add(null, FINAL, StateConds(seen = listOf(Selector(textContains = listOf(verify.take(20))))))
                f.final = FinalKind.SUCCESS
                f.recentMs = VERIFY_RECENT_MS
                transitions[last] = transitions[last].copy(to = listOf(f.path))
                notes += "끝 확인: 마지막으로 누른 뒤 나타난 글자 '${verify.take(20)}'"
            } else {
                val usedAsFrom = transitions.flatMap { it.from }.toSet()
                val reachedBefore = transitions.dropLast(1).flatMap { it.to.orEmpty() }.toSet()
                if (endState != null && endState.children.isEmpty() && endState.path !in usedAsFrom && endState.path !in reachedBefore) {
                    endState.final = FinalKind.SUCCESS
                    transitions[last] = transitions[last].copy(assume = true)
                    notes += "확인 글자가 없어 마지막 화면 '${endState.path}'을 끝 상태로 (추정 성공)"
                } else {
                    val f = add(null, FINAL, StateConds())
                    f.final = FinalKind.SUCCESS
                    end?.let { f.views += it.view }
                    transitions[last] = transitions[last].copy(to = listOf(f.path), assume = true)
                    notes += "확인 글자가 없고 마지막 화면이 지나온 화면이라 조건 없는 끝 상태" +
                        if (end != null) " (끝 화면과 비교, 안 맞으면 반응으로 추정 성공)" else " (반응이 있으면 추정 성공)"
                }
            }

            val m0 = Machine(
                id = id, name = name, goal = goal, app = app, ai = null, notify = NotifyTexts(), judge = null,
                limits = emptyMap(), states = top.values.map(::toState), transitions = transitions,
            )
            val m = m0.copy(transitions = transitions.map { it.copy(effect = Effects.auto(m0, it)) })
            return Result(m, notes)
        }

        fun toState(sb: SB): MState {
            // 자식이 있는 상태는 sig 없음 (위 설명). 처음 본 화면으로 만들고 다시 본 화면을 센다.
            // 끝 상태는 조건 없는 끝(`완료`)만: 녹화 끝 화면과 비교하는 데 쓴다
            val sig = if (sb.children.isEmpty() && sb.views.isNotEmpty() && (sb.final == null || sb.conds.isEmpty())) {
                sb.views.drop(1).fold(Sig.first(SigFeatures.frame(sb.views[0], SigFeatures.SALT))) { s, v -> s.observe(SigFeatures.of(v, SigFeatures.SALT), SigFeatures.frame(v, SigFeatures.SALT)) }
            } else null
            return MState(
                name = sb.name,
                path = sb.path,
                conds = sb.conds,
                sig = sig,
                final = sb.final,
                recentMs = sb.recentMs,
                children = sb.children.values.map(::toState),
            )
        }
    }
}
