package io.nyangmeong.smartroutine.recipe

import java.util.PriorityQueue

/**
 * 레시피 하나의 상태 머신: 화면(노드)과 그 화면에서 누른 것으로 간 화면(간선).
 *
 * - 노드: 화면 지문의 구조 부분(ScreenHint: 액티비티·제목·선택된 탭). 비슷한 화면은 [ScreenHint.sameScreen]으로 한 노드에 모은다
 * - 간선: "화면 A에서 X를 누르니 화면 B" — 성공한 실행에서 AI 없이 찾은 누르기만 넣는다.
 *   AI 복구 단계는 화면 정보가 비어 있어 간선이 안 생기므로, AI가 헤맨 길은 그래프에 안 들어간다
 * - 실행할 때마다 같은 간선은 횟수가 늘고, 새 간선이 더해진다. 크기는 [MAX_EDGES]·[MAX_AGE_MS]로 자른다
 *
 * [optimize]: 레시피에서 **이동만 하는 누르기**([isNav]: 탭 바꾸기, ←/뒤로)가 이어진 구간마다
 * 시작 화면 → 구간 다음 화면의 가장 짧은 길(이동 간선만, 여러 번 확인된 간선 우선)을 찾아 원래보다 짧으면 바꿔 끼운다.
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

    data class Edge<T>(val from: String, val to: String, val sig: String, val step: T, val count: Int, val last: Long)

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
        const val MAX_EDGES = 200
        const val MAX_AGE_MS = 60L * 24 * 3600 * 1000

        fun plainTap(s: Step) = s is Step.Tap && !s.optional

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

    /**
     * 성공한 실행 하나를 더한다. [pre] = 단계마다 누르기 직전 화면 (AI 없이 찾은 누르기만, 나머지는 null),
     * [payload] = 간선에 붙일 단계 내용. 화면을 바꾼 누르기만 간선이 된다. 더한 간선 수
     */
    fun record(steps: List<Step>, pre: List<ScreenHint?>, payload: List<T?>, now: Long): Int {
        var added = 0
        for (i in 0 until steps.size - 1) {
            val a = pre[i] ?: continue
            val b = pre[i + 1] ?: continue
            val p = payload[i] ?: continue
            if (!plainTap(steps[i]) || a.sameScreen(b)) continue
            val from = node(a, true)!!.id
            val to = node(b, true)!!.id
            val sig = signature(steps[i])
            val k = edges.indexOfFirst { it.from == from && it.to == to && it.sig == sig }
            if (k >= 0) edges[k] = edges[k].copy(step = p, count = edges[k].count + 1, last = now)
            else edges += Edge(from, to, sig, p, 1, now)
            added++
        }
        prune(now)
        return added
    }

    /** 오래되거나 덜 확인된 간선부터 자르고, 간선이 없는 노드를 뺀다 */
    fun prune(now: Long) {
        mergeSame()
        edges.removeAll { now - it.last > MAX_AGE_MS }
        if (edges.size > MAX_EDGES) {
            val keep = edges.sortedWith(compareByDescending<Edge<T>> { it.count }.thenByDescending { it.last }).take(MAX_EDGES).toSet()
            edges.retainAll(keep)
        }
        val used = edges.flatMap { listOf(it.from, it.to) }.toSet()
        nodes.removeAll { it.id !in used }
    }

    /**
     * 같은 화면인 노드를 하나로 합친다 (화면을 가르는 규칙이 바뀌었거나, 액티비티를 몰랐던 노드).
     * 액티비티를 아는 쪽을 남기고, 합쳐서 같아진 간선은 횟수를 더한다
     */
    private fun mergeSame() {
        val alias = mutableMapOf<String, String>()
        val kept = mutableListOf<Node>()
        for (n in nodes.sortedBy { if (it.hint.activity == null) 1 else 0 }) {
            val same = kept.firstOrNull { it.hint.sameScreen(n.hint) }
            if (same == null) kept += n else alias[n.id] = same.id
        }
        if (alias.isEmpty()) return
        nodes.retainAll { it.id !in alias }
        val merged = LinkedHashMap<Triple<String, String, String>, Edge<T>>()
        for (e in edges) {
            val m = e.copy(from = alias[e.from] ?: e.from, to = alias[e.to] ?: e.to)
            if (m.from == m.to) continue
            val k = Triple(m.from, m.to, m.sig)
            val old = merged[k]
            merged[k] = if (old == null) m else (if (m.last >= old.last) m else old).copy(count = old.count + m.count, last = maxOf(old.last, m.last))
        }
        edges.clear()
        edges += merged.values
    }

    /**
     * 레시피를 그래프로 줄인다. [pre] = 단계마다 누르기 직전 화면 (마지막 성공 실행 기준, 없으면 녹화 때 화면).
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

    /** 가장 짧은 길 (이동 간선만, 간선 수 우선, 같으면 여러 번 확인된 간선). 같은 화면이면 빈 길, 못 가면 null */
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
                val nc = c + 1.0 + 0.3 / e.count // 한 번만 본 간선은 조금 비싸게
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
