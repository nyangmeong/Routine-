package io.nyangmeong.smartroutine.service

import android.accessibilityservice.AccessibilityService
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import io.nyangmeong.smartroutine.SrLog

/**
 * 실행 중에 화면 오른쪽 아래에 뜨는 작은 팝업: [경과 시간] [‖ 일시정지 / ▶ 재개] [✕ 중단].
 * (삼성 루틴의 터치 매크로 실행 팝업과 같은 형식)
 *
 * 접근성 서비스의 TYPE_ACCESSIBILITY_OVERLAY 창이라 "다른 앱 위에 표시" 권한이 필요 없다.
 * 포커스를 받지 않는 창이라 키 입력과 "활성 창"이 바뀌지 않고, ScreenReader도 앱 창만 읽으므로 레시피 매칭에 끼지 않는다.
 * 레시피 탭은 대부분 ACTION_CLICK이라 팝업이 버튼을 가려도 눌린다 (좌표 탭으로 대체될 때만 가릴 수 있음).
 * 팝업은 끌어서 옮길 수 있고, 옮긴 자리는 다음에 띄울 때도 쓴다(앱을 다시 켜기 전까지).
 */
class RunOverlay(private val service: AccessibilityService) {
    private companion object {
        const val TAG = "Overlay"
    }

    /**
     * 팝업 아이콘. 글자(❚❚, ✕)는 폰트마다 굵기와 크기가 제각각이라 직접 그린다.
     * 세 아이콘 모두 같은 선 굵기([stroke])와 같은 크기(18dp 상자)로 맞춘다.
     */
    private class Icon(private val kind: Kind, private val stroke: Float) : Drawable() {
        enum class Kind { PAUSE, PLAY, CLOSE, CHECK, REC }

        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            strokeWidth = stroke
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }

        override fun draw(canvas: Canvas) {
            val b = bounds
            val w = b.width().toFloat()
            val h = b.height().toFloat()
            val l = b.left.toFloat()
            val t = b.top.toFloat()
            when (kind) {
                Kind.PAUSE -> {
                    // 가는 막대 두 개 (선 굵기만큼, 끝은 둥글게)
                    paint.style = Paint.Style.STROKE
                    val top = t + h * 0.2f
                    val bottom = t + h * 0.8f
                    canvas.drawLine(l + w * 0.36f, top, l + w * 0.36f, bottom, paint)
                    canvas.drawLine(l + w * 0.64f, top, l + w * 0.64f, bottom, paint)
                }
                Kind.PLAY -> {
                    paint.style = Paint.Style.FILL_AND_STROKE
                    val path = Path().apply {
                        moveTo(l + w * 0.32f, t + h * 0.2f)
                        lineTo(l + w * 0.78f, t + h * 0.5f)
                        lineTo(l + w * 0.32f, t + h * 0.8f)
                        close()
                    }
                    canvas.drawPath(path, paint)
                }
                Kind.CHECK -> {
                    paint.style = Paint.Style.STROKE
                    val path = Path().apply {
                        moveTo(l + w * 0.22f, t + h * 0.52f)
                        lineTo(l + w * 0.42f, t + h * 0.72f)
                        lineTo(l + w * 0.80f, t + h * 0.30f)
                    }
                    canvas.drawPath(path, paint)
                }
                Kind.REC -> {
                    paint.style = Paint.Style.FILL
                    paint.color = Color.rgb(255, 69, 58)
                    canvas.drawCircle(l + w / 2, t + h / 2, w * 0.22f, paint)
                    paint.color = Color.WHITE
                }
                Kind.CLOSE -> {
                    paint.style = Paint.Style.STROKE
                    val r = RectF(l + w * 0.24f, t + h * 0.24f, l + w * 0.76f, t + h * 0.76f)
                    canvas.drawLine(r.left, r.top, r.right, r.bottom, paint)
                    canvas.drawLine(r.right, r.top, r.left, r.bottom, paint)
                }
            }
        }

        override fun setAlpha(alpha: Int) {
            paint.alpha = alpha
        }

        override fun setColorFilter(colorFilter: ColorFilter?) {
            paint.colorFilter = colorFilter
        }

        @Deprecated("Deprecated in Java")
        override fun getOpacity() = PixelFormat.TRANSLUCENT
    }

    private val main = Handler(Looper.getMainLooper())
    private var view: View? = null
    private var timeText: TextView? = null
    private var pauseButton: ImageView? = null
    private var startedAt = 0L
    private var pausedAt = 0L
    private var pausedTotal = 0L
    private var onTogglePause: (() -> Boolean)? = null
    private var onStop: (() -> Unit)? = null
    private var onSave: (() -> Unit)? = null
    private var recording = false
    /** 끌어 옮긴 자리 (오른쪽·아래에서 떨어진 px). null이면 기본 자리 */
    private var placedX: Int? = null
    private var placedY: Int? = null

    /** 지금 팝업이 차지한 화면 자리. 녹화가 사진에서 그림을 자를 때 이 자리를 피한다. 어느 스레드에서 읽어도 된다 */
    @Volatile
    var bounds: android.graphics.Rect? = null
        private set

    private val ticker = object : Runnable {
        override fun run() {
            val now = if (pausedAt > 0) pausedAt else System.currentTimeMillis()
            val sec = (now - startedAt - pausedTotal) / 1000
            timeText?.text = "%d:%02d".format(sec / 60, sec % 60)
            main.postDelayed(this, 500)
        }
    }

    /**
     * 팝업 표시. 어느 스레드에서 불러도 된다.
     * [onTogglePause]: ‖/▶를 눌렀을 때, 바뀐 뒤 일시정지 여부를 돌려준다. [onStop]: ✕를 눌렀을 때.
     */
    fun show(onTogglePause: () -> Boolean, onStop: () -> Unit) = open(recording = false) {
        this.onTogglePause = onTogglePause
        this.onStop = onStop
    }

    /** 녹화 팝업: [● 경과 시간] [✓ 저장] [✕ 취소]. */
    fun showRecording(onSave: () -> Unit, onCancel: () -> Unit) = open(recording = true) {
        this.onSave = onSave
        this.onStop = onCancel
    }

    private fun open(recording: Boolean, setup: () -> Unit) = main.post {
        hideNow()
        this.recording = recording
        onTogglePause = null
        onSave = null
        setup()
        startedAt = System.currentTimeMillis()
        pausedAt = 0L
        pausedTotal = 0L
        try {
            val v = build()
            val lp = WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT,
            ).apply {
                gravity = Gravity.BOTTOM or Gravity.END
                x = placedX ?: dp(16)
                y = placedY ?: dp(110) // 앱 하단 탭바(갤스 혜택/메뉴 등) 위
            }
            v.addOnLayoutChangeListener { lv, _, _, _, _, _, _, _, _ -> updateBounds(lv) }
            (v as? DragRow)?.onDrag = { dx, dy, done ->
                // 오른쪽·아래 기준이라 손가락이 오른쪽으로 가면 x가 준다
                val dm = service.resources.displayMetrics
                lp.x = (lp.x - dx).coerceIn(0, (dm.widthPixels - v.width).coerceAtLeast(0))
                lp.y = (lp.y - dy).coerceIn(0, (dm.heightPixels - v.height).coerceAtLeast(0))
                runCatching { wm().updateViewLayout(v, lp) }
                if (done) {
                    placedX = lp.x
                    placedY = lp.y
                    SrLog.d(TAG, "팝업 옮김: 오른쪽 ${lp.x}px, 아래 ${lp.y}px")
                    main.post { updateBounds(v) }
                }
            }
            wm().addView(v, lp)
            view = v
            main.post(ticker)
            SrLog.d(TAG, "show (recording=$recording)")
        } catch (e: Exception) {
            SrLog.e(TAG, "팝업 표시 실패 (실행은 계속됨)", e)
        }
    }

    /** 일시정지 표시 갱신 (딥링크 등 팝업 밖에서 바뀐 경우도 맞춘다). 어느 스레드에서 불러도 된다. */
    fun setPaused(paused: Boolean) = main.post { applyPaused(paused) }

    private fun applyPaused(paused: Boolean) {
        val now = System.currentTimeMillis()
        if (paused && pausedAt == 0L) pausedAt = now
        if (!paused && pausedAt > 0) {
            pausedTotal += now - pausedAt
            pausedAt = 0L
        }
        pauseButton?.apply {
            setImageDrawable(icon(if (paused) Icon.Kind.PLAY else Icon.Kind.PAUSE))
            contentDescription = if (paused) "재개" else "일시정지"
        }
        timeText?.alpha = if (paused) 0.5f else 1f
    }

    /** 팝업 닫기. 어느 스레드에서 불러도 된다. */
    fun hide() = main.post { hideNow() }

    private fun hideNow() {
        main.removeCallbacks(ticker)
        view?.let {
            runCatching { wm().removeView(it) }.onFailure { e -> SrLog.w(TAG, "팝업 제거 실패: $e") }
            SrLog.d(TAG, "hide")
        }
        view = null
        bounds = null
        timeText = null
        pauseButton = null
    }

    private fun build(): View {
        val ctx = service
        val root = DragRow(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(6), dp(6), dp(6))
            background = GradientDrawable().apply {
                cornerRadius = dp(24).toFloat()
                setColor(Color.argb(220, 30, 30, 30))
            }
            elevation = dp(4).toFloat()
        }
        if (recording) root.addView(ImageView(ctx).apply {
            setImageDrawable(icon(Icon.Kind.REC))
            layoutParams = LinearLayout.LayoutParams(dp(18), dp(18)).apply { marginEnd = dp(6) }
        })
        timeText = TextView(ctx).apply {
            text = "0:00"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setPadding(0, 0, dp(6), 0)
        }
        root.addView(timeText)
        if (recording) {
            root.addView(button(Icon.Kind.CHECK, "저장") {
                SrLog.i(TAG, "✓ 녹화 저장 누름")
                onSave?.invoke()
            })
            root.addView(button(Icon.Kind.CLOSE, "취소") {
                SrLog.i(TAG, "✕ 녹화 취소 누름")
                onStop?.invoke()
            })
            return root
        }
        pauseButton = button(Icon.Kind.PAUSE, "일시정지") {
            val paused = onTogglePause?.invoke() ?: false
            SrLog.i(TAG, "‖/▶ 누름 → paused=$paused")
            applyPaused(paused)
        }
        root.addView(pauseButton)
        root.addView(button(Icon.Kind.CLOSE, "중단") {
            SrLog.i(TAG, "✕ 중단 누름")
            onStop?.invoke()
        })
        return root
    }

    // ── 녹화 중 질문 카드 ──

    private var askView: View? = null

    /**
     * 화면 아래쪽에 질문 카드를 띄운다 (녹화 팝업과 따로). 항목 하나를 누르면 [onPick](항목),
     * 맨 아래 [noneLabel]을 누르면 [onPick](null). 새 질문이 오면 이전 것은 null로 닫힌다.
     */
    fun ask(question: String, options: List<String>, noneLabel: String, onPick: (String?) -> Unit) = main.post {
        closeAsk()
        try {
            val ctx = service
            var done = false
            val pick = { v: String? ->
                if (!done) {
                    done = true
                    closeAsk()
                    onPick(v)
                }
            }
            val root = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(16), dp(12), dp(16), dp(8))
                background = GradientDrawable().apply {
                    cornerRadius = dp(16).toFloat()
                    setColor(Color.argb(235, 30, 30, 30))
                }
                elevation = dp(6).toFloat()
            }
            // 질문은 4줄까지 (화면 이름이 아주 길어도 카드가 화면을 넘어 버튼을 못 누르는 일이 없게)
            root.addView(TextView(ctx).apply {
                text = question
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                setPadding(0, 0, 0, dp(6))
                maxLines = 4
                ellipsize = android.text.TextUtils.TruncateAt.END
            })
            // 항목은 스크롤 목록, 높이는 화면의 45%까지
            val list = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
            val maxListH = (service.resources.displayMetrics.heightPixels * 0.45f).toInt()
            val scroll = object : ScrollView(ctx) {
                override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) =
                    super.onMeasure(widthMeasureSpec, View.MeasureSpec.makeMeasureSpec(maxListH, View.MeasureSpec.AT_MOST))
            }.apply { addView(list) }
            root.addView(scroll)
            fun row(label: String, dim: Boolean, onClick: () -> Unit) = TextView(ctx).apply {
                text = label
                setTextColor(if (dim) Color.LTGRAY else Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
                setPadding(dp(8), dp(10), dp(8), dp(10))
                maxLines = 2
                ellipsize = android.text.TextUtils.TruncateAt.END
                setOnClickListener { onClick() }
            }
            options.forEach { o -> list.addView(row("· $o", false) { pick(o) }) }
            // '안 누름'은 목록 밖 맨 아래에 늘 보이게 (카드를 닫는 길)
            root.addView(row(noneLabel, true) { pick(null) })
            val lp = WindowManager.LayoutParams(
                (service.resources.displayMetrics.widthPixels * 0.9f).toInt(),
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT,
            ).apply {
                gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
                y = dp(170) // 녹화 팝업 위
            }
            wm().addView(root, lp)
            askView = root
            askCancel = { pick(null) }
            SrLog.d(TAG, "질문 표시: $question (${options.size}개)")
        } catch (e: Exception) {
            SrLog.e(TAG, "질문 표시 실패", e)
            onPick(null)
        }
    }

    private var askCancel: (() -> Unit)? = null

    /** 열려 있는 질문을 "고르지 않음"으로 닫는다 (녹화 저장·취소 때) */
    fun dismissAsk() = main.post { askCancel?.invoke() }

    private fun closeAsk() {
        askCancel = null
        askView?.let { v -> runCatching { wm().removeView(v) }.onFailure { SrLog.w(TAG, "질문 제거 실패: $it") } }
        askView = null
    }

    private fun updateBounds(v: View) {
        val loc = IntArray(2)
        v.getLocationOnScreen(loc)
        bounds = android.graphics.Rect(loc[0], loc[1], loc[0] + v.width, loc[1] + v.height)
    }

    /** 끌면 옮기는 줄: 손가락이 조금(터치 슬롭) 넘게 움직이면 버튼 누르기 대신 옮기기로 가로챈다 */
    private class DragRow(ctx: android.content.Context) : LinearLayout(ctx) {
        /** 움직인 양(px)과 끝났는지 */
        var onDrag: ((dx: Int, dy: Int, done: Boolean) -> Unit)? = null
        private val slop = android.view.ViewConfiguration.get(ctx).scaledTouchSlop
        private var downX = 0f
        private var downY = 0f
        private var lastX = 0f
        private var lastY = 0f
        private var dragging = false

        override fun onInterceptTouchEvent(e: android.view.MotionEvent): Boolean {
            when (e.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> {
                    downX = e.rawX; downY = e.rawY; lastX = e.rawX; lastY = e.rawY
                    dragging = false
                }
                android.view.MotionEvent.ACTION_MOVE ->
                    if (!dragging && (kotlin.math.abs(e.rawX - downX) > slop || kotlin.math.abs(e.rawY - downY) > slop)) dragging = true
            }
            return dragging
        }

        @android.annotation.SuppressLint("ClickableViewAccessibility")
        override fun onTouchEvent(e: android.view.MotionEvent): Boolean {
            when (e.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> {
                    downX = e.rawX; downY = e.rawY; lastX = e.rawX; lastY = e.rawY
                    dragging = false
                }
                android.view.MotionEvent.ACTION_MOVE -> {
                    if (!dragging && (kotlin.math.abs(e.rawX - downX) > slop || kotlin.math.abs(e.rawY - downY) > slop)) dragging = true
                    if (dragging) {
                        onDrag?.invoke((e.rawX - lastX).toInt(), (e.rawY - lastY).toInt(), false)
                        lastX = e.rawX; lastY = e.rawY
                    }
                }
                android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL -> {
                    if (dragging) onDrag?.invoke((e.rawX - lastX).toInt(), (e.rawY - lastY).toInt(), true)
                    dragging = false
                }
            }
            return true
        }
    }

    private fun icon(kind: Icon.Kind) = Icon(kind, dp(2).toFloat() + 0.5f)

    private fun button(kind: Icon.Kind, desc: String, onClick: () -> Unit) = ImageView(service).apply {
        setImageDrawable(icon(kind))
        contentDescription = desc
        val pad = dp(11) // 40dp 터치 영역 안에 18dp 아이콘
        setPadding(pad, pad, pad, pad)
        layoutParams = LinearLayout.LayoutParams(dp(40), dp(40))
        setOnClickListener { onClick() }
    }

    private fun wm() = service.getSystemService(WindowManager::class.java)

    private fun dp(v: Int) = (v * service.resources.displayMetrics.density).toInt()
}
