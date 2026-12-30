package io.nyangmeong.smartroutine.recipe

import org.json.JSONArray
import org.json.JSONObject

/** 화면 하나의 배운 특징과, 그 화면을 쓰는 레시피 상태들("레시피 id:상태 경로") */
data class ScreenEntry(val sig: Sig, val users: Set<String> = emptySet(), val updated: String? = null)

/** 앱 하나의 화면 모델: 화면 열쇠 → 배운 특징 */
data class AppScreens(val pkg: String, val screens: Map<String, ScreenEntry> = emptyMap())

/**
 * 화면 모델: "지금 어느 화면인가"를 알아보는 정보(배운 화면 특징 `sig`)를 레시피(경로: 무엇을 할지)와 따로 앱마다 둔다.
 * 같은 앱의 레시피들이 함께 쓰므로, 한 레시피가 실행하며 배운 화면을 다른 레시피도 바로 쓴다. 내장 레시피도 배운다.
 *
 * - 화면 열쇠: 상태의 조상부터 자기까지의 조건(액티비티·제목·탭·팝업·보이는 글자). 조건이 같으면 레시피가 달라도 같은 화면.
 *   조건이 하나도 없는 상태(진행 상태, 확인 글자 없는 끝)나 한 레시피 안에서 열쇠가 겹치는 상태는 그 레시피만의 열쇠(`@id/경로`).
 * - 레시피 파일에는 sig를 쓰지 않는다([strip]). 읽을 때 화면 모델에서 붙인다([attach]).
 *   예전 파일 안의 sig는 레시피 id로 해시한 글자 특징(`h:`)이 섞여 있어 그것만 빼고 쓴다(다음 저장 때 화면 모델로 옮겨진다).
 * - 이 객체는 파일을 모른다(단위 테스트). 파일 읽기·쓰기는 [ScreenStore].
 */
object ScreenModel {
    const val FORMAT = 1
    private const val LOCAL = "@"

    /** 상태의 앱: 자기 → 조상 → 레시피 기본 앱 */
    fun appOf(m: Machine, s: MState): String? =
        generateSequence(s) { it.parentPath?.let(m::state) }.firstNotNullOfOrNull { it.conds.app } ?: m.app

    private fun condsKey(c: StateConds): String = buildList {
        c.activity?.let { add("activity=$it") }
        c.heading?.let { add("heading=$it") }
        if (c.selected.isNotEmpty()) add("selected=" + c.selected.sorted().joinToString(","))
        c.popup?.let { add("popup=$it") }
        if (c.seen.isNotEmpty()) add("seen=" + c.seen.joinToString(",") { it.toJson().toString() })
        if (c.notSeen.isNotEmpty()) add("notSeen=" + c.notSeen.joinToString(",") { it.toJson().toString() })
    }.joinToString(";")

    /** 그 레시피만의 열쇠인지 */
    fun isLocal(key: String) = key.startsWith(LOCAL)

    /** 상태 경로 → (앱, 화면 열쇠). 앱을 모르는 상태는 빠진다 */
    fun keys(m: Machine): Map<String, Pair<String, String>> {
        val raw = m.allStates.mapNotNull { s ->
            val app = appOf(m, s) ?: return@mapNotNull null
            val chain = generateSequence(s) { it.parentPath?.let(m::state) }.toList().reversed().map { condsKey(it.conds) }
            val shared = if (chain.all { it.isEmpty() }) null else chain.joinToString(" > ")
            Triple(s.path, app, shared)
        }
        val dup = raw.filter { it.third != null }.groupBy { it.second to it.third }.filterValues { it.size > 1 }.values.flatten().map { it.first }.toSet()
        return raw.associate { (path, app, shared) ->
            path to (app to (if (shared == null || path in dup) "$LOCAL${m.id}/$path" else shared))
        }
    }

    /** 이 상태를 가리키는 이름 (화면 모델의 users) */
    fun user(m: Machine, s: MState) = "${m.id}:${s.path}"

    /** 레시피 파일 안의 예전 sig: 레시피 id로 해시한 글자 특징(`h:`)은 다른 레시피와 맞지 않아 뺀다 */
    fun legacy(sig: Sig): Sig = Sig(sig.n, LinkedHashMap(sig.f.filterKeys { !it.startsWith("h:") }))

    /** 화면 모델의 sig를 붙인다. 모델에 없고 파일에 있으면 그것을 [legacy]로 */
    fun attach(m: Machine, model: (String) -> AppScreens?): Machine {
        val keys = keys(m)
        val cache = HashMap<String, AppScreens?>()
        return m.copy(states = mapStates(m.states) { s ->
            val (app, key) = keys[s.path] ?: return@mapStates s
            val e = cache.getOrPut(app) { model(app) }?.screens?.get(key)
            when {
                e != null -> s.copy(sig = e.sig)
                s.sig != null -> s.copy(sig = legacy(s.sig))
                else -> s
            }
        })
    }

    /** 레시피 파일에 쓸 것: sig를 모두 뺀다 */
    fun strip(m: Machine): Machine = m.copy(states = mapStates(m.states) { it.copy(sig = null) })

    enum class Mode {
        /** 실행·편집: 이 레시피가 가진 sig로 덮어쓴다. 이 레시피가 쓰던 화면인데 sig가 없어졌으면(편집에서 지움) 모델에서도 지운다 */
        UPDATE,

        /** 녹화: 모델에 없는 화면만 넣는다 (이미 배운 화면을 한 번 본 것으로 덮지 않게) */
        SEED,
    }

    /**
     * 레시피 [m]의 sig를 앱별 화면 모델에 반영한다. [current]: 앱 → 지금 모델(없으면 null).
     * 바뀐 앱의 새 모델만 돌려준다
     */
    fun absorb(m: Machine, current: (String) -> AppScreens?, mode: Mode, today: String?): List<AppScreens> {
        val keys = keys(m)
        val out = LinkedHashMap<String, MutableMap<String, ScreenEntry>>()
        val changed = LinkedHashSet<String>()
        fun screensOf(app: String) = out.getOrPut(app) { LinkedHashMap(current(app)?.screens.orEmpty()) }
        for (s in m.allStates) {
            val (app, key) = keys[s.path] ?: continue
            val screens = screensOf(app)
            val old = screens[key]
            val user = user(m, s)
            val sig = s.sig
            if (sig != null) {
                if (mode == Mode.SEED && old != null) continue
                if (old?.sig == sig && user in old.users) continue
                screens[key] = ScreenEntry(sig, old?.users.orEmpty() + user, today ?: old?.updated)
                changed += app
            } else if (mode == Mode.UPDATE && old != null && old.users.any { it.startsWith("${m.id}:") }) {
                screens.remove(key)
                changed += app
            }
        }
        return changed.map { AppScreens(it, out.getValue(it)) }
    }

    /**
     * 없는 레시피(완전히 지움)의 흔적을 뺀다: users에서 그 레시피의 상태를 빼고, 쓰는 레시피가 하나도 안 남은 화면과
     * 그 레시피만의 열쇠(`@id/경로`)는 지운다. [keep] = 남길 레시피 id(목록·숨긴 내장·휴지통). 바뀌지 않으면 null.
     * users가 처음부터 비어 있던 공용 화면은 누가 쓰는지 몰라 그대로 둔다
     */
    fun forget(a: AppScreens, keep: Set<String>): AppScreens? {
        val out = LinkedHashMap<String, ScreenEntry>()
        for ((k, e) in a.screens) {
            if (isLocal(k) && k.removePrefix(LOCAL).substringBefore('/') !in keep) continue
            val users = e.users.filterTo(LinkedHashSet()) { it.substringBefore(':') in keep }
            if (e.users.isNotEmpty() && users.isEmpty()) continue
            out[k] = if (users.size == e.users.size) e else e.copy(users = users)
        }
        return if (out == a.screens) null else a.copy(screens = out)
    }

    fun toJson(a: AppScreens): JSONObject = JSONObject().apply {
        put("format", FORMAT)
        put("pkg", a.pkg)
        put("screens", JSONObject().apply {
            a.screens.toSortedMap().forEach { (k, e) ->
                put(k, JSONObject().apply {
                    put("sig", MachineJson.sigJson(e.sig))
                    put("users", JSONArray(e.users.sorted()))
                    e.updated?.let { put("updated", it) }
                })
            }
        })
    }

    /** 화면 모델 파일을 읽는다. 틀린 항목은 버리고 [warns]에 */
    fun parse(o: JSONObject, warns: MutableList<String>): AppScreens {
        val pkg = o.optString("pkg")
        val screens = LinkedHashMap<String, ScreenEntry>()
        o.optJSONObject("screens")?.let { all ->
            for (k in all.keys()) {
                val e = all.optJSONObject(k) ?: continue
                val sig = e.optJSONObject("sig")?.let { MachineJson.parseSig(it, "화면 모델 $pkg '$k'", warns) } ?: continue
                val users = e.optJSONArray("users")?.let { a -> (0 until a.length()).map { a.getString(it) }.toSet() }.orEmpty()
                screens[k] = ScreenEntry(sig, users, e.optString("updated").ifBlank { null })
            }
        }
        return AppScreens(pkg, screens)
    }

    private fun mapStates(states: List<MState>, f: (MState) -> MState): List<MState> =
        states.map { s -> f(s).let { n -> n.copy(children = mapStates(s.children, f)) } }
}
