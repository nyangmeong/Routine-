package io.nyangmeong.smartroutine.screen

import android.accessibilityservice.AccessibilityService
import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import io.nyangmeong.smartroutine.recipe.Selector
import io.nyangmeong.smartroutine.service.RoutineAccessibilityService

/** 화면의 요소 하나. [node]는 클릭할 때 쓰고, 나머지는 매칭/덤프/AI 프롬프트에 쓴다. */
data class UiElement(
    val index: Int,
    val node: AccessibilityNodeInfo,
    val packageName: String,
    val className: String,
    val text: String,
    val desc: String,
    val resourceId: String,
    val clickable: Boolean,
    val scrollable: Boolean,
    val bounds: Rect,
    /** 선택된 탭·항목 (화면 지문에서 "지금 어느 탭인지"를 가른다) */
    val selected: Boolean = false,
    /** 부모 요소의 [index] (보이지 않는 부모는 건너뛴 가장 가까운 보이는 조상, 없으면 -1). 같은 카드 안인지 볼 때 */
    val parent: Int = -1,
    /** 입력칸 */
    val editable: Boolean = false,
    /** 지금 입력 중인 칸 */
    val focused: Boolean = false,
    /** 체크·토글이 켜짐 (녹화 전후 비교에서 설정 바뀜을 알아본다) */
    val checked: Boolean = false,
) {
    /** 한 줄 요약. 덤프 파일과 (나중에) AI 프롬프트에서 같은 형식을 쓴다. */
    fun toLine(): String = buildString {
        append('[').append(index).append("] ")
        append(className.substringAfterLast('.'))
        if (text.isNotEmpty()) append(" text='").append(text).append('\'')
        if (desc.isNotEmpty()) append(" desc='").append(desc).append('\'')
        if (resourceId.isNotEmpty()) append(" id='").append(resourceId).append('\'')
        if (clickable) append(" (C)")
        if (scrollable) append(" (S)")
        if (selected) append(" (SEL)")
        append(' ').append(bounds.toShortString())
    }
}

/**
 * 되풀이되는 목록 찾기. 목록 = 넘길 수 있고, 목록 클래스(RecyclerView·ListView·GridView)이거나 바로 아래 자식 셋 이상이
 * 같은 모양(클래스·id)인 요소. 화면 전체를 넘기는 ScrollView·웹 화면은 자식 모양이 제각각이라 목록이 아니다
 */
object ListScan {
    /** [parent]: 부모 번호(목록에서의 위치, 없으면 -1) */
    data class Node(val parent: Int, val cls: String, val id: String, val scrollable: Boolean)

    private val LIST_CLASSES = setOf("RecyclerView", "ListView", "GridView", "AbsListView")
    private const val MIN_SAME = 3

    /** 목록 아래(자손)에 있는 노드 번호 */
    fun inside(nodes: List<Node>): Set<Int> {
        val children = nodes.indices.groupBy { nodes[it].parent }
        val lists = nodes.indices.filter { i ->
            val n = nodes[i]
            n.scrollable && (n.cls.substringAfterLast('.') in LIST_CLASSES ||
                (children[i].orEmpty().groupingBy { nodes[it].cls to nodes[it].id }.eachCount().values.maxOrNull() ?: 0) >= MIN_SAME)
        }.toSet()
        if (lists.isEmpty()) return emptySet()
        val memo = HashMap<Int, Boolean>()
        fun under(i: Int): Boolean {
            val p = nodes[i].parent
            if (p !in nodes.indices) return false
            memo[i]?.let { return it }
            return (p in lists || under(p)).also { memo[i] = it }
        }
        return nodes.indices.filter(::under).toSet()
    }
}

/** 한 시점의 화면 상태 */
data class ScreenSnapshot(
    val foregroundPackage: String?,
    val elements: List<UiElement>,
    /** 앞 앱의 마지막 액티비티 (창 전환 이벤트로 알아냄, 모르면 null) */
    val activity: String? = null,
    /** 활성 창 제목 (앱이 정하면 화면 이름, 아니면 앱 이름) */
    val windowTitle: String? = null,
    /** 활성 창이 화면보다 작은 앱 창(팝업 메뉴·대화상자) */
    val popup: Boolean = false,
) {
    /** 텍스트/설명/id가 있거나 누를 수 있는 요소만. 빈 레이아웃 노드는 덤프를 지저분하게 만든다. */
    fun meaningful(): List<UiElement> = elements.filter {
        it.text.isNotEmpty() || it.desc.isNotEmpty() || it.resourceId.isNotEmpty() || it.clickable || it.scrollable
    }

    /** 되풀이되는 목록(컬렉션) 안 요소의 번호 ([ListScan]) */
    fun inCollection(): Set<Int> = ListScan.inside(elements.map { ListScan.Node(it.parent, it.className, it.resourceId, it.scrollable) })

    fun toDumpText(): String = buildString {
        append("foreground=").append(foregroundPackage).append('\n')
        append("activity=").append(activity).append('\n')
        append("windowTitle=").append(windowTitle).append('\n')
        if (popup) append("popup=true\n")
        append("screen=").append(ScreenPrint.of(this@ScreenSnapshot).let { "${it.name} ${it.key}" }).append('\n')
        // 넘기기 대상: 세로(아래·위로 넘기기)와 가로 목록(옆으로 넘기기)을 요소 번호로
        mainScrollable()?.let { append("scrollMain=").append(it.index).append('\n') }
        horizontalScrollables().takeIf { it.isNotEmpty() }?.let { hs ->
            append("scrollSide=").append(hs.joinToString(" ") { h -> "${h.index}" + labelsIn(h).joinToString("·", "(", ")").takeIf { it != "()" }.orEmpty() }).append('\n')
        }
        append("elements=").append(elements.size).append(" (아래는 의미 있는 요소만)\n")
        meaningful().forEach { append(it.toLine()).append('\n') }
    }

    fun findAll(selector: Selector): List<UiElement> {
        val base = elements.filter { matches(it, selector) }
        val near = selector.near ?: return base
        val anchors = findAll(near.copy(index = 0)).map { it.index }
        // 묶음이 작은 것(기준 요소와 가장 가까운 것)부터
        val byIndex = base.associateBy { it.index }
        return NearMatch.filter(base.map { it.index }, anchors) { i -> elements.getOrNull(i)?.parent ?: -1 }.mapNotNull(byIndex::get)
    }

    fun find(selector: Selector): UiElement? = findAll(selector).getOrNull(selector.index)

    /**
     * 스크롤할 대상. 가장 넓은 것을 고르고, 넓이가 같으면 더 안쪽(트리 순서상 뒤) 요소를 고른다.
     * 삼성 설정처럼 바깥 ScrollView(접히는 헤더)와 안쪽 RecyclerView(실제 목록)가 같은 크기로 겹칠 때
     * 바깥 것을 고르면 헤더만 접히고 목록은 안 내려간다.
     */
    /**
     * 위아래로 넘길 큰 목록. 세로 목록을 먼저 고른다: 화면에서 가장 큰 것이 가로 배너·ViewPager면
     * "아래로 넘기기"가 옆으로 넘어가 버린다. 세로 목록이 없으면 예전처럼 가장 큰 것
     */
    fun mainScrollable(): UiElement? {
        val all = elements.filter { it.scrollable }
        val byArea = compareBy<UiElement>({ it.bounds.width().toLong() * it.bounds.height() }, { it.index })
        return all.filterNot(::isHorizontal).maxWithOrNull(byArea) ?: all.maxWithOrNull(byArea)
    }

    /**
     * 옆으로 넘기는 목록(카드 줄, 배너, 탭 페이지). 작은 목록(카드 줄·배너)을 큰 것부터 먼저, 탭 페이지([isPage])는 뒤에.
     * 탭 페이지를 넘기면 화면 전체가 다른 탭으로 바뀌어서, 카드 줄 안을 찾을 때 먼저 고르면 엉뚱한 데로 간다
     * (S25 갤스 게임 탭: Gemma가 맨 앞의 탭 페이지만 넘겨 추천 → 인기 → 사전 예약으로 맴돎, QA.md AF)
     */
    fun horizontalScrollables(): List<UiElement> = elements.filter { it.scrollable && isHorizontal(it) }
        .sortedWith(compareBy<UiElement> { isPage(it) }.thenByDescending { it.bounds.width().toLong() * it.bounds.height() })

    /** 화면 높이의 40% 넘게 차지하는 가로 목록 = 탭 페이지(ViewPager로 된 하위 탭 등) */
    fun isPage(list: UiElement): Boolean {
        val screenH = elements.maxOfOrNull { it.bounds.bottom } ?: return false
        return screenH > 0 && list.bounds.height() >= screenH * 0.4
    }

    /** [list] 안에 보이는 글자 (앞에서부터 [max]개). AI에게 어느 가로 목록인지 알려 줄 때 */
    fun labelsIn(list: UiElement, max: Int = 2): List<String> = elements.asSequence()
        .filter { it !== list && list.bounds.contains(it.bounds) }
        .map { it.text.ifBlank { it.desc }.replace('\n', ' ').trim(' ', ',', '·') }
        .filter { it.isNotEmpty() && it.length <= 20 }
        .distinct().take(max).toList()

    private fun matches(e: UiElement, s: Selector): Boolean = s.matches(e.text, e.desc, e.resourceId, e.className)
}

object ScreenReader {
    private const val MAX_NODES = 2000

    /**
     * 현재 화면을 읽는다.
     * 활성 창을 먼저, 그 다음 다른 앱 창(팝업/다이얼로그)을 읽는다.
     * 상태바/내비게이션바 같은 시스템 창은 "홈" 같은 글자가 잘못 매치될 수 있어 제외한다.
     */
    fun snapshot(service: AccessibilityService): ScreenSnapshot {
        val roots = mutableListOf<AccessibilityNodeInfo>()
        val seenWindowIds = mutableSetOf<Int>()

        service.rootInActiveWindow?.let {
            roots += it
            seenWindowIds += it.windowId
        }
        // getWindows()는 서비스 연결 직후 등 일부 상황에서 예외를 낼 수 있다.
        val windows = runCatching { service.windows }.getOrDefault(emptyList())
        val activeWindow = roots.firstOrNull()?.let { r -> windows.firstOrNull { it.id == r.windowId } }
        val title = activeWindow?.title?.toString()
        val popup = activeWindow?.takeIf { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }?.let { w ->
            val b = Rect().also(w::getBoundsInScreen)
            val dm = service.resources.displayMetrics
            b.width() < dm.widthPixels * 0.9f || b.height() < dm.heightPixels * 0.7f
        } ?: false
        for (w in windows) {
            if (w.type != AccessibilityWindowInfo.TYPE_APPLICATION) continue
            if (w.id in seenWindowIds) continue
            w.root?.let {
                roots += it
                seenWindowIds += w.id
            }
        }

        val elements = mutableListOf<UiElement>()
        for (root in roots) collect(root, -1, elements)
        val pkg = roots.firstOrNull()?.packageName?.toString()
        return ScreenSnapshot(
            foregroundPackage = pkg,
            elements = elements,
            activity = pkg?.let { (service as? RoutineAccessibilityService)?.activityOf(it) },
            windowTitle = title,
            popup = popup,
        )
    }

    private fun collect(node: AccessibilityNodeInfo, parent: Int, out: MutableList<UiElement>) {
        if (out.size >= MAX_NODES) return
        var me = parent
        if (node.isVisibleToUser) {
            me = out.size
            val r = Rect()
            node.getBoundsInScreen(r)
            out += UiElement(
                index = out.size,
                node = node,
                packageName = node.packageName?.toString().orEmpty(),
                className = node.className?.toString().orEmpty(),
                text = node.text?.toString().orEmpty(),
                desc = node.contentDescription?.toString().orEmpty(),
                resourceId = node.viewIdResourceName.orEmpty(),
                clickable = node.isClickable,
                scrollable = node.isScrollable,
                bounds = r,
                selected = node.isSelected,
                parent = parent,
                editable = node.isEditable,
                focused = node.isFocused,
                checked = node.isChecked,
            )
        }
        for (i in 0 until node.childCount) {
            node.getChild(i)?.let { collect(it, me, out) }
        }
    }
}

/**
 * [Selector.near] 계산 (안드로이드 객체 없이 단위 테스트). 후보마다 가장 가까운 기준 요소와의 공통 부모를 찾고,
 * 그 공통 부모 아래에 다른 후보가 없으면 같은 묶음(카드)으로 본다. 묶음이 작은(공통 부모가 깊은) 것부터.
 */
object NearMatch {
    fun filter(cands: List<Int>, anchors: List<Int>, parentOf: (Int) -> Int): List<Int> {
        if (anchors.isEmpty()) return emptyList()
        fun chain(i: Int): List<Int> = generateSequence(i) { p -> parentOf(p).takeIf { it >= 0 } }.toList()
        val chains = cands.associateWith { chain(it) }
        val out = mutableListOf<Pair<Int, Int>>() // 후보, 공통 부모 깊이
        for (c in cands) {
            val cc = chains.getValue(c)
            var best = -1
            for (a in anchors) {
                if (a == c) continue
                val ac = chain(a).toSet()
                val lca = cc.firstOrNull { it in ac } ?: continue
                // 그 공통 부모 아래에 다른 후보가 있으면 이 기준 요소는 이 후보만의 것이 아니다
                if (cands.any { o -> o != c && lca in chains.getValue(o) }) continue
                val depth = cc.size - cc.indexOf(lca)
                if (depth > best) best = depth
            }
            if (best >= 0) out += c to best
        }
        return out.sortedByDescending { it.second }.map { it.first }
    }
}

/**
 * 가로 목록인지: 클래스(HorizontalScrollView·ViewPager), 접근성 목록 정보(한 줄에 여러 칸), 아니면 모양(가로가 세로의 두 배 넘음).
 * 접근성이 넘기는 방향을 직접 알려 주지 않아서 이 셋으로 짐작한다
 */
fun isHorizontal(e: UiElement): Boolean {
    val c = e.className
    if (c.endsWith("HorizontalScrollView") || c.contains("ViewPager")) return true
    val info = runCatching { e.node.collectionInfo }.getOrNull()
    if (info != null && info.rowCount == 1 && info.columnCount > 1) return true
    if (info != null && info.columnCount <= 1 && info.rowCount > 1) return false
    return e.bounds.width() >= 2 * e.bounds.height()
}
