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
import androidx.compose.foundation.clickable
import androidx.compose.material3.TextButton
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.KeyboardType
import io.nyangmeong.smartroutine.recipe.AiMode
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import androidx.core.content.ContextCompat
import io.nyangmeong.smartroutine.SrLog
import io.nyangmeong.smartroutine.ai.AiSettings
import io.nyangmeong.smartroutine.ai.Choice
import io.nyangmeong.smartroutine.ai.CloudDecider
import io.nyangmeong.smartroutine.ai.GemmaLocal
import io.nyangmeong.smartroutine.ai.ModelDownloader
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
        val hidden: List<String> = emptyList(),
        val last: RunStorage.LastResult? = null,
        val dataDir: String = "",
        val settings: AppSettings.Values? = null,
        val ai: AiSettings.Values? = null,
        val localModelReady: Boolean = false,
    )

    private var state by mutableStateOf(UiState())

    private var devToolsOpen by mutableStateOf(false)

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
            hidden = loaded.hidden,
            last = RunStorage.loadLast(this),
            dataDir = getExternalFilesDir(null)?.absolutePath ?: "(외부 저장소 없음)",
            settings = AppSettings.load(this),
            ai = AiSettings.load(this),
            localModelReady = GemmaLocal.isReady(this),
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

    private fun downloadModel() {
        if (!ModelDownloader.start(applicationContext)) toast("이미 받는 중입니다")
        else toast("모델 받기 시작 (2.5GB). 앱을 나가도 계속 받고, 끝나면 알림으로 알려줍니다")
    }

    private fun deleteModel() {
        lifecycleScope.launch {
            GemmaLocal.close()
            val f = GemmaLocal.modelFile(this@MainActivity)
            SrLog.i(TAG, "로컬 모델 삭제: $f → ${f?.delete()}")
            refresh()
        }
    }

    /** 저장된 설정으로 로컬 Gemma·클라우드를 한 번씩 불러 본다 */
    private fun testAi() {
        toast("AI 테스트 중… (로컬은 처음 불러올 때 10초 넘게 걸릴 수 있음)")
        lifecycleScope.launch {
            val lines = mutableListOf<String>()
            val choices = listOf(Choice("e1", "Button '출석체크하기'"), Choice("e2", "Button '쿠폰함'"), Choice("e3", "TextView '공지사항'"))
            if (GemmaLocal.isReady(this@MainActivity)) {
                val t = System.currentTimeMillis()
                val prompt = "화면 요소:\n" + choices.joinToString("\n") { "${it.key}: ${it.description}" } +
                    "\n\n출석 체크를 하려면 누를 요소 번호 하나만 답하라. 없으면 none."
                lines += runCatching {
                    try {
                        GemmaLocal.generate(this@MainActivity, prompt, null, 6, { SrLog.i(TAG, it) }, "e[0-9]+|none")
                    } finally {
                        GemmaLocal.close()
                    }
                }.fold(
                    { "로컬 Gemma: ${if (it == "e1") "정상" else "이상한 답 $it"} (${System.currentTimeMillis() - t}ms, ${GemmaLocal.backendName})" },
                    { "로컬 오류: ${it.message}" },
                )
            } else lines += "로컬: 모델 없음"
            val ai = AiSettings.load(this@MainActivity)
            if (ai.apiKey.isNotBlank()) {
                val t = System.currentTimeMillis()
                lines += runCatching {
                    CloudDecider.decide(ai, "화면 요소: e1 출석체크하기 버튼, e2 쿠폰함 버튼, e3 공지사항", null, listOf(CloudDecider.Question("tap", "출석 체크하려면 무엇을 누르나?", choices)))
                }.fold(
                    { "클라우드: ${if (it.getValue("tap").selected == "e1") "정상" else "이상한 답"} (${System.currentTimeMillis() - t}ms)" },
                    { "클라우드 오류: ${it.message}" },
                )
            } else lines += "클라우드: 키 없음"
            SrLog.i(TAG, "AI 연결 테스트: $lines")
            Toast.makeText(this@MainActivity, lines.joinToString("\n"), Toast.LENGTH_LONG).show()
        }
    }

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
                    else Hint("이름을 누르면 편집 (이름·단계·알림·AI 방식·삭제)")
                    s.recipes.forEach { r ->
                        Row(
                            Modifier.clickable { startActivity(RecipeActivity.intent(this@MainActivity, r.id)) },
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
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
                    if (s.hidden.isNotEmpty()) TextButton(onClick = { RecipeRepository.unhideAll(this@MainActivity); refresh() }) {
                        Text("숨긴 내장 레시피 ${s.hidden.size}개 다시 보이기")
                    }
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

            s.ai?.let { AiCard(it, s.localModelReady) }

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
                }
            }

            // 레시피를 손으로 쓰거나 문제를 조사할 때만 필요한 도구. 평소엔 접어 둔다
            TextButton(onClick = { devToolsOpen = !devToolsOpen }) { Text(if (devToolsOpen) "▾ 개발자 도구" else "▸ 개발자 도구") }
            if (devToolsOpen) Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { dump() }, modifier = Modifier.fillMaxWidth()) { Text("5초 뒤 화면 덤프") }
                    Hint("5초 안에 다른 앱 화면으로 가면 그 화면의 요소 목록을 runs/에 저장합니다. JSON 레시피를 손으로 쓸 때 글자·id를 확인하는 용도.")
                    OutlinedButton(onClick = { refresh(); toast("다시 읽었습니다") }, modifier = Modifier.fillMaxWidth()) { Text("레시피 폴더 다시 읽기") }
                    Hint("PC에서 recipes/에 JSON을 넣은 뒤 앱을 다시 열지 않고 목록에 반영할 때.")
                    Hint("데이터 폴더: ${s.dataDir}")
                    Hint("recipes/ 에 JSON을 넣으면 같은 id의 내장 레시피를 덮어씁니다.")
                }
            }
        }
    }

    /** AI 복구: 로컬 모델 받기, 클라우드 키, 자동 개선 */
    @Composable
    private fun AiCard(initial: AiSettings.Values, localReady: Boolean) {
        var enabled by remember(initial) { mutableStateOf(initial.enabled) }
        var key by remember(initial) { mutableStateOf(initial.apiKey) }
        var model by remember(initial) { mutableStateOf(initial.cloudModel) }
        var improve by remember(initial) { mutableStateOf(initial.autoImprove) }
        var shot by remember(initial) { mutableStateOf(initial.sendScreenshot) }
        var mode by remember(initial) { mutableStateOf(initial.mode) }
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("AI 복구", style = MaterialTheme.typography.titleMedium)
                Text(
                    "레시피의 버튼을 못 찾으면 AI가 화면을 보고 대신 찾습니다. 성공한 실행에서 찾은 것은 레시피에 저장합니다 (고치기 전 파일은 recipes/backup/).",
                    style = MaterialTheme.typography.bodySmall,
                    color = Color.Gray,
                )
                SwitchRow("AI 복구 사용", null, enabled) { enabled = it }
                Text("기본 방식", style = MaterialTheme.typography.titleSmall)
                ChoiceRow(listOf(AiMode.AUTO, AiMode.LOCAL, AiMode.CLOUD).map { it to it.label }, mode) { mode = it }
                Hint("자동: 글자 있는 화면은 로컬 먼저(안 되면 클라우드), 게임처럼 글자 없는 화면은 클라우드 먼저. 레시피마다 바꿀 수 있습니다(레시피 편집).")

                Text("로컬 (이 폰에서, 무료·오프라인)", style = MaterialTheme.typography.titleSmall)
                Text(
                    "Gemma 4 E2B가 화면 요소 목록을 읽고 바뀐 버튼이나 가로막는 팝업을 찾습니다. 한 번 판단에 1~2초, 처음 불러올 때 10초 정도. 2.5GB라 Wi-Fi에서 받으세요.",
                    style = MaterialTheme.typography.bodySmall,
                    color = Color.Gray,
                )
                val p = ModelDownloader.progress.collectAsState().value
                LaunchedEffect(p) { if (p == null) refresh() } // 다 받으면 "준비됨"으로
                when {
                    p != null -> Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("받는 중… $p%", Modifier.weight(1f))
                        OutlinedButton(onClick = { ModelDownloader.cancel() }) { Text("멈추기") }
                    }
                    localReady -> Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("🟢 준비됨", Modifier.weight(1f))
                        OutlinedButton(onClick = { deleteModel() }) { Text("지우기") }
                    }
                    else -> Button(onClick = { downloadModel() }, modifier = Modifier.fillMaxWidth()) { Text("모델 받기 (2.5GB)") }
                }

                Text("클라우드 (Gemini Decision)", style = MaterialTheme.typography.titleSmall)
                Text(
                    "로컬이 못 찾으면 클라우드에 묻습니다. 글자 없는 화면(게임)은 스크린샷을 보고 판단하며, 빠르고 정확해야 하므로 클라우드를 먼저 씁니다. 게임에 쓸 거면 키를 넣는 것을 권장합니다. Google AI Studio(aistudio.google.com)에서 무료 키를 받아 넣으세요. 키는 이 폰에만 저장되고 백업되지 않습니다.",
                    style = MaterialTheme.typography.bodySmall,
                    color = Color.Gray,
                )
                OutlinedTextField(
                    key, { key = it }, Modifier.fillMaxWidth(),
                    label = { Text("API 키") }, singleLine = true, visualTransformation = PasswordVisualTransformation(),
                )
                OutlinedTextField(model, { model = it }, Modifier.fillMaxWidth(), label = { Text("모델") }, placeholder = { Text(AiSettings.DEFAULT_CLOUD_MODEL) }, singleLine = true)
                SwitchRow("스크린샷도 보내기", "글자 없는 화면은 꺼져 있어도 보냅니다", shot) { shot = it }
                SwitchRow("성공하면 레시피 자동 개선", null, improve) { improve = it }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = {
                        AiSettings.save(this@MainActivity, AiSettings.Values(enabled, key, model.ifBlank { AiSettings.DEFAULT_CLOUD_MODEL }, improve, shot, mode))
                        SrLog.i(TAG, "AI 설정 저장: enabled=$enabled, mode=${mode.key}, key=${if (key.isBlank()) "없음" else "있음"}, model=$model, improve=$improve, shot=$shot")
                        toast("저장했습니다")
                        refresh()
                    }, modifier = Modifier.weight(1f)) { Text("저장") }
                    OutlinedButton(onClick = { testAi() }, modifier = Modifier.weight(1f)) { Text("연결 테스트") }
                }
            }
        }
    }

    /** 결과 알림 문구(모드 및 루틴 알림 트리거 키워드용)와 실행 중 팝업 설정 */
    @Composable
    private fun SettingsCard(initial: AppSettings.Values) {
        var success by remember(initial) { mutableStateOf(initial.successText) }
        var fail by remember(initial) { mutableStateOf(initial.failText) }
        var stopped by remember(initial) { mutableStateOf(initial.stoppedText) }
        var overlay by remember(initial) { mutableStateOf(initial.showOverlay) }
        var maxRun by remember(initial) { mutableStateOf(initial.maxRunSec.toString()) }
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("기본 설정 (알림 · 팝업 · 제한 시간)", style = MaterialTheme.typography.titleMedium)
                Hint("모든 레시피의 기본값입니다. 레시피 편집에서 레시피마다 바꿀 수 있습니다.")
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
                OutlinedTextField(
                    maxRun, { maxRun = it.filter(Char::isDigit) }, Modifier.fillMaxWidth(),
                    label = { Text("전체 제한 시간 (초)") }, singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                )
                Hint("레시피가 이 시간(일시정지 제외)을 넘기면 화면에 갇힌 것으로 보고 실패 처리합니다. 일시정지는 10분이 넘으면 중단합니다.")
                Button(
                    onClick = {
                        val sec = maxRun.toIntOrNull()
                        if (sec == null || sec < 10) {
                            toast("제한 시간은 10초 이상으로 넣어 주세요")
                            return@Button
                        }
                        AppSettings.save(this@MainActivity, AppSettings.Values(success, fail, stopped, overlay, sec))
                        SrLog.i(TAG, "설정 저장: success='$success', fail='$fail', stopped='$stopped', overlay=$overlay, maxRunSec=$sec")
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
