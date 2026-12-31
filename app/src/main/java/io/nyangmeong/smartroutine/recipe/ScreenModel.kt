package io.nyangmeong.smartroutine.recipe

import org.json.JSONArray
import org.json.JSONObject

/**
 * 화면 하나. [conds]: 알아보는 조건(부모 화면에 더해지는 것, 앱 빼고). null이면 레시피만의 자리(`@id/경로`):
 * 조건을 모르는 상태(진행 상태, 확인 글자 없는 끝)나 화면 모델이 맡지 못하는 상태(조건이 레시피 안에 남음)의 특징.
 * [users]: 이 화면을 쓰는 레시피 상태들("레시피 id:경로")
 */
data class ScreenEntry(val conds: StateConds? = null, val sig: Sig? = null, val users: Set<String> = emptySet(), val updated: String? = null)

/** 앱 하나의 화면 모델: 화면 이름(경로) → 화면. [legacy]: 예전 형식(조건을 이은 열쇠 → 특징), 레시피를 옮길 때 씀 */
data class AppScreens(val pkg: String, val screens: Map<String, ScreenEntry> = emptyMap(), val legacy: Map<String, Sig> = emptyMap())

/**
 * 화면 모델: "지금 어느 화면인가"를 알아보는 정보(화면 조건과 배운 특징)를 레시피와 따로 앱마다 둔다.
 * 레시피는 상태 머신(상태 이름·끝 표시·전이)만 갖고, 상태 이름이 곧 화면 이름이다. 같은 앱의 레시피들이 화면을 함께 쓰고
 * 함께 다듬는다(한 레시피의 실행·편집이 배운 것을 다른 레시피도 바로 쓴다).
 *
 * - 메모리의 [Machine]은 조건과 특징이 다 붙은 모습이다([attach]). 저장할 때 화면 모델로 떼어 낸다([store]).
 * - 조건이 레시피 안에 있는 상태(내장 레시피, 녹화 직후, 예전 파일, 가져온 JSON)는 저장할 때 화면 모델의 같은 조건 화면으로
 *   이름을 맞추고, 이름은 같은데 조건이 다른 화면이 있으면 새 이름을 붙인다. 내장 레시피는 앱에 든 파일이라 조건을 품은 채 쓴다.
 * - 이 객체는 파일을 모른다(단위 테스트). 파일 읽기·쓰기는 [ScreenStore].
 */
object ScreenModel {
    const val FORMAT = 2
    private const val LOCAL = "@"

    /** 상태의 앱: 자기 → 조상 → 레시피 기본 앱 */
    fun appOf(m: Machine, s: MState): String? =
        generateSequence(s) { it.parentPath?.let(m::state) }.firstNotNullOfOrNull { it.conds.app } ?: m.app

    /** 그 레시피만의 자리인지 */
    fun isLocal(key: String) = key.startsWith(LOCAL)

    fun localKey(id: String, path: String) = "$LOCAL$id/$path"

    private fun user(id: String, path: String) = "$id:$path"

    /** 화면 모델이 맡는 조건(앱 빼고) */
    private fun own(c: StateConds) = c.copy(app = null)

    /** 같은 화면 조건인지. 제목·탭은 화면 지문과 같은 규칙으로 정리해서 */
    fun sameConds(a: StateConds, b: StateConds): Boolean =
        a.activity == b.activity && ScreenHint.normHeading(a.heading) == ScreenHint.normHeading(b.heading) && a.popup == b.popup &&
            a.selected.map(ScreenHint::normTab).toSet() == b.selected.map(ScreenHint::normTab).toSet() &&
            a.seen.toSet() == b.seen.toSet() && a.notSeen.toSet() == b.notSeen.toSet()

    private fun sameChain(x: List<StateConds>, y: List<StateConds>) = x.size == y.size && x.indices.all { sameConds(x[it], y[it]) }

    private fun parentOf(path: String): String? = path.substringBeforeLast('/', "").ifEmpty { null }

    private fun join(parent: String?, name: String) = if (parent == null) name else "$parent/$name"

    /** 화면 모델 안 화면의 조건을 맨 위부터. 조상이 하나라도 없으면 null */
    private fun chainOf(screens: Map<String, ScreenEntry>, path: String): List<StateConds>? {
        val parts = path.split('/')
        return parts.indices.map { i -> screens[parts.take(i + 1).joinToString("/")]?.conds ?: return null }
    }

    /** 조건이 [chain]인 화면 이름. 부모가 [parent]인 것만. [prefer]가 맞으면 그것 */
    private fun findScreen(screens: Map<String, ScreenEntry>, chain: List<StateConds>, parent: String?, prefer: String): String? {
        if (chainOf(screens, prefer)?.let { sameChain(it, chain) } == true) return prefer
        return screens.keys.filter { !isLocal(it) && parentOf(it) == parent }.sorted()
            .firstOrNull { k -> chainOf(screens, k)?.let { sameChain(it, chain) } == true }
    }

    // ── 예전 형식(format 1): 조건을 이은 문자열이 열쇠, 특징만 ──

    private fun legacyConds(c: StateConds): String = buildList {
        c.activity?.let { add("activity=$it") }
        c.heading?.let { add("heading=$it") }
        if (c.selected.isNotEmpty()) add("selected=" + c.selected.sorted().joinToString(","))
        c.popup?.let { add("popup=$it") }
        if (c.seen.isNotEmpty()) add("seen=" + c.seen.joinToString(",") { it.toJson().toString() })
        if (c.notSeen.isNotEmpty()) add("notSeen=" + c.notSeen.joinToString(",") { it.toJson().toString() })
    }.joinToString(";")

    private fun legacyKey(m: Machine, s: MState): String? {
        val chain = generateSequence(s) { it.parentPath?.let(m::state) }.toList().reversed().map { legacyConds(it.conds) }
        return if (chain.all { it.isEmpty() }) null else chain.joinToString(" > ")
    }

    /** 레시피 파일 안의 예전 sig: 레시피 id로 해시한 글자 특징(`h:`)은 다른 레시피와 맞지 않아 뺀다 */
    fun legacy(sig: Sig): Sig = Sig(sig.n, LinkedHashMap(sig.f.filterKeys { !it.startsWith("h:") }))

    // ── 붙이기 ──

    /**
     * 레시피에 화면 모델의 조건과 특징을 붙인다.
     * - 조건이 레시피에 없는 상태: 그 레시피만의 자리가 있으면 그것(진행 상태 등), 없으면 같은 이름의 화면에서 조건·특징.
     *   둘 다 없으면 경고를 남기고 조건 없는 상태로 둔다.
     * - 조건이 레시피에 있는 상태: 조건은 그대로, 특징은 같은 조건의 화면(이름이 같으면 그것) → 그 레시피만의 자리 → 예전 형식.
     */
    fun attach(m: Machine, model: (String) -> AppScreens?): Machine {
        val cache = HashMap<String, AppScreens?>()
        val missing = mutableListOf<String>()
        fun res(s: MState, parentChain: List<StateConds>?): MState {
            val a = appOf(m, s)?.let { app -> cache.getOrPut(app) { model(app) } }
            val screens = a?.screens.orEmpty()
            val local = screens[localKey(m.id, s.path)]
            var conds = s.conds
            var sig: Sig? = null
            var chain: List<StateConds>? = null
            if (!own(s.conds).isEmpty()) {
                if (parentChain != null) {
                    chain = parentChain + own(s.conds)
                    sig = findScreen(screens, chain, s.parentPath, s.path)?.let { screens[it]?.sig }
                }
                sig = sig ?: local?.sig ?: legacyKey(m, s)?.let { a?.legacy?.get(it) }
            } else if (local != null) {
                sig = local.sig
            } else {
                val e = screens[s.path]?.takeIf { it.conds != null && parentChain != null }
                if (e != null) {
                    conds = e.conds!!.copy(app = s.conds.app)
                    sig = e.sig
                    chain = parentChain!! + e.conds
                } else {
                    missing += s.path
                }
            }
            if (sig == null && s.sig != null) sig = legacy(s.sig)
            return s.copy(conds = conds, sig = sig, children = s.children.map { res(it, chain) })
        }
        val states = m.states.map { res(it, emptyList()) }
        val warns = missing.map { "상태 '$it': 화면 모델에 이 화면이 없어 조건 없이 봄" }
        return m.copy(states = states, warnings = m.warnings + warns)
    }

    // ── 저장 ──

    enum class Mode {
        /** 실행·편집: 이 레시피의 조건·특징으로 고친다. 이 레시피가 쓰던 화면의 조건을 바꿨으면 화면도 바뀐다(다른 레시피도 따름) */
        UPDATE,

        /** 녹화·내장 씨앗: 없는 화면만 넣는다 (이미 있는 화면의 조건·배운 특징을 덮지 않음) */
        SEED,
    }

    /** [recipe]: 레시피 파일에 쓸 것(화면 모델이 맡은 상태는 이름과 끝 표시만). [renamed]: 화면 이름에 맞춰 바꾼 경로 */
    data class Stored(val recipe: Machine, val models: List<AppScreens>, val renamed: Map<String, String>)

    /**
     * 레시피 [m](조건·특징이 붙은 모습)을 화면 모델에 반영하고 레시피 파일에 쓸 모습을 돌려준다. [current]: 앱 → 지금 모델.
     *
     * 상태마다 위에서부터:
     * - 부모가 화면 모델에 있고 자기 조건이 있으면 화면으로 맡는다: 같은 조건의 화면이 있으면 그 이름으로(녹화가 같은 화면을 다시 씀),
     *   없으면 자기 이름으로. 이름은 같은데 조건이 다르면, 이 레시피가 쓰던 화면이면(편집) 조건을 고치고, 아니면 새 이름("이름 2").
     * - 그 밖(조건 없음, 부모가 레시피만의 상태, 한 레시피 안에서 같은 화면이 둘)은 레시피만의 자리에 특징만 두고 조건은 레시피에 남긴다.
     * - 이 레시피가 더는 쓰지 않는 화면에서는 이 레시피를 빼고, 아무도 안 쓰면 지운다.
     */
    fun store(m: Machine, current: (String) -> AppScreens?, mode: Mode, today: String?): Stored {
        val work = LinkedHashMap<String, LinkedHashMap<String, ScreenEntry>>()
        val legacyLeft = LinkedHashMap<String, MutableMap<String, Sig>>()
        fun screensOf(app: String) = work.getOrPut(app) {
            val a = current(app)
            legacyLeft[app] = LinkedHashMap(a?.legacy.orEmpty())
            LinkedHashMap(a?.screens.orEmpty())
        }
        val moved = HashMap<String, String>()
        val usedNow = HashMap<String, MutableSet<String>>() // 앱 → 이번에 쓰는 열쇠
        val mine = "${m.id}:"
        fun put(screens: MutableMap<String, ScreenEntry>, key: String, next: ScreenEntry) {
            val old = screens[key]
            if (next.copy(updated = null) != old?.copy(updated = null)) screens[key] = next.copy(updated = today ?: old?.updated)
        }

        fun visit(s: MState, parentNew: String?, parentChain: List<StateConds>?, siblings: MutableSet<String>): MState {
            val app = appOf(m, s)
            val o = own(s.conds)
            var name = s.name
            var chain: List<StateConds>? = null
            var inline = true
            if (app != null) {
                val screens = screensOf(app)
                val used = usedNow.getOrPut(app) { HashSet() }
                legacyKey(m, s)?.let { legacyLeft[app]?.remove(it) }
                val c = parentChain?.let { it + o }
                val desired = join(parentNew, s.name)
                val same = c?.takeIf { !o.isEmpty() }?.let { findScreen(screens, it, parentNew, desired) }
                // 한 레시피 안에서 같은 화면을 이미 맡겼으면 둘째는 레시피만의 상태로 (특징으로만 가름)
                if (c != null && !o.isEmpty() && (same == null || same !in used)) {
                    fun free(p: String) = p !in used && p.substringAfterLast('/') !in siblings
                    val found = same?.takeIf(::free)
                    val target = found ?: run {
                        val e = screens[desired]
                        val editing = e?.conds != null && e.users.any { it.startsWith(mine) } && mode == Mode.UPDATE
                        if ((e == null || editing) && free(desired)) desired else null
                    } ?: generateSequence(2) { it + 1 }.map { join(parentNew, "${s.name} $it") }.first { it !in screens && free(it) }
                    name = target.substringAfterLast('/')
                    chain = c
                    inline = false
                    val old = screens[target]
                    val keepOld = mode == Mode.SEED && old?.conds != null
                    val users = old?.users.orEmpty().filterNot { it.startsWith(mine) }.toSet() + user(m.id, target)
                    put(screens, target, ScreenEntry(if (keepOld) old!!.conds else o, if (keepOld) old!!.sig else s.sig ?: old?.sig, users, old?.updated))
                    used += target
                } else {
                    val key = localKey(m.id, join(parentNew, name))
                    put(screens, key, ScreenEntry(null, s.sig, setOf(user(m.id, join(parentNew, name))), screens[key]?.updated))
                    used += key
                }
            }
            siblings += name
            val newPath = join(parentNew, name)
            if (newPath != s.path) moved[s.path] = newPath
            val kids = HashSet<String>()
            return s.copy(
                name = name,
                path = newPath,
                conds = if (inline) s.conds else StateConds(app = s.conds.app),
                sig = if (app == null) s.sig else null,
                children = s.children.map { visit(it, newPath, chain, kids) },
            )
        }
        val top = HashSet<String>()
        val states = m.states.map { visit(it, null, emptyList(), top) }

        // 이 레시피가 더는 안 쓰는 화면에서 빼기
        for ((app, screens) in work) {
            val used = usedNow[app].orEmpty()
            for (k in screens.keys.toList()) {
                val e = screens.getValue(k)
                if (k in used || e.users.none { it.startsWith(mine) }) continue
                val users = e.users.filterNot { it.startsWith(mine) }.toSet()
                if (users.isEmpty()) screens.remove(k) else screens[k] = e.copy(users = users)
            }
        }
        fun mv(p: String) = moved[p] ?: p
        val recipe = m.copy(
            states = states,
            transitions = m.transitions.map { t -> t.copy(from = t.from.map(::mv), to = t.to?.map(::mv)) },
            warnings = emptyList(),
        )
        val changed = work.mapNotNull { (app, screens) ->
            val before = current(app)
            val next = AppScreens(app, screens, legacyLeft[app].orEmpty())
            if (before?.screens == next.screens && before.legacy == next.legacy) null else next
        }
        return Stored(recipe, changed, moved)
    }

    /**
     * 화면 이름을 바꾼다(자식 화면도). users의 경로도 함께. 새 이름이 이미 있으면 예외.
     * 레시피 파일들의 상태 이름은 부른 쪽이 바꾼다
     */
    fun rename(a: AppScreens, from: String, to: String): AppScreens {
        fun mv(p: String) = if (p == from) to else if (p.startsWith("$from/")) to + p.removePrefix(from) else p
        val clash = a.screens.keys.filter { it == from || it.startsWith("$from/") }.map(::mv).filter { it in a.screens }
        require(clash.isEmpty()) { "화면 모델에 '${clash.first()}' 화면이 이미 있음" }
        val out = LinkedHashMap<String, ScreenEntry>()
        for ((k, e) in a.screens) {
            if (isLocal(k)) { out[k] = e; continue }
            out[mv(k)] = e.copy(users = e.users.mapTo(LinkedHashSet()) { u -> u.substringBefore(':') + ":" + mv(u.substringAfter(':')) })
        }
        return a.copy(screens = out)
    }

    /** 이 화면을 쓰는 레시피 id들 (자식 화면 포함) */
    fun usersOf(a: AppScreens, path: String): Set<String> =
        a.screens.filterKeys { it == path || it.startsWith("$path/") }.values.flatMap { e -> e.users.map { it.substringBefore(':') } }.toSet()

    /** 화면 모델이 맡는 화면인지 (레시피만의 자리가 아님) */
    fun isShared(a: AppScreens?, path: String) = a?.screens?.get(path)?.conds != null

    /**
     * 없는 레시피(완전히 지움)의 흔적을 뺀다: users에서 그 레시피의 상태를 빼고, 쓰는 레시피가 하나도 안 남은 화면과
     * 그 레시피만의 자리(`@id/경로`)는 지운다. 부모가 지워진 화면도 지운다(알아볼 수 없음).
     * [keep] = 남길 레시피 id(목록·숨긴 내장·휴지통). 바뀌지 않으면 null. users가 처음부터 비어 있던 화면은 그대로 둔다
     */
    fun forget(a: AppScreens, keep: Set<String>): AppScreens? {
        val out = LinkedHashMap<String, ScreenEntry>()
        for ((k, e) in a.screens) {
            if (isLocal(k) && k.removePrefix(LOCAL).substringBefore('/') !in keep) continue
            val users = e.users.filterTo(LinkedHashSet()) { it.substringBefore(':') in keep }
            if (e.users.isNotEmpty() && users.isEmpty()) continue
            out[k] = if (users.size == e.users.size) e else e.copy(users = users)
        }
        val alive = out.filterKeys { k -> isLocal(k) || generateSequence(parentOf(k), ::parentOf).all { it in out } }
        return if (alive == a.screens) null else a.copy(screens = alive)
    }

    fun toJson(a: AppScreens): JSONObject = JSONObject().apply {
        put("format", FORMAT)
        put("pkg", a.pkg)
        put("screens", JSONObject().apply {
            a.screens.toSortedMap().forEach { (k, e) ->
                put(k, JSONObject().apply {
                    e.conds?.let { MachineJson.putConds(this, it, a.pkg) }
                    e.sig?.let { put("sig", MachineJson.sigJson(it)) }
                    put("users", JSONArray(e.users.sorted()))
                    e.updated?.let { put("updated", it) }
                })
            }
        })
        if (a.legacy.isNotEmpty()) put("legacy", JSONObject().apply { a.legacy.toSortedMap().forEach { (k, g) -> put(k, MachineJson.sigJson(g)) } })
    }

    /** 화면 모델 파일을 읽는다. 틀린 항목은 버리고 [warns]에. 예전 형식(1)의 화면은 특징만 [AppScreens.legacy]로 */
    fun parse(o: JSONObject, warns: MutableList<String>): AppScreens {
        val pkg = o.optString("pkg")
        val v1 = o.optInt("format", 1) < 2
        val screens = LinkedHashMap<String, ScreenEntry>()
        val legacy = LinkedHashMap<String, Sig>()
        fun users(e: JSONObject) = e.optJSONArray("users")?.let { a -> (0 until a.length()).map { a.getString(it) }.toSet() }.orEmpty()
        o.optJSONObject("screens")?.let { all ->
            for (k in all.keys()) {
                val e = all.optJSONObject(k) ?: continue
                val sig = e.optJSONObject("sig")?.let { MachineJson.parseSig(it, "화면 모델 $pkg '$k'", warns) }
                if (v1 && !isLocal(k)) {
                    sig?.let { legacy[k] = it }
                    continue
                }
                var conds: StateConds? = null
                if (!isLocal(k)) {
                    val errors = mutableListOf<String>()
                    val c = MachineJson.parseConds(e, pkg, "화면 모델 $pkg '$k'", errors)
                    warns += errors
                    if (c.isEmpty()) {
                        warns += "화면 모델 $pkg '$k': 조건이 없어 버림"
                        continue
                    }
                    conds = c
                }
                screens[k] = ScreenEntry(conds, sig, users(e), e.optString("updated").ifBlank { null })
            }
        }
        o.optJSONObject("legacy")?.let { l ->
            for (k in l.keys()) l.optJSONObject(k)?.let { MachineJson.parseSig(it, "화면 모델 $pkg 예전 '$k'", warns) }?.let { legacy[k] = it }
        }
        return AppScreens(pkg, screens, legacy)
    }
}
