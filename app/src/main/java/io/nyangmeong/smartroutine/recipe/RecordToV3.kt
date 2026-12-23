package io.nyangmeong.smartroutine.recipe

/**
 * 녹화 → v3 상태 머신 (명세 10장). 안드로이드 객체 없이 화면 요약([ScreenView])만 받아 단위 테스트한다.
 *
 * - 동작마다 "하기 직전 화면" = `from`, 다음 동작의 직전 화면(마지막이면 녹화 끝 화면) = `to`.
 * - 화면 → 상태: 같은 앱·액티비티는 부모 하나, 제목·선택된 탭이 있으면 그 자식. 같은 구조면 같은 상태.
 * - 팝업은 액티비티 부모의 자식(`popup: true` + 팝업 버튼 글자 하나를 `seen`). 덮인 화면의 제목·탭은 안 읽히기도 해서 액티비티 아래에 둔다.
 * - 상태마다 `sig`: 처음 본 화면의 특징을 후보로, 녹화 중 같은 상태를 다시 지나면 그것도 센다. 자식이 있는 상태는 sig를 두지 않는다
 *   (부모 sig가 한 자식 화면의 것이면 다른 자식 화면에서 부모가 안 맞아 자식까지 못 감).
 * - 전이는 모두 순서대로 `route`, `by: record`, 효과는 자동 판정(4.5).
 * - 끝: 마지막 동작 뒤 새로 나타난 글자가 있으면 그 글자가 보이는 끝 상태(`recentMs`).
 *   없으면 마지막 도착 상태가 녹화에서 처음 본 상태일 때 그것을 끝 상태로 하고 마지막 전이에 `assume`,
 *   아니면(지나온 화면으로 돌아옴, 화면 모름) 조건 없는 끝 상태 `완료`.
 */
object RecordToV3 {
    /** 녹화한 화면: 상태 인식용 요약과 화면 지문 이름 */
    data class Screen(val view: ScreenView, val name: String)

    sealed class Act {
        data class Launch(val pkg: String, val fresh: Boolean) : Act()
        data class Tap(val target: Selector, val scroll: Boolean, val note: String?) : Act()
        data object Back : Act()
    }

    /** 동작 하나와 그 직전 화면 (모르면 null: 너무 빨리 누름) */
    data class Step(val act: Act, val before: Screen?)

    class Result(val machine: Machine, val notes: List<String>)

    const val TIMEOUT_MS = 15_000L
    const val SETTLE_MS = 1_500L
    const val VERIFY_RECENT_MS = 20_000L
    const val FINAL = "완료"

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
        var direct = false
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

        fun stateFor(s: Screen): SB {
            val v = s.view
            val parent = parentFor(s)
            val sb = if (v.popup) {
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
            sb.views += v
            sb.direct = true
            return sb
        }

        fun progress(): SB = add(null, "#${++progressNo}", StateConds())

        fun build(): Result {
            // 화면마다 상태 (직전 화면을 모르는 동작은 앞 도착 상태에서 출발)
            val fromStates = steps.map { st -> st.before?.let(::stateFor) }
            // 끝 화면은 확인 글자가 없을 때만 상태로 (있으면 끝은 그 글자 상태라 끝 화면 상태는 아무도 안 씀)
            val endState = if (verify == null) end?.let(::stateFor) else null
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
                    is Act.Tap -> Action.Tap(a.target) to (a.note?.let { mapOf<String, Any>("_note" to it) } ?: emptyMap())
                    Act.Back -> Action.Back to mapOf<String, Any>("_note" to "녹화 때 휴대폰 뒤로가기 (직접 고름)")
                }
                transitions += Transition(
                    id = "t${i + 1}",
                    from = listOf(from),
                    action = action,
                    to = to?.let { listOf(it) },
                    timeoutMs = if (action is Action.Back) Transition.DEFAULT_TIMEOUT else TIMEOUT_MS,
                    scrollToFind = (st.act as? Act.Tap)?.scroll == true,
                    settleMs = if (action is Action.Tap) SETTLE_MS else Transition.DEFAULT_SETTLE,
                    route = i + 1,
                    by = By.RECORD,
                    extra = extra,
                )
                prevTo = to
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
                    transitions[last] = transitions[last].copy(to = listOf(f.path), assume = true)
                    notes += "확인 글자가 없고 마지막 화면이 지나온 화면이라 조건 없는 끝 상태 (반응이 있으면 추정 성공)"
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
            // 자식이 있는 상태는 sig 없음 (위 설명). 처음 본 화면으로 만들고 다시 본 화면을 센다
            val sig = if (sb.children.isEmpty() && sb.views.isNotEmpty() && sb.final == null) {
                sb.views.drop(1).fold(Sig.first(SigFeatures.of(sb.views[0], id))) { s, v -> s.observe(SigFeatures.of(v, id)) }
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
