package io.nyangmeong.smartroutine.ui

import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.material.icons.Icons
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp

/**
 * 앱 테마: 시스템 다크 모드를 따르고, Android 12 이상이면 배경화면 색(다이내믹 컬러)을 쓴다.
 */
@Composable
fun AppTheme(content: @Composable () -> Unit) {
    val dark = isSystemInDarkTheme()
    val ctx = LocalContext.current
    val scheme = when {
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> if (dark) dynamicDarkColorScheme(ctx) else dynamicLightColorScheme(ctx)
        dark -> darkColorScheme()
        else -> lightColorScheme()
    }
    MaterialTheme(colorScheme = scheme, content = content)
}

/** 녹화 아이콘 (가운데 채운 원 + 바깥 고리). 기본 아이콘 묶음에 없어서 직접 그림 */
val Icons.Filled.Record: ImageVector by lazy {
    ImageVector.Builder("Record", 24.dp, 24.dp, 24f, 24f).apply {
        path(fill = SolidColor(Color.Black)) {
            // 바깥 고리: 반지름 10 원에서 반지름 8 원을 뺌 (evenOdd)
            moveTo(12f, 2f)
            arcToRelative(10f, 10f, 0f, true, true, 0f, 20f)
            arcToRelative(10f, 10f, 0f, true, true, 0f, -20f)
            close()
            moveTo(12f, 4f)
            arcToRelative(8f, 8f, 0f, true, false, 0f, 16f)
            arcToRelative(8f, 8f, 0f, true, false, 0f, -16f)
            close()
            // 가운데 원: 반지름 5
            moveTo(12f, 7f)
            arcToRelative(5f, 5f, 0f, true, true, 0f, 10f)
            arcToRelative(5f, 5f, 0f, true, true, 0f, -10f)
            close()
        }
    }.build()
}
