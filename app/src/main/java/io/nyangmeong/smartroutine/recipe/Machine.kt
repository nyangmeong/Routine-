package io.nyangmeong.smartroutine.recipe

import org.json.JSONArray
import org.json.JSONObject

/**
 * 레시피 v3 = 상태 머신.
 * 상태 = 화면(트리, 팝업은 자식), 전이 = 출발 상태에서 동작 하나 → 도착 상태.
 * 파일 형식은 [MachineJson].
 */
data class Machine(
    val id: String,
    val name: String,
    val goal: String,
    /** 기본 앱 패키지. 상태의 app을 생략하면 이것 */
    val app: String?,
    val ai: AiMode?,
    val notify: NotifyTexts,
    /** "ai"면 끝 상태 증거가 없을 때 AI에게 전후 화면을 보여 판단 */
    val judge: String?,
    val limits: Map<String, Long>,
    val states: List<MState>,
    val transitions: List<Transition>,
    /** 알 수 없는 필드와 `_` 메모 (저장할 때 그대로) */
    val extra: Map<String, Any> = emptyMap(),
    /** 읽을 때 버린 것 (틀린 sig 등). 저장하지 않음, [MachineJson.check]가 함께 알림 */
    val warnings: List<String> = emptyList(),
) {
    /** 모든 상태 (위에서부터, 부모 다음 자식) */
    val allStates: List<MState> by lazy { states.flatMap { it.selfAndDescendants() } }

    private val byPath: Map<String, MState> by lazy { allStates.associateBy { it.path } }

    fun state(path: String): MState? = byPath[path]

    /** 제한값. 레시피 `limits`에 없으면 기본값 */
    fun limit(key: String): Long = limits[key] ?: DEFAULT_LIMITS[key] ?: error("모르는 제한값 $key")

    /** 전이의 효과. 적혀 있지 않으면 자동 판정 */
    fun effectOf(t: Transition): Effect = t.effect ?: Effects.auto(this, t)

    companion object {
        const val FORMAT = 3
        const val START = "@start"
        const val ANY = "@any"

        val DEFAULT_LIMITS = mapOf(
            "maxTransitions" to 40L, "sameTransition" to 3L, "aiRuns" to 5L,
            "aiTaps" to 12L, "aiAsks" to 24L, "aiMs" to 240_000L, "recognizeMs" to 600L,
        )

        /** [path]가 [base] 자신이거나 그 아래 상태인지 (자식은 부모 상태 안에 있다) */
        fun within(path: String, base: String) = path == base || path.startsWith("$base/")
    }
}

/** 상태의 굳은 조건. 비어 있으면 진행 상태 */
data class StateConds(
    val app: String? = null,
    val activity: String? = null,
    val heading: String? = null,
    val selected: List<String> = emptyList(),
    val popup: Boolean? = null,
    val seen: List<Selector> = emptyList(),
    val notSeen: List<Selector> = emptyList(),
) {
    fun isEmpty() = app == null && activity == null && heading == null && selected.isEmpty() && popup == null &&
        seen.isEmpty() && notSeen.isEmpty()

    /** 구조 조건(액티비티·제목·탭·팝업)이 있는지 */
    fun hasStructure() = activity != null || heading != null || selected.isNotEmpty() || popup != null
}

enum class FinalKind(val key: String) {
    SUCCESS("success"), ALREADY("already"), FAIL("fail");

    companion object {
        fun of(key: String) = entries.firstOrNull { it.key == key }
    }
}

/** 배우는 화면 특징. [f]: 특징 키(`id:` `t:` `h:`) → [있었던 번수, 센 번수] */
data class Sig(val n: Int, val f: Map<String, Pair<Int, Int>>) {
    enum class Kind(val weight: Float) { REQUIRED(1f), AUX(0.3f), CANDIDATE(0.5f), DROP(0f) }

    /** 센 번수 3 이상만 판정 */
    fun kind(key: String): Kind {
        val (hit, seen) = f[key] ?: return Kind.DROP
        if (seen < MIN_COUNT) return Kind.CANDIDATE
        val r = hit.toFloat() / seen
        return when {
            r >= 0.9f -> Kind.REQUIRED
            r >= 0.5f -> Kind.AUX
            else -> Kind.DROP
        }
    }

    val required: Set<String> by lazy { f.keys.filter { kind(it) == Kind.REQUIRED }.toSet() }

    /**
     * 확실한 방문 한 번을 센다: 있던 특징은 [있었던+1, 센+1], 없던 특징은 [그대로, 센+1],
     * 처음 보는 특징은 후보 [1, 1]로 넣는다(앱이 바뀌어도 새 특징이 필수가 되게). 버릴 것은 지우고 [MAX]개까지.
     * [add]: 새로 넣을 수 있는 특징(화면 틀, [SigFeatures.frame]). 이미 센 특징은 [present] 전부로 센다(예전에 넣은 내용 특징은 세다 보면 버려짐)
     */
    fun observe(present: Collection<String>, add: Collection<String> = present): Sig {
        val p = present.toSet()
        val next = LinkedHashMap<String, Pair<Int, Int>>()
        f.forEach { (k, v) -> next[k] = (if (k in p) v.first + 1 else v.first) to v.second + 1 }
        for (k in add) if (k !in next && next.size < MAX) next[k] = 1 to 1
        val kept = Sig(n + 1, next).let { s -> next.filterKeys { s.kind(it) != Kind.DROP } }
        return Sig(n + 1, LinkedHashMap(kept))
    }

    companion object {
        const val MAX = 60
        const val MIN_COUNT = 3

        /** 처음 만들 때: 지금 화면 특징을 넉넉히 */
        fun first(features: Collection<String>) = Sig(1, LinkedHashMap<String, Pair<Int, Int>>().apply { features.take(MAX).forEach { put(it, 1 to 1) } })
    }
}

data class MState(
    val name: String,
    /** 부모/자식 경로 (예: "출석 페이지/동의") */
    val path: String,
    val conds: StateConds,
    val sig: Sig? = null,
    val final: FinalKind? = null,
    val anytime: Boolean = false,
    val recentMs: Long = 0,
    val message: String? = null,
    val children: List<MState> = emptyList(),
    val extra: Map<String, Any> = emptyMap(),
) {
    val isProgress get() = conds.isEmpty() && sig == null

    /**
     * 조건 없는 끝 상태: 확인할 글자가 없는 레시피의 끝. `sig`(녹화 때 끝 화면의 특징)가 있으면 화면을 비교해 알아보고,
     * 없으면(예전 파일) 화면이 반응했는지로만 본다
     */
    val isBareFinal get() = final != null && conds.isEmpty()
    val parentPath: String? get() = path.substringBeforeLast('/', "").ifEmpty { null }

    fun selfAndDescendants(): List<MState> = listOf(this) + children.flatMap { it.selfAndDescendants() }
}

sealed class Action {
    data class Tap(val target: Selector) : Action()
    data class Launch(val packageName: String, val fresh: Boolean = true) : Action()
    data class Open(val url: String, val packageName: String? = null) : Action()
    data object Back : Action()
    data object Home : Action()

    /**
     * 넘기기. [dir]: 아래·위(세로 목록), 다음·이전(가로 목록·탭 페이지).
     * [within]: 넘길 목록 안에 보이는 요소. 없으면 세로는 가장 큰 세로 목록, 가로는 탭 페이지 → 가장 큰 가로 목록
     */
    data class Scroll(val dir: Dir = Dir.DOWN, val within: Selector? = null) : Action() {
        enum class Dir(val key: String, val horizontal: Boolean, val forward: Boolean) {
            DOWN("down", false, true), UP("up", false, false), NEXT("next", true, true), PREV("prev", true, false);

            companion object {
                fun of(key: String) = entries.firstOrNull { it.key == key }
            }
        }
    }
    data class Wait(val ms: Long) : Action()

    /**
     * 글자 넣기: 키보드로 치는 것이 아니라 입력칸에 글자를 바로 넣는다(접근성 ACTION_SET_TEXT).
     * [into]: 입력칸. 없으면 지금 입력 중인 칸, 그것도 없으면 화면의 첫 입력칸. [enter]: 넣은 뒤 키보드의 완료·검색 키
     */
    data class Input(val text: String, val into: Selector? = null, val enter: Boolean = false) : Action()

    /** 길게 누르기 */
    data class LongPress(val target: Selector) : Action()

    /** 끌기: [from] 요소를 잠깐 누르고 있다가 [to] 요소 자리로 옮긴다 (순서 바꾸기 등) */
    data class Drag(val from: Selector, val to: Selector) : Action()
}

/** 동작 뒤에 이어서 할 일 */
sealed class Then {
    data class Wait(val ms: Long) : Then()
    data class WaitAppUpdated(val packageName: String, val timeoutMs: Long) : Then()
    data object Screenshot : Then()

    companion object {
        const val DEFAULT_UPDATE_TIMEOUT = 180_000L
    }
}

enum class Effect(val key: String) {
    /** 화면만 옮김: 지름길로 줄여도 됨 */
    NONE("none"),
    /** 효과 있음: 기본 경로에 있으면 이정표 */
    NEEDED("needed"),
    /** AI가 만든, 효과를 모르는 전이 */
    UNKNOWN("unknown");

    companion object {
        fun of(key: String) = entries.firstOrNull { it.key == key }
    }
}

enum class By(val key: String) {
    USER("user"), RECORD("record"), AI("ai");

    companion object {
        fun of(key: String) = entries.firstOrNull { it.key == key }
    }
}

/** @param skips 이정표인데 그 화면이 안 나와 건너뛴 횟수 (녹화 때만 나온 안내 등) */
data class TStats(val uses: Int = 0, val fails: Int = 0, val wrong: Int = 0, val last: String? = null, val skips: Int = 0)

data class Transition(
    val id: String,
    /** 출발 상태 경로들, 또는 [Machine.START] / [Machine.ANY] */
    val from: List<String>,
    val action: Action,
    /** 도착 상태 경로들. null = 모름(실행 뒤 다시 인식), 빈 목록 = 화면이 바뀌기만 하면 됨 */
    val to: List<String>?,
    val then: List<Then> = emptyList(),
    val assume: Boolean = false,
    val timeoutMs: Long = DEFAULT_TIMEOUT,
    val scrollToFind: Boolean = false,
    /** 누르기 요소가 안 보이면 가로 목록(카드 줄·배너)을 옆으로 넘기며 찾음 */
    val swipeToFind: Boolean = false,
    /**
     * 누르기만: 맞는 요소가 여럿이고 무엇인지 글자로 알 수 없을 때(글자 없는 같은 id 아이콘) 하나씩 눌러 보며 `to`에 도착할 때까지.
     * 이미 본 화면이 나오면 다음 자리로 넘어간다
     */
    val tryEach: Boolean = false,
    val settleMs: Long = DEFAULT_SETTLE,
    val arriveMs: Long = DEFAULT_ARRIVE,
    /** 기본 경로 순서 (1부터). null = 갈래 */
    val route: Int? = null,
    /** null = 아직 판정 안 함 (저장할 때 [Effects.auto]로 정함) */
    val effect: Effect? = null,
    val by: By = By.USER,
    val stats: TStats? = null,
    val extra: Map<String, Any> = emptyMap(),
) {
    companion object {
        const val DEFAULT_TIMEOUT = 8_000L
        const val DEFAULT_SETTLE = 1_000L
        const val DEFAULT_ARRIVE = 8_000L
    }
}

/** 전이의 효과 자동 판정. 확실히 이동만 하는 것만 NONE */
object Effects {
    /** 아무것도 고르지 않고 팝업을 닫는 버튼. '확인'·'동의'·'허용'은 무언가를 승인할 수 있어 넣지 않는다 */
    val CLOSE_WORDS = setOf("닫기", "취소", "나중에", "다음에", "건너뛰기", "Close", "Cancel", "Not now", "Later", "Skip")

    fun auto(m: Machine, t: Transition): Effect {
        val a = t.action
        val other = if (t.by == By.AI) Effect.UNKNOWN else Effect.NEEDED
        // 글자 넣기·길게 누르기·끌기는 무언가를 바꾼다
        if (a is Action.Input || a is Action.LongPress || a is Action.Drag) return other
        if (a !is Action.Tap) return Effect.NONE
        val label = a.target.textAny.firstOrNull() ?: a.target.textContains.firstOrNull()
        label ?: return other
        if (label.trim() in ScreenHint.BACK_LABELS) return Effect.NONE
        val to = t.to?.singleOrNull()?.let(m::state) ?: return other
        // 탭 바꾸기: 누른 글자가 도착 상태(또는 조상)의 선택된 탭
        val tabs = generateSequence(to) { s -> s.parentPath?.let(m::state) }.flatMap { it.conds.selected }.map(ScreenHint::normTab).toSet()
        if (ScreenHint.normTab(label) in tabs) return Effect.NONE
        val from = t.from.singleOrNull()?.let(m::state)
        if (from != null) {
            // 메뉴 열기: 도착이 출발(또는 그 조상) 위의 팝업 자식. 팝업은 제목·탭이 없어 액티비티 부모 아래에 있기도 하다
            val pp = to.parentPath
            if (to.conds.popup == true && pp != null && (from.path == pp || from.path.startsWith("$pp/"))) return Effect.NONE
            // 팝업 닫기: 팝업에서 닫기 단어로 부모로
            if (from.conds.popup == true && to.path == from.parentPath && label.trim() in CLOSE_WORDS) return Effect.NONE
        }
        return other
    }
}

/**
 * v3 레시피 JSON 읽기·쓰기·검사.
 * 틀리면 [RecipeFormatException](모든 오류를 한 번에), 저장은 하지만 알려야 할 것은 [check]의 경고.
 */
object MachineJson {
    private val ACTIONS = listOf("tap", "launch", "open", "back", "home", "scroll", "wait", "input", "longPress", "drag")
    private val STATE_KEYS = setOf(
        "app", "activity", "heading", "selected", "popup", "seen", "notSeen", "sig", "final", "anytime", "recentMs", "message", "states",
    )
    private val T_KEYS = setOf(
        "id", "from", "to", "then", "assume", "timeoutMs", "scrollToFind", "swipeToFind", "tryEach", "settleMs", "arriveMs", "route", "effect", "by", "stats",
    ) + ACTIONS

    /** 찾기 조건: 글자 하나면 그 글자, 객체면 조건 */
    private fun selectorOf(v: Any?, what: String): Selector = when (v) {
        is String -> Selector(textAny = listOf(v))
        is JSONObject -> Selector.fromJson(v)
        else -> throw RecipeFormatException("$what 은(는) 글자나 찾기 조건")
    }
    private val TOP_KEYS = setOf("format", "id", "name", "goal", "app", "ai", "notify", "judge", "limits", "states", "transitions")

    fun isV3(o: JSONObject) = o.optInt("format", 0) == Machine.FORMAT

    fun parse(text: String, source: String): Machine = parse(JSONObject(text), source)

    fun parse(o: JSONObject, source: String): Machine {
        val errors = mutableListOf<String>()
        val warns = mutableListOf<String>()
        fun err(s: String) { errors += s }
        if (!isV3(o)) throw RecipeFormatException("$source: 예전 형식(v2)은 더 이상 읽지 않음. format 3(상태 머신)만 지원")
        val id = o.optString("id").ifBlank { null } ?: throw RecipeFormatException("$source: id 없음")
        val app = o.optString("app").ifBlank { null }
        val states = o.optJSONObject("states")?.let { parseStates(it, null, app, errors, warns) } ?: run { err("states 없음"); emptyList() }
        val tArr = o.optJSONArray("transitions") ?: run { err("transitions 없음"); JSONArray() }
        val used = HashSet<String>()
        val raw = (0 until tArr.length()).mapNotNull { i ->
            val t = tArr.optJSONObject(i) ?: run { err("transitions[$i]: 객체가 아님"); return@mapNotNull null }
            parseTransition(t, "transitions[$i]", errors)?.also { if (!used.add(it.id) && it.id.isNotEmpty()) err("transitions[$i]: id '${it.id}' 중복") }
        }
        // id 없는 전이에 붙이기
        var next = 1
        val transitions = raw.map { t ->
            if (t.id.isNotEmpty()) t else {
                while ("t$next" in used) next++
                used += "t$next"
                t.copy(id = "t$next")
            }
        }
        val m = Machine(
            id = id,
            name = o.optString("name", id),
            goal = o.optString("goal", ""),
            app = app,
            ai = o.optString("ai").ifBlank { null }?.let { AiMode.of(it) ?: run { err("ai는 auto/local/cloud/off 중 하나"); null } },
            notify = o.optJSONObject("notify")?.let { n ->
                NotifyTexts(n.optString("success").ifBlank { null }, n.optString("fail").ifBlank { null }, n.optString("stopped").ifBlank { null })
            } ?: NotifyTexts(),
            judge = o.optString("judge").ifBlank { null }?.also { if (it != "ai") err("judge는 \"ai\"만 가능") },
            limits = o.optJSONObject("limits")?.let { l -> l.keys().asSequence().associateWith { k -> l.optLong(k) } } ?: emptyMap(),
            states = states,
            transitions = transitions,
            extra = extras(o, TOP_KEYS),
            warnings = warns,
        )
        errors += errorsOf(m)
        if (errors.isNotEmpty()) throw RecipeFormatException("$source: " + errors.joinToString("; "))
        return m
    }

    private fun parseStates(o: JSONObject, parent: String?, parentApp: String?, errors: MutableList<String>, warns: MutableList<String>): List<MState> =
        o.keys().asSequence().toList().mapNotNull { name ->
            val path = if (parent == null) name else "$parent/$name"
            val s = o.optJSONObject(name) ?: run { errors += "상태 '$path': 객체가 아님"; return@mapNotNull null }
            if (name.isBlank() || '/' in name || name.startsWith("@")) errors += "상태 이름 '$name': 비었거나 '/'·'@'가 있음"
            val app = s.optString("app").ifBlank { null }
            val effApp = app ?: parentApp
            val final = s.optString("final").ifBlank { null }?.let { k -> FinalKind.of(k) ?: run { errors += "상태 '$path': final은 success/already/fail"; null } }
            val recentMs = s.optLong("recentMs", 0)
            val anytime = s.optBoolean("anytime", false)
            if (final == null && (recentMs > 0 || anytime)) errors += "상태 '$path': recentMs·anytime은 끝 상태에만"
            MState(
                name = name,
                path = path,
                conds = parseConds(s, effApp, "상태 '$path'", errors).copy(app = app),
                sig = s.optJSONObject("sig")?.let { parseSig(it, path, warns) },
                final = final,
                anytime = anytime,
                recentMs = recentMs,
                message = s.optString("message").ifBlank { null },
                children = s.optJSONObject("states")?.let { parseStates(it, path, effApp, errors, warns) } ?: emptyList(),
                extra = extras(s, STATE_KEYS),
            )
        }

    /** 화면 조건(앱 빼고). [effApp]: `.`으로 시작하는 액티비티 앞에 붙일 앱. 화면 모델 파일([ScreenModel])도 이것으로 읽는다 */
    fun parseConds(s: JSONObject, effApp: String?, where: String, errors: MutableList<String>): StateConds = StateConds(
        activity = s.optString("activity").ifBlank { null }?.let { a -> if (a.startsWith(".") && effApp != null) effApp + a else a },
        heading = s.optString("heading").ifBlank { null },
        selected = s.optJSONArray("selected")?.let { a -> (0 until a.length()).map { a.getString(it) } } ?: emptyList(),
        popup = if (s.has("popup")) s.optBoolean("popup") else null,
        seen = selectorList(s.optJSONArray("seen"), "$where.seen", errors),
        notSeen = selectorList(s.optJSONArray("notSeen"), "$where.notSeen", errors),
    )

    /** 틀린 sig는 통째로 버리고 경고만 (레시피는 실행). 화면 모델 파일([ScreenModel])도 이것으로 읽는다 */
    fun parseSig(o: JSONObject, path: String, warns: MutableList<String>): Sig? {
        val f = o.optJSONObject("f") ?: return null
        val map = LinkedHashMap<String, Pair<Int, Int>>()
        for (k in f.keys()) {
            val a = f.optJSONArray(k)
            val hit = a?.optInt(0, -1) ?: -1
            val seen = a?.optInt(1, -1) ?: -1
            if (!(k.startsWith("id:") || k.startsWith("t:") || k.startsWith("h:")) || a?.length() != 2 || hit < 0 || seen < hit) {
                warns += "상태 '$path': 화면 특징(sig) 형식이 틀려 버림 ('$k')"
                return null
            }
            map[k] = hit to seen
        }
        return Sig(o.optInt("n", map.values.maxOfOrNull { it.second } ?: 0), map)
    }

    private fun selectorList(a: JSONArray?, where: String, errors: MutableList<String>): List<Selector> =
        a?.let { arr ->
            (0 until arr.length()).mapNotNull { i ->
                when (val v = arr.get(i)) {
                    is String -> Selector(textAny = listOf(v))
                    is JSONObject -> runCatching { Selector.fromJson(v) }.getOrElse { errors += "$where[$i]: ${it.message}"; null }
                    else -> { errors += "$where[$i]: 글자나 찾기 조건이어야 함"; null }
                }
            }
        } ?: emptyList()

    private fun parseTransition(o: JSONObject, where: String, errors: MutableList<String>): Transition? {
        val acts = ACTIONS.filter { o.has(it) }
        if (acts.size != 1) {
            errors += "$where: 동작이 정확히 하나여야 함 (지금 ${acts.ifEmpty { listOf("없음") }})"
            return null
        }
        val action: Action = try {
            when (val k = acts[0]) {
                "tap" -> Action.Tap(selectorOf(o.get(k), "tap"))
                "longPress" -> Action.LongPress(selectorOf(o.get(k), "longPress"))
                "input" -> when (val v = o.get(k)) {
                    is String -> Action.Input(v)
                    is JSONObject -> Action.Input(
                        v.optString("text").takeIf { v.has("text") } ?: throw RecipeFormatException("input에 text 없음"),
                        v.opt("into")?.let { selectorOf(it, "input.into") },
                        v.optBoolean("enter", false),
                    )
                    else -> throw RecipeFormatException("input은 글자나 객체")
                }
                "drag" -> (o.get(k) as? JSONObject)?.let { v ->
                    Action.Drag(selectorOf(v.opt("from"), "drag.from"), selectorOf(v.opt("to"), "drag.to"))
                } ?: throw RecipeFormatException("drag는 {from, to} 객체")
                "launch" -> when (val v = o.get(k)) {
                    is String -> Action.Launch(v)
                    is JSONObject -> Action.Launch(v.getString("package"), v.optBoolean("fresh", true))
                    else -> throw RecipeFormatException("launch는 패키지나 객체")
                }
                "open" -> when (val v = o.get(k)) {
                    is String -> Action.Open(v)
                    is JSONObject -> Action.Open(v.getString("url"), v.optString("package").ifBlank { null })
                    else -> throw RecipeFormatException("open은 링크나 객체")
                }
                "back" -> Action.Back
                "home" -> Action.Home
                "scroll" -> when (val v = o.get(k)) {
                    is JSONObject -> Action.Scroll(
                        Action.Scroll.Dir.of(v.optString("dir", "down")) ?: throw RecipeFormatException("scroll.dir는 down/up/next/prev"),
                        v.opt("in")?.let { selectorOf(it, "scroll.in") },
                    )
                    is String -> Action.Scroll(Action.Scroll.Dir.of(v) ?: throw RecipeFormatException("scroll은 down/up/next/prev"))
                    else -> Action.Scroll()
                }
                "wait" -> Action.Wait(o.getLong(k))
                else -> error(k)
            }
        } catch (e: Exception) {
            errors += "$where: ${e.message}"
            return null
        }
        val from = paths(o.opt("from"))
        if (from.isNullOrEmpty()) {
            errors += "$where: from 없음"
            return null
        }
        val then = o.optJSONArray("then")?.let { a ->
            (0 until a.length()).mapNotNull { i ->
                val t = a.optJSONObject(i)
                when {
                    t == null -> { errors += "$where.then[$i]: 객체가 아님"; null }
                    t.has("wait") -> Then.Wait(t.getLong("wait"))
                    t.has("waitAppUpdated") -> Then.WaitAppUpdated(t.getString("waitAppUpdated"), t.optLong("timeoutMs", Then.DEFAULT_UPDATE_TIMEOUT))
                    t.optBoolean("screenshot", false) -> Then.Screenshot
                    else -> { errors += "$where.then[$i]: wait·waitAppUpdated·screenshot 중 하나"; null }
                }
            }
        } ?: emptyList()
        return Transition(
            id = o.optString("id"),
            from = from,
            action = action,
            to = if (o.has("to")) paths(o.get("to")) else null,
            then = then,
            assume = o.optBoolean("assume", false),
            timeoutMs = o.optLong("timeoutMs", Transition.DEFAULT_TIMEOUT),
            scrollToFind = o.optBoolean("scrollToFind", false),
            swipeToFind = o.optBoolean("swipeToFind", false),
            tryEach = o.optBoolean("tryEach", false).also { if (it && action !is Action.Tap) errors += "$where: tryEach는 tap에만" },
            settleMs = o.optLong("settleMs", Transition.DEFAULT_SETTLE),
            arriveMs = o.optLong("arriveMs", Transition.DEFAULT_ARRIVE),
            route = if (o.has("route")) o.optInt("route").takeIf { it > 0 } ?: run { errors += "$where: route는 1 이상"; null } else null,
            effect = o.optString("effect").ifBlank { null }?.let { k -> Effect.of(k) ?: run { errors += "$where: effect는 none/needed/unknown"; null } },
            by = o.optString("by").ifBlank { null }?.let { k -> By.of(k) ?: run { errors += "$where: by는 user/record/ai"; null } } ?: By.USER,
            stats = o.optJSONObject("stats")?.let { s -> TStats(s.optInt("uses"), s.optInt("fails"), s.optInt("wrong"), s.optString("last").ifBlank { null }, s.optInt("skips")) },
            extra = extras(o, T_KEYS),
        )
    }

    private fun paths(v: Any?): List<String>? = when (v) {
        is String -> listOf(v)
        is JSONArray -> (0 until v.length()).map { v.getString(it) }
        else -> null
    }

    private fun extras(o: JSONObject, known: Set<String>): Map<String, Any> =
        o.keys().asSequence().filter { it !in known }.associateWith { o.get(it) }

    /** 저장·실행을 막는 오류 */
    private fun errorsOf(m: Machine): List<String> {
        val errs = mutableListOf<String>()
        val paths = m.allStates.map { it.path }.toSet()
        for (t in m.transitions) {
            for (f in t.from) if (f != Machine.START && f != Machine.ANY && f !in paths) errs += "전이 ${t.id}: from '$f' 상태가 없음"
            t.to?.forEach { x -> if (x != Machine.START && x !in paths) errs += "전이 ${t.id}: to '$x' 상태가 없음" }
        }
        if (m.allStates.none { it.final == FinalKind.SUCCESS || it.final == FinalKind.ALREADY }) errs += "끝 상태(final: success 또는 already)가 없음"
        return errs
    }

    /** 저장은 하지만 알릴 것 */
    fun check(m: Machine): List<String> {
        val w = m.warnings.toMutableList()
        // @start에서 끝 상태까지 길: 상태에 오면 그 자식들(가끔 나오는 화면·팝업)에도 있을 수 있다고 본다
        val reach = HashSet<String>()
        val queue = ArrayDeque<String>()
        fun enter(p: String) {
            val s = m.state(p)
            val all = s?.selfAndDescendants()?.map { it.path } ?: listOf(p)
            for (x in all) if (reach.add(x)) queue += x
        }
        enter(Machine.START)
        if (m.transitions.none { Machine.START in it.from }) m.states.forEach { enter(it.path) } // 지금 화면부터 인식
        while (queue.isNotEmpty()) {
            val cur = queue.removeFirst()
            val ancestors = generateSequence(cur) { it.substringBeforeLast('/', "").ifEmpty { null } }.toSet()
            for (t in m.transitions) {
                if (t.from.none { it in ancestors }) continue
                val to = t.to
                if (to.isNullOrEmpty()) m.states.forEach { enter(it.path) } else to.forEach(::enter)
            }
        }
        val finals = m.allStates.filter { it.final == FinalKind.SUCCESS || it.final == FinalKind.ALREADY }
        if (finals.none { it.path in reach }) w += "@start에서 끝 상태로 가는 길이 없음"
        val entered = m.transitions.flatMap { it.to.orEmpty() }.toSet()
        for (s in m.allStates) {
            val lineage = generateSequence(s.path) { it.substringBeforeLast('/', "").ifEmpty { null } }.toSet()
            // 자식에 들어오면 부모 안에도 있는 것
            val reachable = s.final != null || lineage.any { it in entered } || entered.any { e -> s.path.startsWith("$e/") || e.startsWith("${s.path}/") }
            if (!s.isProgress && !reachable && m.transitions.any { Machine.START in it.from }) w += "상태 '${s.path}': 어디서도 들어오지 않음"
            // 끝 상태는 결과 글자 하나로 알아보는 게 보통이고, sig가 있으면 특징으로도 가린다
            if (s.final == null && s.sig == null && !s.conds.hasStructure() && s.conds.seen.size == 1 && s.conds.notSeen.isEmpty() && s.parentPath?.let(m::state)?.conds?.hasStructure() != true) {
                w += "상태 '${s.path}': 구조 조건 없이 보이는 글자 하나로만 알아봄"
            }
        }
        for (s in m.allStates) {
            val sibs = (s.parentPath?.let { m.state(it)?.children } ?: m.states).filter { it !== s }
            if (s.sig == null && !s.isProgress && sibs.any { it.sig == null && it.conds == s.conds && it.path > s.path }) {
                w += "상태 '${s.path}': 형제 상태와 조건이 같아 구분 못 함"
            }
        }
        return w
    }

    // ── 쓰기 ──

    fun toJson(m: Machine): JSONObject = JSONObject().apply {
        put("format", Machine.FORMAT)
        put("id", m.id)
        if (m.name != m.id) put("name", m.name)
        if (m.goal.isNotEmpty()) put("goal", m.goal)
        m.app?.let { put("app", it) }
        m.ai?.let { put("ai", it.key) }
        notifyJson(m.notify)?.let { put("notify", it) }
        m.judge?.let { put("judge", it) }
        if (m.limits.isNotEmpty()) put("limits", JSONObject().apply { m.limits.forEach { (k, v) -> put(k, v) } })
        m.extra.forEach { (k, v) -> put(k, v) }
        put("states", statesJson(m.states, m.app))
        put("transitions", JSONArray().apply { m.transitions.forEach { put(transitionJson(it)) } })
    }

    fun write(m: Machine): String = JsonFormat.format(toJson(m)) + "\n"

    fun sigJson(g: Sig): JSONObject =
        JSONObject().put("n", g.n).put("f", JSONObject().apply { g.f.forEach { (k, v) -> put(k, JSONArray().put(v.first).put(v.second)) } })

    private fun notifyJson(n: NotifyTexts): JSONObject? {
        if (n.success == null && n.fail == null && n.stopped == null) return null
        return JSONObject().apply { n.success?.let { put("success", it) }; n.fail?.let { put("fail", it) }; n.stopped?.let { put("stopped", it) } }
    }

    private fun statesJson(states: List<MState>, parentApp: String?): JSONObject = JSONObject().apply {
        for (s in states) {
            val c = s.conds
            val app = c.app ?: parentApp
            put(s.name, JSONObject().apply {
                c.app?.let { put("app", it) }
                putConds(this, c, app)
                s.final?.let { put("final", it.key) }
                if (s.anytime) put("anytime", true)
                if (s.recentMs > 0) put("recentMs", s.recentMs)
                s.message?.let { put("message", it) }
                s.extra.forEach { (k, v) -> put(k, v) }
                s.sig?.let { put("sig", sigJson(it)) }
                if (s.children.isNotEmpty()) put("states", statesJson(s.children, app))
            })
        }
    }

    /** 화면 조건(앱 빼고)을 [o]에 쓴다. 액티비티는 [app]으로 시작하면 `.`부터 */
    fun putConds(o: JSONObject, c: StateConds, app: String?) {
        c.activity?.let { a -> o.put("activity", if (app != null && a.startsWith("$app.")) a.removePrefix(app) else a) }
        c.heading?.let { o.put("heading", it) }
        if (c.selected.isNotEmpty()) o.put("selected", JSONArray(c.selected))
        c.popup?.let { o.put("popup", it) }
        if (c.seen.isNotEmpty()) o.put("seen", selectorsJson(c.seen))
        if (c.notSeen.isNotEmpty()) o.put("notSeen", selectorsJson(c.notSeen))
    }

    /** 글자 하나짜리 textAny는 글자로 줄인다 */
    private fun selectorJson(s: Selector): Any =
        if (s.textAny.size == 1 && s.textContains.isEmpty() && s.resourceId == null && s.className == null && s.index == 0 && s.near == null && s.image == null) s.textAny[0] else s.toJson()

    private fun selectorsJson(l: List<Selector>) = JSONArray().apply { l.forEach { put(selectorJson(it)) } }

    private fun pathsJson(l: List<String>): Any = if (l.size == 1) l[0] else JSONArray(l)

    private fun transitionJson(t: Transition): JSONObject = JSONObject().apply {
        put("id", t.id)
        t.route?.let { put("route", it) }
        put("from", pathsJson(t.from))
        when (val a = t.action) {
            is Action.Tap -> put("tap", selectorJson(a.target))
            is Action.Launch -> put("launch", if (a.fresh) a.packageName else JSONObject().put("package", a.packageName).put("fresh", false))
            is Action.Open -> put("open", a.packageName?.let { JSONObject().put("url", a.url).put("package", it) } ?: a.url)
            Action.Back -> put("back", true)
            Action.Home -> put("home", true)
            is Action.Scroll -> put("scroll", a.within?.let { JSONObject().put("dir", a.dir.key).put("in", selectorJson(it)) } ?: a.dir.key)
            is Action.Wait -> put("wait", a.ms)
            is Action.Input -> put("input", if (a.into == null && !a.enter) a.text else JSONObject().apply {
                put("text", a.text)
                a.into?.let { put("into", selectorJson(it)) }
                if (a.enter) put("enter", true)
            })
            is Action.LongPress -> put("longPress", selectorJson(a.target))
            is Action.Drag -> put("drag", JSONObject().put("from", selectorJson(a.from)).put("to", selectorJson(a.to)))
        }
        if (t.scrollToFind) put("scrollToFind", true)
        if (t.swipeToFind) put("swipeToFind", true)
        if (t.tryEach) put("tryEach", true)
        t.to?.let { put("to", pathsJson(it)) }
        if (t.then.isNotEmpty()) put("then", JSONArray().apply {
            t.then.forEach { x ->
                put(when (x) {
                    is Then.Wait -> JSONObject().put("wait", x.ms)
                    is Then.WaitAppUpdated -> JSONObject().put("waitAppUpdated", x.packageName).apply { if (x.timeoutMs != Then.DEFAULT_UPDATE_TIMEOUT) put("timeoutMs", x.timeoutMs) }
                    Then.Screenshot -> JSONObject().put("screenshot", true)
                })
            }
        })
        if (t.assume) put("assume", true)
        if (t.timeoutMs != Transition.DEFAULT_TIMEOUT) put("timeoutMs", t.timeoutMs)
        if (t.settleMs != Transition.DEFAULT_SETTLE) put("settleMs", t.settleMs)
        if (t.arriveMs != Transition.DEFAULT_ARRIVE) put("arriveMs", t.arriveMs)
        t.effect?.let { put("effect", it.key) }
        if (t.by != By.USER) put("by", t.by.key)
        t.extra.forEach { (k, v) -> put(k, v) }
        t.stats?.let { s ->
            put("stats", JSONObject().apply {
                if (s.uses > 0) put("uses", s.uses)
                if (s.fails > 0) put("fails", s.fails)
                if (s.wrong > 0) put("wrong", s.wrong)
                if (s.skips > 0) put("skips", s.skips)
                s.last?.let { put("last", it) }
            })
        }
    }
}
