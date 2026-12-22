package io.nyangmeong.smartroutine.runner

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import io.nyangmeong.smartroutine.SrLog
import io.nyangmeong.smartroutine.ui.MainActivity

/**
 * 실행 결과 알림. 루틴이 새벽에 돌아도 나중에 결과를 확인할 수 있게 한다.
 * 실패는 높은 중요도, 성공은 조용한 알림.
 */
object Notifier {
    private const val TAG = "Notifier"
    private const val CH_FAIL = "run_fail"
    private const val CH_OK = "run_ok"
    private const val CH_INFO = "info"
    private const val CH_RUN = "running"
    private const val RUNNING_ID = 1

    fun ensureChannels(context: Context) {
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        nm.createNotificationChannel(NotificationChannel(CH_FAIL, "실행 실패", NotificationManager.IMPORTANCE_HIGH))
        nm.createNotificationChannel(NotificationChannel(CH_OK, "실행 성공", NotificationManager.IMPORTANCE_LOW))
        nm.createNotificationChannel(NotificationChannel(CH_INFO, "안내", NotificationManager.IMPORTANCE_DEFAULT))
        nm.createNotificationChannel(NotificationChannel(CH_RUN, "실행 중", NotificationManager.IMPORTANCE_LOW))
    }

    /**
     * 실행 결과. [title]은 설정한 결과 문구 그대로 (모드 및 루틴 알림 트리거 키워드로 쓰므로 이모지 등을 붙이지 않는다).
     * 성공은 조용한 채널, 실패/중단은 눈에 띄는 채널.
     */
    fun runResult(context: Context, success: Boolean, title: String, detail: String) =
        post(context, if (success) CH_OK else CH_FAIL, title, detail)

    fun info(context: Context, title: String, message: String) = post(context, CH_INFO, title, message)

    /** 실행 중 표시. [중단] 버튼으로 언제든 멈출 수 있다 (폰을 쓰는 중에 루틴이 돌 수 있으므로). */
    fun running(context: Context, recipeName: String) {
        ensureChannels(context)
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            SrLog.w(TAG, "알림 권한 없음 → 실행 중 알림 생략 (중단은 smartroutine://stop 또는 다른 앱으로 이동)")
            return
        }
        val stop = PendingIntent.getBroadcast(
            context, 0, Intent(context, StopReceiver::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val n = NotificationCompat.Builder(context, CH_RUN)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle("▶ $recipeName 실행 중")
            .setContentText("화면 팝업의 ❚❚ 일시정지 · ✕ 중지, 또는 [중단]. 다른 앱으로 이동해도 멈춥니다")
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(android.R.drawable.ic_media_pause, "중단", stop)
            .build()
        try {
            NotificationManagerCompat.from(context).notify(RUNNING_ID, n)
        } catch (e: SecurityException) {
            SrLog.e(TAG, "실행 중 알림 표시 실패", e)
        }
    }

    fun clearRunning(context: Context) = NotificationManagerCompat.from(context).cancel(RUNNING_ID)

    private fun post(context: Context, channel: String, title: String, message: String) {
        ensureChannels(context)
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            SrLog.w(TAG, "알림 권한 없음 → 알림 생략: $title / $message")
            return
        }
        val open = PendingIntent.getActivity(
            context, 0, Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE
        )
        val n = NotificationCompat.Builder(context, channel)
            .setSmallIcon(android.R.drawable.stat_notify_more)
            .setContentTitle(title)
            .setContentText(message)
            .setStyle(NotificationCompat.BigTextStyle().bigText(message))
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()
        try {
            NotificationManagerCompat.from(context).notify((System.currentTimeMillis() % Int.MAX_VALUE).toInt(), n)
        } catch (e: SecurityException) {
            SrLog.e(TAG, "알림 표시 실패", e)
        }
    }
}
