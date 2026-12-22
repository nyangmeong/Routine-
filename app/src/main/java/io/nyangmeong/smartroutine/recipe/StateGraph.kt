package io.nyangmeong.smartroutine.recipe

import java.util.PriorityQueue

/**
 * 레시피 하나의 상태 머신: 화면(노드)과 그 화면에서 누른 것으로 간 화면(간선). **레시피 JSON에서 만든다** ([fromRecipe]).
 *
 * - 노드: 단계에 적힌 화면(`screen`, ScreenHint: 액티비티·제목·선택된 탭). 비슷한 화면은 [ScreenHint.sameScreen]으로 한 노드에 모은다
 * - 간선: 누르기 단계의 화면 → 다음으로 화면이 적힌 단계의 화면. 조건 블록 안 단계도 이어서 그린다.
 *   블록을 건너뛸 때는 조건을 본 화면(= 블록 첫 단계 화면)에 그대로 있으므로 따로 길을 만들지 않는다. 첫 화면을 모를 때만 블록 뒤로 바로 잇는다
 * - 화면은 녹화 때 적고, 성공한 실행이 실제로 본 화면으로 고친다. AI가 찾아 레시피에 넣은 단계(헤맨 길 포함)도 화면이 적혀 그대로 그려진다
 * - 따로 저장하는 파일이 없다: 그림·경로 최적화·JSON이 늘 같은 것을 본다
 *
 * [optimize]: 레시피에서 **이동만 하는 누르기**([isNav]: 탭 바꾸기, ←/뒤로)가 이어진 구간마다
 * 시작 화면 → 구간 다음 화면의 가장 짧은 길(이동 간선만)을 찾아 원래보다 짧으면 바꿔 끼운다.
 * 그 밖의 누르기(버튼·카드·동의·좋아요 등)는 화면을 바꾸든 안 바꾸든 무언가를 했을 수 있으므로 지우지도, 지름길로 쓰지도 않는다.
 * 조건·대기·확인·건너뛸 수 있는 단계도 경계라 그대로 둔다.
 *
 * [T]는 간선에 붙은 단계 내용 (앱에서는 단계 JSON, 테스트에서는 글자)
 */
class StateGraph<T>(
    val nodes: MutableList<Node> = mutableListOf(),
    val edges: MutableList<Edge<T>> = mutableListOf(),
) {
    data class Node(val id: String, val hint: ScreenHint)

    /** [count] = 레시피 안에서 같은 누르기가 나온 횟수 */
    data class Edge<T>(val from: String, val to: String, val sig: String, val step: T, val count: Int)

    /** 최적화 결과의 한 단계: 원래 단계 그대로이거나, 그래프에서 가져온 누르기 */
    sealed class Item<out T> {
        data class Keep(val index: Int) : Item<Nothing>()
        data class FromGraph<T>(val edge: Edge<T>, val fromName: String) : Item<T>()
    }

    /** 바꾼 구간: 원래 [first]~[last] 단계 → [replacement]개 */
    data class Change(val first: Int, val last: Int, val replacement: Int, val path: String)

    data class Result<T>(val items: List<Item<T>>, val changes: List<Change>) {
        val removed get() = changes.sumOf { (it.last - it.first + 1) - it.replacement }
    }

    companion object {
        fun plainTap(s: Step) = s is Step.Tap && !s.optional

        /** 단계에 적힌 화면 (누르기: 누르는 화면, 확인: 확인하는 화면) */
        fun screenOf(s: Step): ScreenHint? = when (s) {
            is Step.Tap -> s.screen
            is Step.Verify -> s.screen
            else -> null
        }

        /** 맨 위 단계마다 적힌 화면 ([optimize]의 pre) */
        fun screens(steps: List<Step>): List<ScreenHint?> = steps.map(::screenOf)

        /**
         * 레시피 단계로 상태 머신을 만든다. [payload]는 단계 위치([2] = 3번째, [1, 0] = 2번째 조건 블록 안 1번째)의 단계 내용.
         * 화면이 안 적힌 누르기, 앱 실행·링크·뒤로·홈은 길을 끊는다 (어디서 어디로 갔는지 모름)
         */
        fun <T> fromRecipe(steps: List<Step>, payload: (List<Int>) -> T): StateGraph<T> {
            val g = StateGraph<T>()
            class Tail(val from: ScreenHint, val sig: String, val path: List<Int>)
            fun walk(list: List<Step>, prefix: List<Int>, tailsIn: List<Tail>): List<Tail> {
                var tails = tailsIn
                list.forEachIndexed { k, s ->
                    val path = prefix + k
                    when (s) {
                        is Step.Tap, is Step.Verify -> {
                            val h = screenOf(s)
                            if (h != null) tails.forEach { t -> g.observe(t.from, h, t.sig, payload(t.path)) }
                            tails = if (s is Step.Tap && h != null) listOf(Tail(h, signature(s), path)) else emptyList()
                        }
                        // 블록을 다 하고 나오는 길. 건너뛰면 조건을 본 화면(블록 첫 화면)에 머물므로 그 화면을 알면 건너뛰는 길은 없다
                        // (설정 → 폰 정보 → [소프트웨어 정보] 블록에서 '설정 → 소프트웨어 정보' 같은 없는 길이 생겼다, QA.md S)
                        is Step.IfSeen -> {
                            val entryKnown = s.steps.firstOrNull()?.let(::screenOf) != null
                            tails = (if (entryKnown) emptyList() else tails) + walk(s.steps, path, tails)
                        }
                        is Step.Wait, is Step.Screenshot, is Step.Scroll, is Step.WaitAppUpdated -> Unit
                        else -> tails = emptyList()
                    }
                }
                return tails
            }
            walk(steps, emptyList(), emptyList())
            return g
        }

        /**
         * 이동만 하는 누르기인지: 누른 글자가 다음 화면에서 새로 선택된 탭이 됐거나(탭 바꾸기), ←/뒤로 버튼.
         * 다른 화면으로 가는 버튼·카드는 무언가를 바꿨을 수 있어(동의, 받기, 구독) 이동으로 보지 않는다
         */
        fun isNav(sig: String, a: ScreenHint, b: ScreenHint): Boolean {
            val raw = sig.substringBefore('#').trim()
            if (raw.isEmpty()) return false
            if (raw in ScreenHint.BACK_LABELS) return true
            val label = ScreenHint.normTab(raw)
            return b.selected.any { ScreenHint.normTab(it) == label } && a.selected.none { ScreenHint.normTab(it) == label }
        }

        /** 간선이 같은 누르기인지 가르는 표시: 찾을 글자의 첫 값, 없으면 id·클래스 */
        fun signature(s: Step): String = (s as? Step.Tap)?.target?.let { t ->
            t.textAny.firstOrNull() ?: t.textContains.firstOrNull() ?: t.resourceId ?: t.className
        }.orEmpty() + ((s as? Step.Tap)?.target?.index?.takeIf { it > 0 }?.let { "#$it" } ?: "")
    }

    /** [h]와 같은 화면 노드. 없으면 [create]일 때 만든다 */
    fun node(h: ScreenHint, create: Boolean): Node? =
        nodes.firstOrNull { it.hint.sameScreen(h) }
            ?: if (create) Node("n${(nodes.maxOfOrNull { it.id.drop(1).toIntOrNull() ?: 0 } ?: 0) + 1}", h).also { nodes += it } else null

    /** [a]에서 [sig]를 누르니 [b]. 화면이 그대로면 넣지 않는다. 같은 누르기가 또 나오면 횟수만 는다 */
    fun observe(a: ScreenHint, b: ScreenHint, sig: String, payload: T): Boolean {
        if (sig.isEmpty() || a.sameScreen(b)) return false
        val from = node(a, true)!!.id
        val to = node(b, true)!!.id
        val k = edges.indexOfFirst { it.from == from && it.to == to && it.sig == sig }
        if (k >= 0) edges[k] = edges[k].copy(count = edges[k].count + 1)
        else edges += Edge(from, to, sig, payload, 1)
        return true
    }

    /**
     * 레시피를 그래프로 줄인다. [pre] = 맨 위 단계마다 적힌 화면 ([screens]).
     */
    fun optimize(steps: List<Step>, pre: List<ScreenHint?>): Result<T> {
        val n = steps.size
        fun navAt(k: Int): Boolean {
            val a = pre[k] ?: return false
            val b = pre.getOrNull(k + 1) ?: return false
            return plainTap(steps[k]) && !a.sameScreen(b) && isNav(signature(steps[k]), a, b)
        }
        val items = mutableListOf<Item<T>>()
        val changes = mutableListOf<Change>()
        var i = 0
        while (i < n) {
            var j = i
            while (j < n && navAt(j)) j++
            if (j == i) {
                items += Item.Keep(i)
                i++
                continue
            }
            // 이동 구간 [i, j). 다음 단계 j의 직전 화면을 알면 거기까지, 모르면 구간 마지막 단계를 남기고 그 직전 화면까지
            val toNext = j < n && pre[j] != null
            val target = if (toNext) j else j - 1
            var replaced = false
            if (target - i >= 1) {
                val path = shortest(pre[i]!!, pre[target]!!)
                if (path != null && path.size < target - i) {
                    path.forEach { e -> items += Item.FromGraph(e, nodes.first { it.id == e.from }.hint.name) }
                    changes += Change(i, target - 1, path.size, path.joinToString(" → ") { "'${it.sig}'" }.ifEmpty { "(바로 도착)" })
                    replaced = true
                }
            }
            if (!replaced) for (k in i until target) items += Item.Keep(k)
            if (!toNext) items += Item.Keep(j - 1)
            i = j
        }
        return Result(items, changes)
    }

    fun isNav(e: Edge<T>): Boolean {
        val a = nodes.firstOrNull { it.id == e.from } ?: return false
        val b = nodes.firstOrNull { it.id == e.to } ?: return false
        return isNav(e.sig, a.hint, b.hint)
    }

    /** 가장 짧은 길 (이동 간선만, 간선 수 우선). 같은 화면이면 빈 길, 못 가면 null */
    fun shortest(a: ScreenHint, b: ScreenHint): List<Edge<T>>? {
        val start = node(a, false) ?: return null
        val goal = node(b, false) ?: return null
        if (start.id == goal.id) return emptyList()
        val cost = HashMap<String, Double>().apply { put(start.id, 0.0) }
        val prev = HashMap<String, Edge<T>>()
        val q = PriorityQueue<Pair<Double, String>>(compareBy { it.first })
        q += 0.0 to start.id
        while (q.isNotEmpty()) {
            val (c, n) = q.poll()!!
            if (c > (cost[n] ?: Double.MAX_VALUE)) continue
            if (n == goal.id) break
            for (e in edges) {
                if (e.from != n || !isNav(e)) continue
                val nc = c + 1.0
                if (nc < (cost[e.to] ?: Double.MAX_VALUE)) {
                    cost[e.to] = nc
                    prev[e.to] = e
                    q += nc to e.to
                }
            }
        }
        if (goal.id !in prev) return null
        val path = ArrayDeque<Edge<T>>()
        var cur = goal.id
        while (cur != start.id) {
            val e = prev[cur]!!
            path.addFirst(e)
            cur = e.from
        }
        return path.toList()
    }
}
