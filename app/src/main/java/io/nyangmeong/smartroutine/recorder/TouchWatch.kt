package io.nyangmeong.smartroutine.recorder

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.accessibilityservice.TouchInteractionController
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.Display
import android.view.MotionEvent
import androidx.annotation.RequiresApi
import io.nyangmeong.smartroutine.SrLog

/**
 * 녹화 중 손가락 터치를 직접 감지한다 (Android 13+, 시험 기능).
 *
 * 앱이 보내는 클릭 신호(TYPE_VIEW_CLICKED)는 앱이 표준 클릭 처리를 쓸 때만 온다. YT Music 목록 줄, 하단 시트 메뉴처럼
 * 터치를 직접 처리하는 화면은 신호가 없다. 그래서 터치 자체를 본다.
 *
 * 방법: 서비스에 터치 탐색 모드를 켜고 [TouchInteractionController]에 콜백을 둔다. 손가락이 닿으면 첫 이벤트가
 * 서비스로 오고, 좌표를 적은 뒤 곧바로 [TouchInteractionController.requestDelegating]으로 그 터치를 앱에 그대로 넘긴다.
 * 터치 탐색 모드는 녹화하는 동안에만 켠다 (켜져 있으면 시스템에 '터치 탐색 사용 중'으로 보인다).
 *
 * 안전장치: 넘기기 요청이 실패하거나 일정 시간 안에 넘겨지지 않으면 곧바로 끈다. 꺼지지 않으면 휴대폰 터치가 먹지 않기 때문.
 */
@RequiresApi(Build.VERSION_CODES.TIRAMISU)
class TouchWatch(
    private val service: AccessibilityService,
    /** 손가락이 닿은 자리 (화면 좌표), 닿은 시각(uptime). 메인 스레드 */
    private val onDown: (x: Float, y: Float, at: Long) -> Unit,
    /** 감지를 못 하게 되어 스스로 꺼짐 (이유) */
    private val onFail: (String) -> Unit,
) {
    private companion object {
        const val TAG = "Touch"
        /** 손가락이 닿은 뒤 이 시간 안에 앱으로 넘겨지지 않으면 끈다 */
        const val DELEGATE_TIMEOUT_MS = 1_000L
    }

    private val main = Handler(Looper.getMainLooper())
    private var controller: TouchInteractionController? = null
    @Volatile
    var active = false
        private set
    /** 이번 터치를 넘기기 요청했는지 (손을 떼면 다시 false) */
    private var requested = false
    private var downs = 0

    private val timeout = Runnable {
        if (active && requested) fail("터치를 앱으로 넘기지 못함 (${DELEGATE_TIMEOUT_MS}ms)")
    }

    private val callback = object : TouchInteractionController.Callback {
        override fun onMotionEvent(event: MotionEvent) {
            val c = controller ?: return
            if (!active) return
            if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                downs++
                try {
                    onDown(event.rawX, event.rawY, event.eventTime)
                } catch (e: Exception) {
                    SrLog.e(TAG, "터치 처리 오류 (넘기기는 계속)", e)
                }
            }
            if (requested) return
            requested = true
            try {
                c.requestDelegating()
                main.postDelayed(timeout, DELEGATE_TIMEOUT_MS)
            } catch (e: Exception) {
                fail("넘기기 요청 실패: ${e.message}")
            }
        }

        override fun onStateChanged(state: Int) {
            SrLog.d(TAG, "상태 ${TouchInteractionController.stateToString(state)}")
            when (state) {
                TouchInteractionController.STATE_DELEGATING, TouchInteractionController.STATE_DRAGGING -> main.removeCallbacks(timeout)
                TouchInteractionController.STATE_CLEAR -> {
                    main.removeCallbacks(timeout)
                    requested = false
                }
                // 터치 탐색(TalkBack식 읽기)으로 가면 사용자가 누를 수 없다
                TouchInteractionController.STATE_TOUCH_EXPLORING -> fail("터치 탐색 상태로 바뀜")
            }
        }
    }

    /** 감지를 켠다. 실패하면 이유를 남기고 false (녹화는 기존 방식으로 계속) */
    fun start(): Boolean {
        if (active) return true
        val info = service.serviceInfo ?: run {
            SrLog.w(TAG, "서비스 정보 없음 → 터치 감지 안 함")
            return false
        }
        if (info.capabilities and AccessibilityServiceInfo.CAPABILITY_CAN_REQUEST_TOUCH_EXPLORATION == 0) {
            SrLog.w(TAG, "터치 탐색 권한 없음 (capabilities=${info.capabilities}) → 터치 감지 안 함")
            return false
        }
        return try {
            info.flags = info.flags or AccessibilityServiceInfo.FLAG_REQUEST_TOUCH_EXPLORATION_MODE
            service.serviceInfo = info
            val c = service.getTouchInteractionController(Display.DEFAULT_DISPLAY)
            controller = c
            requested = false
            downs = 0
            active = true
            c.registerCallback(null, callback)
            SrLog.i(TAG, "터치 감지 켬 (최대 손가락 ${c.maxPointerCount})")
            true
        } catch (e: Exception) {
            SrLog.e(TAG, "터치 감지 켜기 실패", e)
            stop()
            false
        }
    }

    /** 감지를 끄고 터치 탐색 모드를 되돌린다. 여러 번 불러도 된다 */
    fun stop() {
        val wasActive = active
        active = false
        main.removeCallbacks(timeout)
        runCatching { controller?.unregisterAllCallbacks() }.onFailure { SrLog.e(TAG, "콜백 해제 실패", it) }
        controller = null
        runCatching {
            service.serviceInfo?.let { info ->
                if (info.flags and AccessibilityServiceInfo.FLAG_REQUEST_TOUCH_EXPLORATION_MODE != 0) {
                    info.flags = info.flags and AccessibilityServiceInfo.FLAG_REQUEST_TOUCH_EXPLORATION_MODE.inv()
                    service.serviceInfo = info
                }
            }
        }.onFailure { SrLog.e(TAG, "터치 탐색 모드 끄기 실패", it) }
        if (wasActive) SrLog.i(TAG, "터치 감지 끔 (감지한 터치 ${downs}번)")
    }

    private fun fail(why: String) {
        SrLog.e(TAG, "터치 감지 중단: $why")
        stop()
        onFail(why)
    }

    /** 진단용: 지금까지 감지한 터치 수 */
    val count get() = downs
}
