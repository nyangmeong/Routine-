package io.nyangmeong.smartroutine.recipe

import java.text.SimpleDateFormat
import java.util.Locale

/**
 * v3 편집 화면이 쓰는 계산 (명세 11장). 파일을 쓰지 않는 순수 함수라 단위 테스트한다.
 * - [route]: `@start`에서 끝 상태까지 지금 고를 길 + 그 길의 상태에서 나가는 갈래
 * - 전이 고치기·지우기, 효과 바꾸기
 * - 상태 이름 바꾸기(전이의 from·to도), `t:` 특징을 조건으로, 특징 다시 배우기, 특징 빼고 내보내기
 * - [unused]: 길에 쓰이지 않고 30일 넘게 안 쓴 갈래
 */
object MachineEdit {
    /** 경로 보기 한 줄: 길의 전이([branch] = false) 또는 그 앞 상태에서 나가는 갈래 */
    data class Line(val t: Transition, val branch: Boolean, val milestone: Boolean)

    class Route(val lines: List<Line>, val reachesEnd: Boolean, val stuckAt: String?)

    const val UNUSED_DAYS = 30

    /**
     * 실행기가 지금 고를 길을 그대로 따라간다(도착은 전이의 첫 `to`라고 본다).
     * 길이 지나는 상태(와 그 자식)에서 나가는 다른 전이는 그 줄 앞에 갈래로 넣는다
     */
    fun route(m: Machine): Route {
        val p = Planner(m)
        val lines = mutableListOf<Line>()
        val shown = HashSet<String>()
        var cur = Machine.START
        var passed = 0
        val seenStates = HashSet<String>()
        repeat(m.transitions.size + 5) {
            val n = p.next(cur, passed)
            val next = (n as? Planner.Next.Run)?.t
            // 이 상태(와 자식)에서 나가는 갈래를 먼저. 길이 갈래를 쓰면 그 줄은 길로
            if (seenStates.add(cur)) {
                m.transitions.filter { o -> o.id != next?.id && o.id !in shown && o.route == null && fromHere(o, cur) }
                    .forEach { o -> lines += Line(o, true, false); shown += o.id }
            }
            when (n) {
                is Planner.Next.Finished -> return Route(lines + rest(m, shown), true, null)
                is Planner.Next.NoPath -> {
                    // 도착이 부모 상태(출석 페이지)이고 목표가 그 자식(출석 전)이면 실행 때는 자식으로 인식된다
                    val child = n.goal.firstOrNull { g -> g != cur && Machine.within(g, cur) }
                        ?: return Route(lines + rest(m, shown), false, cur)
                    cur = child
                }
                is Planner.Next.Run -> {
                    val t = n.t
                    if (t.id !in shown) lines += Line(t, false, n.milestone)
                    shown += t.id
                    if (n.milestone) passed++
                    cur = t.to?.firstOrNull() ?: return Route(lines + rest(m, shown), false, cur)
                }
            }
        }
        return Route(lines + rest(m, shown), false, cur)
    }

    /** 길에 안 나온 전이 (뒤에 갈래로) */
    private fun rest(m: Machine, shown: Set<String>) = m.transitions.filter { it.id !in shown }.map { Line(it, true, false) }

    private fun fromHere(t: Transition, state: String) =
        t.from.any { f -> f == state || (f != Machine.START && f != Machine.ANY && Machine.within(state, f)) || Machine.within(f, state) }

    fun replace(m: Machine, t: Transition): Machine = m.copy(transitions = m.transitions.map { if (it.id == t.id) t else it })

    fun setEffect(m: Machine, id: String, e: Effect): Machine = m.copy(transitions = m.transitions.map { if (it.id == id) it.copy(effect = e) else it })

    /** 화면을 바꾸지 않는 동작: 넣어도 같은 상태에 머문다 (글자 넣기·넘기기·기다리기) */
    fun staysOnScreen(a: Action) = a is Action.Input || a is Action.Scroll || a is Action.Wait

    /**
     * 템플릿으로 만든 동작을 전이 [beforeId] 앞에 넣는다 (사용자 전이). 넣은 전이의 id와 함께 돌려준다.
     * - 화면을 바꾸지 않는 동작([staysOnScreen])은 그 전이의 출발 상태에서 출발 상태로.
     * - 화면을 바꾸는 동작은 도착을 아직 모르므로 **새 진행 상태**(조건 없음)로 가고, [beforeId]는 그 새 상태에서 출발한다.
     *   진행 상태는 실행 때 화면 확인 없이 지나가고, 확실한 성공에서 그때 본 화면을 배운다 ([Learner.learnProgress]).
     * 기본 경로 전이 앞이면 같은 번호를 받고 뒤 번호가 하나씩 밀린다
     */
    fun insertBefore(m: Machine, beforeId: String, action: Action): Pair<Machine, String> {
        val q = m.transitions.firstOrNull { it.id == beforeId } ?: error("전이 '$beforeId' 없음")
        require(Machine.START !in q.from && Machine.ANY !in q.from) { "앱 실행 앞에는 넣을 수 없음" }
        val id = nextId(m)
        val stays = staysOnScreen(action)
        var states = m.states
        val to: List<String>
        if (stays) {
            to = q.from
        } else {
            var name = "새 화면"
            var k = 2
            while (m.allStates.any { it.path == name }) name = "새 화면 ${k++}"
            states = states + MState(name = name, path = name, conds = StateConds())
            to = listOf(name)
        }
        val n = Transition(id = id, from = q.from, action = action, to = to, route = q.route, by = By.USER)
        val ts = m.transitions.flatMap { t ->
            val shifted = if (q.route != null && t.route != null && t.route >= q.route) t.copy(route = t.route + 1) else t
            val moved = if (t.id == q.id && !stays) shifted.copy(from = to) else shifted
            if (t.id == q.id) listOf(n, moved) else listOf(moved)
        }
        return m.copy(states = states, transitions = ts) to id
    }

    /** 다음 전이 id (t + 가장 큰 번호 + 1) */
    fun nextId(m: Machine): String =
        "t" + ((m.transitions.mapNotNull { it.id.removePrefix("t").toIntOrNull() }.maxOrNull() ?: 0) + 1)

    /**
     * 녹화 없이 만드는 새 레시피: 앱 실행 → 앱 화면(진행 상태)에서 [label] 누르기 → 완료(조건 없는 끝, 추정 성공).
     * 그 뒤 편집 화면에서 누를 글자를 고치고 [insertBefore]로 단계를 넣는다
     */
    fun skeleton(id: String, name: String, pkg: String, appName: String, label: String): Machine {
        val app = appName.replace('/', '／').ifBlank { "앱" }
        return Machine(
            id = id, name = name, goal = "$appName 에서 '$label' 누르기", app = pkg, ai = null, notify = NotifyTexts(), judge = null,
            limits = emptyMap(),
            states = listOf(
                MState(name = app, path = app, conds = StateConds()),
                MState(name = "완료", path = "완료", conds = StateConds(), final = FinalKind.SUCCESS),
            ),
            transitions = listOf(
                Transition(id = "t1", from = listOf(Machine.START), action = Action.Launch(pkg), to = listOf(app), route = 1),
                Transition(id = "t2", from = listOf(app), action = Action.Tap(Selector(textAny = listOf(label))), to = listOf("완료"), route = 2),
            ),
        )
    }

    /** 기본 경로 전이를 지우면 뒤 번호를 당긴다 */
    fun deleteTransition(m: Machine, id: String): Machine {
        val gone = m.transitions.firstOrNull { it.id == id } ?: return m
        return m.copy(transitions = m.transitions.filter { it.id != id }.map { t ->
            if (gone.route != null && t.route != null && t.route > gone.route) t.copy(route = t.route - 1) else t
        })
    }

    /**
     * 길에 쓰이지 않고 [UNUSED_DAYS]일 넘게 안 쓴 갈래. 한 번도 안 쓴 갈래는 언제 생겼는지 몰라 넣지 않는다
     * (월요일에만 나오는 동의처럼 드물게 쓰는 갈래를 지우지 않게)
     */
    fun unused(m: Machine, today: String): List<Transition> {
        val fmt = SimpleDateFormat("yyyy-MM-dd", Locale.US)
        val now = runCatching { fmt.parse(today)!!.time }.getOrNull() ?: return emptyList()
        val onPath = route(m).lines.filter { !it.branch }.map { it.t.id }.toSet()
        return m.transitions.filter { t ->
            if (t.route != null || t.id in onPath) return@filter false
            val last = t.stats?.last?.let { runCatching { fmt.parse(it)!!.time }.getOrNull() } ?: return@filter false
            now - last > UNUSED_DAYS * 24L * 3600 * 1000
        }
    }

    // ── 상태 ──

    private fun mapStates(states: List<MState>, f: (MState) -> MState): List<MState> = states.map { s -> f(s).let { it.copy(children = mapStates(it.children, f)) } }

    /** 이름 바꾸기: 그 상태와 자식들의 경로, 전이의 from·to를 함께 고친다. 형제와 같은 이름·'/'·'@'는 안 됨 */
    fun rename(m: Machine, path: String, newName: String): Result<Machine> = runCatching {
        val s = m.state(path) ?: error("상태 '$path' 없음")
        val name = newName.trim()
        require(name.isNotEmpty() && '/' !in name && !name.startsWith("@")) { "이름은 비우거나 '/'를 넣거나 '@'로 시작할 수 없음" }
        if (name == s.name) return@runCatching m
        val sibs = s.parentPath?.let { m.state(it)?.children } ?: m.states
        require(sibs.none { it.name == name }) { "같은 자리에 '$name' 상태가 이미 있음" }
        val newPath = s.parentPath?.let { "$it/$name" } ?: name
        fun move(p: String) = if (p == path) newPath else if (p.startsWith("$path/")) newPath + p.removePrefix(path) else p
        fun fix(list: List<MState>): List<MState> = list.map { x ->
            x.copy(name = if (x.path == path) name else x.name, path = move(x.path), children = fix(x.children))
        }
        m.copy(
            states = fix(m.states),
            transitions = m.transitions.map { t -> t.copy(from = t.from.map(::move), to = t.to?.map(::move)) },
        )
    }

    /** `t:글자` 특징을 굳은 조건 `seen`으로 올린다 (sig에서는 뺀다) */
    fun toCondition(m: Machine, path: String, feature: String): Machine {
        require(feature.startsWith("t:")) { "글자 특징(t:)만 조건으로 올릴 수 있음" }
        val label = feature.removePrefix("t:")
        return m.copy(states = mapStates(m.states) { s ->
            if (s.path != path) s else s.copy(
                conds = if (s.conds.seen.any { it.textAny == listOf(label) }) s.conds else s.conds.copy(seen = s.conds.seen + Selector(textAny = listOf(label))),
                sig = s.sig?.let { g -> Sig(g.n, LinkedHashMap(g.f - feature)) },
            )
        })
    }

    /** 특징 다시 배우기: 센 것을 비운다. 다음 확실한 방문부터 새로 센다 (sig가 없어지면 배우지 않으므로 빈 sig로) */
    fun relearn(m: Machine, path: String): Machine =
        m.copy(states = mapStates(m.states) { s -> if (s.path == path) s.copy(sig = Sig(0, LinkedHashMap())) else s })

    /** 남에게 보낼 사본: 화면 특징(sig)과 사용 기록(stats)을 뺀다. 굳은 조건과 전이는 그대로 */
    fun withoutSig(m: Machine): Machine = m.copy(
        states = mapStates(m.states) { it.copy(sig = null) },
        transitions = m.transitions.map { it.copy(stats = null) },
    )
}
