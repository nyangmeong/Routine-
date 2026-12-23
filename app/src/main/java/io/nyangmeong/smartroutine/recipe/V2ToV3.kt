package io.nyangmeong.smartroutine.recipe

import org.json.JSONArray
import org.json.JSONObject

/**
 * v2 레시피(단계 목록 + 화면 표) → v3 상태 머신 (명세 8장).
 *
 * - 단계의 화면(`screen`) → 상태. 같은 액티비티는 부모 하나로 묶고, 제목·탭·팝업이 있으면 자식.
 * - 최상위 동작 단계 → 기본 경로(`route`) 전이. 다음 단계의 화면이 도착 상태.
 *   화면을 모르는 단계 사이는 진행 상태(`#1`, `#2` …)로 잇는다.
 * - `ifSeen` 블록·`optional` 누르기 → 조건 글자가 보이는 자식 상태(`'글자' 보임`) + 그 상태에서 나가는 갈래 전이.
 * - 마지막 `verify` → 끝 상태 `완료`. 그 뒤 단계(홈·스크린샷 등)는 v3에 자리가 없어 빼고 [Result.notes]에 남긴다.
 * - `screenshot`·`wait`·`waitAppUpdated` → 앞 전이의 `then`.
 */
object V2ToV3 {
    class Result(val machine: Machine, val notes: List<String>)

    fun convert(v2: JSONObject): Result = Builder(RecipeJson.expand(v2)).build()

    private class SB(val name: String, val parent: SB?, val conds: StateConds) {
        val children = LinkedHashMap<String, SB>()
        var final: FinalKind? = null
        var recentMs = 0L
        val path: String get() = parent?.let { "${it.path}/$name" } ?: name
    }

    private class TB(
        val from: String, val action: Action, val route: Int?, val by: By,
        val timeoutMs: Long = Transition.DEFAULT_TIMEOUT, val scrollToFind: Boolean = false, val settleMs: Long = Transition.DEFAULT_SETTLE,
        val note: String? = null,
    ) {
        val to = mutableListOf<String>()
        var resolved = false
        val then = mutableListOf<Then>()
        var assume = false
    }

    /** 한 줄의 단계들을 따라가는 위치 (최상위 또는 조건 블록 안) */
    private class Walk(var cur: String, val branch: Boolean, val by: By) {
        /** 도착 상태가 아직 안 정해진 전이들 (다음 단계가 정함) */
        val pend = mutableListOf<TB>()
        /** 다음 단계의 출발을 이 상태로 (조건 블록 첫 단계, 중간 확인 뒤) */
        var force: String? = null
        var last: TB? = null
        var done = false
    }

    private class Builder(val o: JSONObject) {
        val recipe = RecipeParser.parse(o.toString(), "변환할 레시피 ${o.optString("id")}")
        val app = recipe.steps.firstNotNullOfOrNull { s ->
            when (s) {
                is Step.Launch -> s.packageName
                is Step.Open -> s.packageName
                else -> null
            }
        }
        val top = LinkedHashMap<String, SB>()
        val parents = HashMap<String, SB>()
        val byHint = HashMap<String, SB>()
        val ts = mutableListOf<TB>()
        val notes = mutableListOf<String>()
        var progressNo = 0
        var routeNo = 0
        val mainBy = if (recipe.id.startsWith("rec_")) By.RECORD else By.USER

        fun unique(map: Map<String, SB>, base: String): String {
            val clean = base.replace('/', '／').let { if (it.startsWith("@")) "＠" + it.drop(1) else it }.ifBlank { "화면" }
            if (clean !in map) return clean
            var n = 2
            while ("$clean $n" in map) n++
            return "$clean $n"
        }

        fun add(parent: SB?, base: String, conds: StateConds): SB {
            val map = parent?.children ?: top
            val sb = SB(unique(map, base), parent, conds)
            map[sb.name] = sb
            return sb
        }

        fun stateFor(h: ScreenHint): SB {
            val popup = h.name.startsWith("팝업 창")
            val key = listOf(h.activity, ScreenHint.normHeading(h.heading), h.selected.map(ScreenHint::normTab).sorted(), popup).toString()
            byHint[key]?.let { return it }
            val prefix = h.name.substringBefore(": ").substringBefore(" [").trim().ifEmpty { "화면" }
            val parent = h.activity?.let { a -> parents.getOrPut(a) { add(null, if (popup) "화면" else prefix, StateConds(activity = a)) } }
            val plain = h.heading == null && h.selected.isEmpty() && !popup
            val sb = if (plain && parent != null) parent else {
                val rest = h.name.removePrefix(prefix).trim().removePrefix(":").trim()
                    .let { if (it.startsWith("[") && it.endsWith("]") && it.count { c -> c == '[' } == 1) it.drop(1).dropLast(1) else it }
                add(
                    parent,
                    if (popup) "팝업" else rest.ifEmpty { h.name },
                    StateConds(heading = h.heading, selected = h.selected, popup = if (popup) true else null),
                )
            }
            byHint[key] = sb
            return sb
        }

        fun progress(): String = add(null, "#${++progressNo}", StateConds()).path

        fun label(t: Selector) = t.textAny.firstOrNull() ?: t.textContains.firstOrNull() ?: t.resourceId?.substringAfter(":id/") ?: t.className ?: "조건"

        fun resolve(w: Walk, to: String) {
            w.pend.forEach { it.to += to; it.resolved = true }
            w.pend.clear()
        }

        fun fromFor(w: Walk, screen: ScreenHint?): String {
            w.force?.let { f ->
                w.force = null
                resolve(w, f)
                return f
            }
            if (screen != null) return stateFor(screen).path.also { resolve(w, it) }
            if (w.pend.isEmpty()) return w.cur
            return progress().also { resolve(w, it) }
        }

        fun transition(w: Walk, action: Action, screen: ScreenHint?, timeoutMs: Long = Transition.DEFAULT_TIMEOUT, scroll: Boolean = false, settleMs: Long = Transition.DEFAULT_SETTLE, note: String? = null) {
            val from = fromFor(w, screen)
            val t = TB(from, action, if (w.branch) null else ++routeNo, w.by, timeoutMs, scroll, settleMs, note)
            ts += t
            w.pend += t
            w.cur = from
            w.last = t
        }

        fun then(w: Walk, x: Then) {
            val last = w.last
            if (last != null && last in w.pend) last.then += x
            else transition(w, Action.Wait(0), null).also { w.last!!.then += x }
        }

        /** 조건 블록: [target]이 보이는 상태 B를 만들고 안쪽 단계를 B에서 나가는 갈래로 */
        fun conditional(w: Walk, target: Selector, inner: List<Step>, innerNotes: List<JSONObject?>, next: Step?, by: By) {
            val hint = inner.firstNotNullOfOrNull { screenOf(it) } ?: next?.let(::screenOf)
            val parent = hint?.let(::stateFor)
            val b = add(parent, "'${label(target)}' 보임", StateConds(seen = listOf(target)))
            // 블록 앞 전이는 블록 화면으로 갈 수도 있다
            w.pend.forEach { it.to += b.path }
            val iw = Walk(b.path, branch = true, by = by)
            iw.force = b.path
            walk(iw, inner, innerNotes)
            w.pend += iw.pend
        }

        fun screenOf(s: Step): ScreenHint? = when (s) {
            is Step.Tap -> s.screen
            is Step.Verify -> s.screen
            else -> null
        }

        fun walk(w: Walk, steps: List<Step>, stepNotes: List<JSONObject?>) {
            val lastVerify = if (w.branch) -1 else steps.indexOfLast { it is Step.Verify }
            for ((i, s) in steps.withIndex()) {
                if (w.done) {
                    notes += "확인(끝) 뒤 단계를 뺌: ${s.label}"
                    continue
                }
                val note = stepNotes.getOrNull(i)
                val next = steps.getOrNull(i + 1)
                when (s) {
                    is Step.Launch -> transition(w, Action.Launch(s.packageName, s.fresh), null, s.timeoutMs)
                    is Step.Open -> transition(w, Action.Open(s.url, s.packageName), null, s.timeoutMs)
                    is Step.Tap -> if (s.optional) {
                        conditional(w, s.target, listOf(s.copy(optional = false)), listOf(note), next, w.by)
                    } else {
                        transition(w, Action.Tap(s.target), s.screen, s.timeoutMs, s.scroll, s.settleMs, note?.optString("_note")?.ifBlank { null })
                    }
                    Step.Back -> transition(w, Action.Back, null)
                    Step.Home -> transition(w, Action.Home, null)
                    is Step.Scroll -> transition(w, Action.Scroll(s.forward), null)
                    is Step.Wait -> then(w, Then.Wait(s.ms))
                    is Step.WaitAppUpdated -> then(w, Then.WaitAppUpdated(s.packageName, s.timeoutMs))
                    Step.Screenshot -> then(w, Then.Screenshot)
                    is Step.IfSeen -> {
                        val ai = note?.optString("note")?.startsWith("AI") == true || note?.optString("_note")?.startsWith("AI") == true
                        val inner = note?.optJSONArray("steps")
                        conditional(w, s.target, s.steps, (0 until s.steps.size).map { inner?.optJSONObject(it) }, next, if (ai) By.AI else w.by)
                    }
                    is Step.Verify -> {
                        val parent = s.screen?.let(::stateFor)
                        if (i == lastVerify) {
                            val f = add(parent, "완료", StateConds(seen = listOf(s.target)))
                            f.final = FinalKind.SUCCESS
                            f.recentMs = s.recentMs
                            resolve(w, f.path)
                            w.done = true
                        } else {
                            val c = add(parent, "'${label(s.target)}' 확인", StateConds(seen = listOf(s.target)))
                            resolve(w, c.path)
                            w.force = c.path
                            w.cur = c.path
                        }
                    }
                }
            }
        }

        fun build(): Result {
            val stepsJson = o.optJSONArray("steps") ?: JSONArray()
            val main = Walk(Machine.START, branch = false, by = mainBy)
            walk(main, recipe.steps, (0 until recipe.steps.size).map { stepsJson.optJSONObject(it) })
            if (top.values.flatMap { all(it) }.none { it.final != null }) {
                // 확인 단계가 없던 레시피: 마지막 동작 뒤를 끝으로, 증거가 없으니 반응이 있으면 추정 성공
                val f = add(null, "완료", StateConds())
                f.final = FinalKind.SUCCESS
                main.pend.forEach { it.assume = true }
                resolve(main, f.path)
                notes += "확인 단계가 없어 마지막 동작 뒤를 끝 상태로 (추정 성공)"
            }
            val states = top.values.map(::toState)
            val draft = ts.mapIndexed { i, t ->
                Transition(
                    id = "t${i + 1}",
                    from = listOf(t.from),
                    action = t.action,
                    to = if (t.resolved || t.to.isNotEmpty()) t.to.distinct() else null,
                    then = t.then.toList(),
                    assume = t.assume,
                    timeoutMs = t.timeoutMs,
                    scrollToFind = t.scrollToFind,
                    settleMs = t.settleMs,
                    route = t.route,
                    by = t.by,
                    extra = t.note?.let { mapOf("_note" to it) } ?: emptyMap(),
                )
            }
            val m0 = Machine(
                id = recipe.id, name = recipe.name, goal = recipe.goal, app = app, ai = recipe.ai, notify = recipe.notify,
                judge = null, limits = emptyMap(), states = states, transitions = draft,
                extra = o.keys().asSequence().filter { it.startsWith("_") }.associateWith { o.get(it) },
            )
            val m = m0.copy(transitions = draft.map { it.copy(effect = Effects.auto(m0, it)) })
            return Result(m, notes)
        }

        fun all(sb: SB): List<SB> = listOf(sb) + sb.children.values.flatMap(::all)

        fun toState(sb: SB): MState = MState(
            name = sb.name,
            path = sb.path,
            conds = sb.conds,
            final = sb.final,
            recentMs = sb.recentMs,
            children = sb.children.values.map(::toState),
        )
    }
}
