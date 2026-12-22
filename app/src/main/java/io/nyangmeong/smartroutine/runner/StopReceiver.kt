package io.nyangmeong.smartroutine.runner

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.widget.Toast
import io.nyangmeong.smartroutine.SrLog

/** 실행 중 알림의 [중단] 버튼 */
class StopReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        SrLog.i("Stop", "알림에서 중단 요청")
        val stopped = RecipeRunner.stop("알림에서 중단")
        Toast.makeText(context, if (stopped) "SmartRoutine 중단" else "실행 중인 작업 없음", Toast.LENGTH_SHORT).show()
        if (!stopped) Notifier.clearRunning(context)
    }
}
