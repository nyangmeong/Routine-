package io.nyangmeong.smartroutine.entry

import android.content.Context
import android.content.Intent
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat
import io.nyangmeong.smartroutine.R
import io.nyangmeong.smartroutine.SrLog
import io.nyangmeong.smartroutine.recipe.Machine

/**
 * 레시피마다 앱 바로가기를 등록한다 (앱 아이콘 길게 누르기 메뉴에 나오는 항목).
 * Discord의 "채팅방 열기"처럼, 모드 및 루틴이 이 바로가기를 동작으로 고를 수 있을 것으로 기대한다.
 * → 1단계에서 실제로 목록에 뜨는지 확인 필요.
 */
object ShortcutPublisher {
    private const val TAG = "Shortcuts"

    fun publish(context: Context, recipes: List<Machine>) {
        val max = ShortcutManagerCompat.getMaxShortcutCountPerActivity(context)
        val shortcuts = recipes.take(max).map { r ->
            ShortcutInfoCompat.Builder(context, "run_${r.id}")
                .setShortLabel(r.name.take(25))
                .setLongLabel("${r.name} 실행".take(45))
                .setIcon(IconCompat.createWithResource(context, R.mipmap.ic_launcher))
                .setIntent(
                    Intent(Intent.ACTION_VIEW, RunRecipeActivity.runUri(r.id))
                        .setClass(context, RunRecipeActivity::class.java)
                )
                .build()
        }
        try {
            val ok = ShortcutManagerCompat.setDynamicShortcuts(context, shortcuts)
            SrLog.i(TAG, "publish: ${shortcuts.size}개 등록 (최대 $max) → $ok: ${shortcuts.map { it.id }}")
            if (recipes.size > max) SrLog.w(TAG, "바로가기 최대 개수 초과: ${recipes.size - max}개 누락")
        } catch (e: Exception) {
            // 등록 횟수 제한(rate limit) 등에 걸리면 IllegalStateException
            SrLog.e(TAG, "바로가기 등록 실패", e)
        }
    }
}
