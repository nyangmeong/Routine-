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

    fun toDumpText(): String = buildString {
        append("foreground=").append(foregroundPackage).append('\n')
        append("activity=").append(activity).append('\n')
        append("windowTitle=").append(windowTitle).append('\n')
        if (popup) append("popup=true\n")
        append("screen=").append(ScreenPrint.of(this@ScreenSnapshot).let { "${it.name} ${it.key}" }).append('\n')
        append("elements=").append(elements.size).append(" (아래는 의미 있는 요소만)\n")
        meaningful().forEach { append(it.toLine()).append('\n') }
    }

    fun findAll(selector: Selector): List<UiElement> = elements.filter { matches(it, selector) }

    fun find(selector: Selector): UiElement? = findAll(selector).getOrNull(selector.index)

    /**
     * 스크롤할 대상. 가장 넓은 것을 고르고, 넓이가 같으면 더 안쪽(트리 순서상 뒤) 요소를 고른다.
     * 삼성 설정처럼 바깥 ScrollView(접히는 헤더)와 안쪽 RecyclerView(실제 목록)가 같은 크기로 겹칠 때
     * 바깥 것을 고르면 헤더만 접히고 목록은 안 내려간다.
     */
    fun mainScrollable(): UiElement? = elements.filter { it.scrollable }
        .maxWithOrNull(compareBy<UiElement>({ it.bounds.width().toLong() * it.bounds.height() }, { it.index }))

    private fun matches(e: UiElement, s: Selector): Boolean {
        if (s.textAny.isNotEmpty()) {
            val t = e.text.trim()
            val d = e.desc.trim()
            if (s.textAny.none { want -> want.trim().let { it == t || it == d } }) return false
        }
        if (s.textContains.isNotEmpty()) {
            if (s.textContains.none { e.text.contains(it) || e.desc.contains(it) }) return false
        }
        if (s.resourceId != null) {
            val ok = if (s.resourceId.contains(":id/")) e.resourceId == s.resourceId
            else e.resourceId.endsWith(":id/${s.resourceId}") || e.resourceId == s.resourceId
            if (!ok) return false
        }
        if (s.className != null && !e.className.endsWith(s.className)) return false
        return true
    }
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
        for (root in roots) collect(root, elements)
        val pkg = roots.firstOrNull()?.packageName?.toString()
        return ScreenSnapshot(
            foregroundPackage = pkg,
            elements = elements,
            activity = pkg?.let { (service as? RoutineAccessibilityService)?.activityOf(it) },
            windowTitle = title,
            popup = popup,
        )
    }

    private fun collect(node: AccessibilityNodeInfo, out: MutableList<UiElement>) {
        if (out.size >= MAX_NODES) return
        if (node.isVisibleToUser) {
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
            )
        }
        for (i in 0 until node.childCount) {
            node.getChild(i)?.let { collect(it, out) }
        }
    }
}
