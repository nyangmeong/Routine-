package io.nyangmeong.smartroutine.ui

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import io.nyangmeong.smartroutine.SrLog
import io.nyangmeong.smartroutine.entry.ShortcutPublisher
import io.nyangmeong.smartroutine.recipe.Recipe
import io.nyangmeong.smartroutine.recipe.RecipeRepository
import io.nyangmeong.smartroutine.runner.Notifier
import io.nyangmeong.smartroutine.runner.RecipeRunner
import io.nyangmeong.smartroutine.runner.RunStorage
import io.nyangmeong.smartroutine.screen.ScreenDumper
import io.nyangmeong.smartroutine.service.RoutineAccessibilityService
import io.nyangmeong.smartroutine.settings.AppSettings
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : ComponentActivity() {
    companion object {
        private const val TAG = "Main"
    }

    private data class UiState(
        val a11yConnected: Boolean = false,
        val a11yCanRead: Boolean = false,
        val a11yCaps: Int = 0,
        val a11yInSettings: Boolean = false,
        val notifGranted: Boolean = false,
        val recipes: List<Recipe> = emptyList(),
        val errors: List<String> = emptyList(),
        val last: RunStorage.LastResult? = null,
        val dataDir: String = "",
        val settings: AppSettings.Values? = null,
    )

    private var state by mutableStateOf(UiState())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Notifier.ensureChannels(this)
        setContent {
            MaterialTheme {
                Surface(Modifier.fillMaxSize()) { Screen(state) }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    private fun refresh() {
        val loaded = RecipeRepository.loadAll(this)
        ShortcutPublisher.publish(this, loaded.recipes)
        state = UiState(
            a11yConnected = RoutineAccessibilityService.instance != null,
            a11yCanRead = RoutineAccessibilityService.instance?.canReadScreen == true,
            a11yCaps = RoutineAccessibilityService.instance?.capabilities ?: 0,
            a11yInSettings = RoutineAccessibilityService.isEnabledInSettings(this),
            notifGranted = ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED,
            recipes = loaded.recipes,
            errors = loaded.errors,
            last = RunStorage.loadLast(this),
            dataDir = getExternalFilesDir(null)?.absolutePath ?: "(외부 저장소 없음)",
            settings = AppSettings.load(this),
        )
        SrLog.d(TAG, "refresh: a11y=${state.a11yConnected}/${state.a11yInSettings}, notif=${state.notifGranted}, recipes=${state.recipes.size}")
    }

    private fun openAccessibilitySettings() {
        try {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        } catch (e: ActivityNotFoundException) {
            SrLog.e(TAG, "접근성 설정 화면 열기 실패", e)
            toast("접근성 설정을 열 수 없습니다. 설정 앱에서 직접 찾아 주세요.")
        }
    }

    private fun runRecipe(r: Recipe) {
        val service = RoutineAccessibilityService.instance
        when {
            service == null -> toast("먼저 접근성 서비스를 켜 주세요.")
            !RecipeRunner.start(service, r, source = "main") -> toast("이미 다른 레시피가 실행 중입니다.")
            else -> toast("${r.name} 실행")
        }
    }

    private fun startRecording() {
        val service = RoutineAccessibilityService.instance
        if (service == null) {
            toast("먼저 접근성 서비스를 켜 주세요.")
            return
        }
        service.recorder.start().fold(
            onSuccess = {
                toast("녹화 시작: 앱을 열고 평소처럼 누르세요. 끝나면 화면 팝업의 ✓")
                // 홈으로 보내서 바로 녹화할 앱을 열 수 있게 한다
                startActivity(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            },
            onFailure = { toast("녹화 시작 실패: ${it.message}") },
        )
    }

    private fun dump() {
        val service = RoutineAccessibilityService.instance
        if (service == null) {
            toast("먼저 접근성 서비스를 켜 주세요.")
            return
        }
        ScreenDumper.dumpAfter(service, 5)
        toast("5초 안에 덤프할 화면으로 이동하세요.")
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

    @Composable
    private fun Screen(s: UiState) {
        val notifLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            SrLog.i(TAG, "알림 권한 결과: $granted")
            if (!granted) toast("알림이 꺼져 있으면 실행 결과를 알려줄 수 없습니다.")
            refresh()
        }
        Column(
            Modifier
                .fillMaxSize()
                .safeDrawingPadding()
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text("SmartRoutine", style = MaterialTheme.typography.headlineMedium)

            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("준비 상태", style = MaterialTheme.typography.titleMedium)
                    StatusRow(
                        ok = s.a11yConnected && s.a11yCanRead,
                        label = when {
                            s.a11yConnected && !s.a11yCanRead -> "연결됐지만 화면 읽기 권한 없음 (capabilities=${s.a11yCaps})"
                            s.a11yConnected -> "접근성 서비스 연결됨"
                            s.a11yInSettings -> "접근성 켜짐, 연결 안 됨 (껐다 켜 보세요)"
                            else -> "접근성 서비스 꺼짐"
                        },
                        action = if (s.a11yConnected) null else ("설정 열기" to { openAccessibilitySettings() }),
                    )
                    StatusRow(
                        ok = s.notifGranted,
                        label = if (s.notifGranted) "알림 허용됨" else "알림 꺼짐 (결과 알림 불가)",
                        action = if (s.notifGranted) null else ("허용" to { notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS) }),
                    )
                }
            }

            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("레시피", style = MaterialTheme.typography.titleMedium)
                    if (s.recipes.isEmpty()) Text("레시피가 없습니다.")
                    s.recipes.forEach { r ->
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(r.name)
                                Text(
                                    "${r.id} · ${r.steps.size}단계",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = Color.Gray,
                                )
                            }
                            Button(onClick = { runRecipe(r) }) { Text("실행") }
                        }
                    }
                    s.errors.forEach { Text("⚠ $it", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
                }
            }

            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("마지막 실행", style = MaterialTheme.typography.titleMedium)
                    val last = s.last
                    if (last == null) {
                        Text("아직 실행 기록이 없습니다.")
                    } else {
                        val at = SimpleDateFormat("MM-dd HH:mm:ss", Locale.KOREA).format(Date(last.at))
                        Text("${if (last.success) "✅" else "❌"} ${last.recipeId} · $at")
                        Text(last.message, style = MaterialTheme.typography.bodySmall)
                        if (last.files.isNotEmpty()) Text("파일: ${last.files}", style = MaterialTheme.typography.bodySmall, color = Color.Gray)
                    }
                }
            }

            s.settings?.let { SettingsCard(it) }

            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("레시피 만들기", style = MaterialTheme.typography.titleMedium)
                    Button(onClick = { startRecording() }, modifier = Modifier.fillMaxWidth()) { Text("● 녹화로 레시피 만들기") }
                    Text(
                        "누르면 홈으로 갑니다. 앱을 열고 평소처럼 누른 뒤, 화면 오른쪽 아래 팝업의 ✓로 저장합니다(✕ 취소). " +
                            "가끔만 나오는 화면(동의, 업데이트)은 한 번 녹화로는 알 수 없어 나중에 보완해야 합니다.",
                        style = MaterialTheme.typography.bodySmall,
                        color = Color.Gray,
                    )
                    OutlinedButton(onClick = { dump() }, modifier = Modifier.fillMaxWidth()) { Text("5초 뒤 화면 덤프") }
                    Text("데이터 폴더: ${s.dataDir}", style = MaterialTheme.typography.bodySmall, color = Color.Gray)
                    Text("recipes/ 에 JSON을 넣으면 같은 id의 내장 레시피를 덮어씁니다.", style = MaterialTheme.typography.bodySmall, color = Color.Gray)
                }
            }

            OutlinedButton(onClick = { refresh() }, modifier = Modifier.fillMaxWidth()) { Text("새로고침") }
        }
    }

    /** 결과 알림 문구(모드 및 루틴 알림 트리거 키워드용)와 실행 중 팝업 설정 */
    @Composable
    private fun SettingsCard(initial: AppSettings.Values) {
        var success by remember(initial) { mutableStateOf(initial.successText) }
        var fail by remember(initial) { mutableStateOf(initial.failText) }
        var stopped by remember(initial) { mutableStateOf(initial.stoppedText) }
        var overlay by remember(initial) { mutableStateOf(initial.showOverlay) }
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("결과 알림 · 팝업", style = MaterialTheme.typography.titleMedium)
                Text(
                    "알림 제목이 이 문구 그대로 나옵니다. 모드 및 루틴의 알림 트리거(앱: SmartRoutine, 키워드)로 다음 루틴을 이어서 실행할 수 있습니다.\n" +
                        "치환: {name} 레시피 이름, {id} 레시피 id, {sec} 걸린 초, {message} 결과 설명",
                    style = MaterialTheme.typography.bodySmall,
                    color = Color.Gray,
                )
                OutlinedTextField(success, { success = it }, Modifier.fillMaxWidth(), label = { Text("성공") }, placeholder = { Text(AppSettings.DEFAULT_SUCCESS) }, singleLine = true)
                OutlinedTextField(fail, { fail = it }, Modifier.fillMaxWidth(), label = { Text("실패") }, placeholder = { Text(AppSettings.DEFAULT_FAIL) }, singleLine = true)
                OutlinedTextField(stopped, { stopped = it }, Modifier.fillMaxWidth(), label = { Text("중단") }, placeholder = { Text(AppSettings.DEFAULT_STOPPED) }, singleLine = true)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("실행 중 화면 팝업")
                        Text("오른쪽 아래에 경과 시간 · ❚❚ 일시정지 · ✕ 중지", style = MaterialTheme.typography.bodySmall, color = Color.Gray)
                    }
                    Switch(checked = overlay, onCheckedChange = { overlay = it })
                }
                Button(
                    onClick = {
                        AppSettings.save(this@MainActivity, AppSettings.Values(success, fail, stopped, overlay))
                        SrLog.i(TAG, "설정 저장: success='$success', fail='$fail', stopped='$stopped', overlay=$overlay")
                        toast("저장했습니다")
                        refresh()
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) { Text("저장") }
            }
        }
    }

    @Composable
    private fun StatusRow(ok: Boolean, label: String, action: Pair<String, () -> Unit>?) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(if (ok) "🟢" else "🔴")
            Text(label, Modifier.weight(1f).padding(start = 8.dp))
            action?.let { (text, onClick) -> Button(onClick = onClick) { Text(text) } }
        }
    }
}
