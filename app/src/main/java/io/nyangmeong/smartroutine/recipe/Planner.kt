package io.nyangmeong.smartroutine.recipe

/**
 * 길 고르기 (명세 4.4).
 * 이정표(기본 경로에 있고 효과가 `none`이 아닌 전이)를 `route` 순서대로 지난다.
 * 지금 목표 = 다음 이정표의 출발 상태, 다 지났으면 끝 상태. 목표까지는 (모르는 효과 수, 갈래의 효과 있는 전이 수, 길이) 순으로 가장 좋은 길.
 * 길의 첫 전이 하나만 돌려준다: 실행기는 그것을 실행하고 다시 인식한 뒤 또 묻는다.
 */
class Planner(val m: Machine) {
    sealed interface Next {
        /** [path]의 첫 전이를 실행. [milestone]이면 실행 뒤 다음 이정표로 */
        data class Run(val path: List<Transition>, val milestone: Boolean) : Next {
            val t get() = path.first()
        }

        /** 끝 상태에 있음 */
        data class Finished(val state: MState) : Next

        /** 목표로 가는 길이 없음 → `@any` 전이, 그다음 AI (명세 5.4) */
        data class NoPath(val goal: Set<String>) : Next
    }

    private val effects = m.transitions.associate { it.id to m.effectOf(it) }

    val milestones: List<Transition> = m.transitions.filter { it.route != null && effects[it.id] != Effect.NONE }.sortedBy { it.route }

    private val milestoneIds = milestones.map { it.id }.toSet()
    private val order = m.transitions.withIndex().associate { (i, t) -> t.id to i }

    private val finalGoals = m.allStates.filter { it.final == FinalKind.SUCCESS || it.final == FinalKind.ALREADY }.map { it.path }.toSet()

    fun effect(t: Transition): Effect = effects.getValue(t.id)

    /** 지금 목표: 다음 이정표의 출발 상태들, 다 지났으면 끝 상태들 */
    fun goal(passed: Int): Set<String> = milestones.getOrNull(passed)?.from?.toSet() ?: finalGoals

    /**
     * @param current 지금 상태 경로, 또는 [Machine.START]
     * @param passed 지난 이정표 수
     * @param exclude 반복 제한을 넘은 전이 id (어디서든 안 씀)
     * @param failedAt 실패한 (전이 id, 그때 상태): 요소를 못 찾은 것은 그 상태에서만 뺀다.
     *   공지 팝업에 가려 못 누른 탭은 팝업을 닫은 뒤에는 다시 써야 한다
     */
    fun next(current: String, passed: Int, exclude: Set<String> = emptySet(), failedAt: Set<Pair<String, String>> = emptySet()): Next {
        m.state(current)?.takeIf { it.final != null }?.let { return Next.Finished(it) }
        val ms = milestones.getOrNull(passed)
        val goal = goal(passed)
        // 이정표 자체가 실패했으면 그 출발 상태로 가도 할 수 있는 것이 없다
        if (ms != null && ms.id in exclude) return Next.NoPath(goal)
        if (ms != null && at(current, ms.from)) {
            return if ((ms.id to current) in failedAt) Next.NoPath(goal) else Next.Run(listOf(ms), milestone = true)
        }
        search(current, goal, exclude, failedAt)?.let { return Next.Run(it, milestone = false) }
        // 이정표의 출발 상태가 들어오는 전이 없는 자식(가끔 뜨는 안내·팝업)이면 부모까지는 간다.
        // 부모에서 그 자식이 보이면 인식되고, 안 보이면 실행기가 넘겨 찾기·건너뛰기를 한다
        if (ms != null) {
            val parents = ms.from.flatMap { ancestors(it) }.filter { !Machine.within(current, it) }.toSet()
            if (parents.isNotEmpty()) search(current, parents, exclude, failedAt)?.let { return Next.Run(it, milestone = false) }
        }
        // 도착을 모르는 전이(to 없음·빈 목록)는 길의 마지막으로만: 갈 길이 없을 때 지금 상태에서 시도
        out(current, exclude, failedAt).filter { it.to.isNullOrEmpty() }
            .minWithOrNull(compareBy<Transition>({ if (effect(it) == Effect.UNKNOWN) 1 else 0 }, { branchNeeded(it) }, { order.getValue(it.id) }))
            ?.let { return Next.Run(listOf(it), milestone = false) }
        return Next.NoPath(goal)
    }

    /**
     * 상태가 [froms] 중 하나(또는 그 아래)에 있는지. 부모의 전이는 자식에서도 쓴다.
     * 다만 팝업이 떠 있으면 그 아래 화면은 가려져 있어(접근성으로도 팝업 창만 읽힘) 팝업 바깥 상태의 전이는 못 쓴다
     */
    fun isAt(state: String, froms: Collection<String>) = at(state, froms)

    private fun at(state: String, froms: Collection<String>) = froms.any { f ->
        when (f) {
            Machine.START -> state == Machine.START
            Machine.ANY -> false
            else -> Machine.within(state, f) && !covered(state, f)
        }
    }

    /** 위 상태들 (자신·@start·@any 빼고), 가까운 것부터 */
    private fun ancestors(path: String): List<String> {
        if (path == Machine.START || path == Machine.ANY) return emptyList()
        return generateSequence(path.substringBeforeLast('/', "").ifEmpty { null }) { it.substringBeforeLast('/', "").ifEmpty { null } }.toList()
    }

    /** [state]에서 [base] 사이(base는 빼고)에 팝업 상태가 있는지 */
    private fun covered(state: String, base: String): Boolean {
        var p: String? = state
        while (p != null && p != base) {
            if (m.state(p)?.conds?.popup == true) return true
            p = p.substringBeforeLast('/', "").ifEmpty { null }
        }
        return false
    }

    /** 길 찾기에 쓰는 전이: `@any`·이정표·제외한 것은 뺀다 (이정표는 자기 차례에만) */
    private fun out(state: String, exclude: Set<String>, failedAt: Set<Pair<String, String>>) =
        m.transitions.filter { it.id !in exclude && it.id !in milestoneIds && (it.id to state) !in failedAt && at(state, it.from) }

    private fun branchNeeded(t: Transition) = if (t.route == null && effect(t) == Effect.NEEDED) 1 else 0

    private data class Cost(val unknown: Int, val needed: Int, val length: Int, val penalty: Int, val first: Int) : Comparable<Cost> {
        override fun compareTo(other: Cost) = compareValuesBy(this, other, { it.unknown }, { it.needed }, { it.length }, { it.penalty }, { it.first })
    }

    private fun search(start: String, goal: Set<String>, exclude: Set<String>, failedAt: Set<Pair<String, String>>): List<Transition>? {
        val best = HashMap<String, Pair<Cost, List<Transition>>>()
        best[start] = Cost(0, 0, 0, 0, -1) to emptyList()
        val queue = java.util.PriorityQueue<Pair<Cost, String>>(compareBy { it.first })
        queue += best.getValue(start).first to start
        while (queue.isNotEmpty()) {
            val (cost, node) = queue.poll()!!
            if (best[node]?.first != cost) continue
            val path = best.getValue(node).second
            if (path.isNotEmpty() && goal.any { g -> if (g == Machine.START) node == g else Machine.within(node, g) }) return path
            for (t in out(node, exclude, failedAt)) {
                val to = t.to
                if (to.isNullOrEmpty()) continue
                val stats = t.stats
                val c = Cost(
                    cost.unknown + if (effect(t) == Effect.UNKNOWN) 1 else 0,
                    cost.needed + branchNeeded(t),
                    cost.length + 1,
                    cost.penalty + if (stats != null && stats.fails > stats.uses) 1 else 0,
                    if (cost.first < 0) order.getValue(t.id) else cost.first,
                )
                for (x in to) {
                    val old = best[x]
                    if (old == null || c < old.first) {
                        best[x] = c to path + t
                        queue += c to x
                    }
                }
            }
        }
        return null
    }
}
