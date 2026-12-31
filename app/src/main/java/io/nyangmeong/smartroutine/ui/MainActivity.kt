package io.nyangmeong.smartroutine.ui

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Close
import androidx.compose.foundation.layout.Box
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.FilledTonalIconButton
import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.TextButton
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
import io.nyangmeong.smartroutine.SrLog
import io.nyangmeong.smartroutine.ai.AiSettings
import io.nyangmeong.smartroutine.ai.BlockedWords
import io.nyangmeong.smartroutine.ai.Choice
import io.nyangmeong.smartroutine.ai.CloudDecider
import io.nyangmeong.smartroutine.ai.GemmaLocal
import io.nyangmeong.smartroutine.ai.ModelDownloader
import io.nyangmeong.smartroutine.entry.ShortcutPublisher
import io.nyangmeong.smartroutine.recipe.Machine
import io.nyangmeong.smartroutine.recipe.MachineEdit
import io.nyangmeong.smartroutine.recipe.MachineJson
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
        val recipes: List<Machine> = emptyList(),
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

    /** 아래 탭: 0 레시피, 1 녹화, 2 설정 */
    private var tab by mutableIntStateOf(0)

    /** 레시피 고르기 모드: null이면 평소, 아니면 고른 id들 */
    private var selection by mutableStateOf<Set<String>?>(null)
    private var confirmBulkDelete by mutableStateOf(false)
    /** 레시피 검색어 (null = 검색 닫힘) */
    private var query by mutableStateOf<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Notifier.ensureChannels(this)
        RecipeRepository.removeOldGraphFiles(this)
        setContent {
            AppTheme {
                Screen(state)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    private fun refresh() {
        RecipeRepository.pruneBackups(this)
        // 휴지통에서 30일 지나 사라졌거나 앱 밖에서 지운 레시피의 흔적을 화면 모델에서 뺀다
        runCatching { RecipeRepository.pruneScreens(this) }.onFailure {
            SrLog.e(TAG, "화면 모델 정리 실패", it)
            toast("화면 모델 정리 실패: ${it.message}")
        }
        val loaded = RecipeRepository.loadAll(this)
        ShortcutPublisher.publish(this, loaded.recipes)
        state = UiState(
            a11yConnected = RoutineAccessibilityService.instance != null,
            a11yCanRead = RoutineAccessibilityService.instance?.canReadScreen == true,
            a11yCaps = RoutineAccessibilityService.instance?.capabilities ?: 0,
            a11yInSettings = RoutineAccessibilityService.isEnabledInSettings(this),
            notifGranted = Notifier.allowed(this),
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

    private fun runRecipe(r: Machine) {
        val service = RoutineAccessibilityService.instance
        when {
            service == null -> toast("먼저 접근성 서비스를 켜 주세요.")
            !RecipeRunner.start(service, r, source = "main") -> toast("이미 다른 레시피가 실행 중입니다.")
            else -> toast("${r.name} 실행")
        }
    }

    private fun deleteRecipes(ids: Set<String>) {
        if (RecipeRunner.isRunning) {
            toast("레시피가 실행 중입니다. 끝난 뒤 지워 주세요.")
            return
        }
        val failed = mutableListOf<String>()
        for (id in ids) {
            try {
                RecipeRepository.delete(this, id)
            } catch (e: Exception) {
                SrLog.e(TAG, "일괄 삭제 실패: $id", e)
                failed += "$id (${e.message})"
            }
        }
        SrLog.i(TAG, "일괄 삭제: ${ids.size - failed.size}/${ids.size}개, 실패 $failed")
        selection = null
        refresh()
        if (failed.isEmpty()) toast("${ids.size}개 삭제했습니다 (휴지통에서 ${RecipeRepository.BACKUP_KEEP_DAYS}일 안에 되살릴 수 있음)")
        else Toast.makeText(this, "삭제 실패 ${failed.size}개:\n${failed.joinToString("\n")}", Toast.LENGTH_LONG).show()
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
        BackHandler(enabled = selection != null) { selection = null }
        BackHandler(enabled = selection == null && query != null) { query = null }
        val notifLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            SrLog.i(TAG, "알림 권한 결과: $granted")
            if (!granted) toast("알림이 꺼져 있으면 실행 결과를 알려줄 수 없습니다.")
            refresh()
        }
        if (confirmBulkDelete) {
            val ids = selection.orEmpty()
            val names = s.recipes.filter { it.id in ids }.map { it.name }
            AlertDialog(
                onDismissRequest = { confirmBulkDelete = false },
                title = { Text("레시피 ${ids.size}개 삭제") },
                text = {
                    Text(
                        names.joinToString("\n") { "· $it" } +
                            "\n\n휴지통에 ${RecipeRepository.BACKUP_KEEP_DAYS}일 보관되어 되살릴 수 있습니다.",
                    )
                },
                confirmButton = {
                    TextButton(onClick = { confirmBulkDelete = false; deleteRecipes(ids) }) {
                        Text("삭제", color = MaterialTheme.colorScheme.error)
                    }
                },
                dismissButton = { TextButton(onClick = { confirmBulkDelete = false }) { Text("취소") } },
            )
        }
        val ready = s.a11yConnected && s.a11yCanRead && s.notifGranted
        Scaffold(
            bottomBar = {
                val sel = selection
                // 선택 중엔 아래 탭 대신 삭제 막대 (손가락 닿는 곳, 목록을 내리지 않아도 됨)
                if (tab == 0 && sel != null) NavigationBar {
                    NavigationBarItem(
                        selected = false,
                        enabled = sel.isNotEmpty(),
                        onClick = { confirmBulkDelete = true },
                        icon = { Icon(Icons.Filled.Delete, contentDescription = null) },
                        label = { Text("삭제") },
                        colors = NavigationBarItemDefaults.colors(
                            unselectedIconColor = MaterialTheme.colorScheme.error,
                            unselectedTextColor = MaterialTheme.colorScheme.error,
                        ),
                    )
                } else NavigationBar {
                    listOf(Icons.AutoMirrored.Filled.List to "레시피", Icons.Filled.Record to "녹화", Icons.Filled.Settings to "설정").forEachIndexed { i, (icon, label) ->
                        NavigationBarItem(
                            selected = tab == i,
                            onClick = { tab = i; if (i != 0) selection = null },
                            icon = {
                                BadgedBox(badge = { if (i == 2 && !ready) Badge() }) { Icon(icon, contentDescription = null) }
                            },
                            label = { Text(label) },
                        )
                    }
                }
            },
        ) { pad ->
            Column(
                Modifier
                    .padding(pad)
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                when (tab) {
                    0 -> RecipesTab(s, ready)
                    1 -> RecordTab()
                    else -> SettingsTab(s) {
                        // 권한 요청은 Android 13부터. 그 전이나 이미 거부한 뒤에는 앱 알림 설정 화면으로
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                        else startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, packageName))
                    }
                }
            }
        }
    }

    @Composable
    private fun RecipesTab(s: UiState, ready: Boolean) {
        val sel = selection
        if (!ready) Card(
            Modifier.fillMaxWidth().clickable { tab = 2 },
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer),
        ) {
            Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Filled.Warning, contentDescription = null, tint = MaterialTheme.colorScheme.error)
                Text(
                    if (!s.a11yConnected || !s.a11yCanRead) "접근성 서비스가 꺼져 있어 실행할 수 없습니다. 눌러서 설정 탭으로" else "알림이 꺼져 있어 결과를 알려줄 수 없습니다. 눌러서 설정 탭으로",
                    Modifier.padding(start = 12.dp),
                    color = MaterialTheme.colorScheme.onErrorContainer,
                )
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                if (sel == null) "레시피" else "${sel.size}개 선택",
                style = MaterialTheme.typography.titleLarge,
                modifier = Modifier.weight(1f),
            )
            if (sel == null) {
                IconButton(onClick = {
                    query = if (query == null) "" else null
                    SrLog.i(TAG, "레시피 검색 ${if (query != null) "열기" else "닫기"}")
                }) {
                    Icon(if (query == null) Icons.Filled.Search else Icons.Filled.Close, contentDescription = if (query == null) "검색" else "검색 닫기")
                }
                Box {
                    var menu by remember { mutableStateOf(false) }
                    IconButton(onClick = { menu = true }) { Icon(Icons.Filled.MoreVert, contentDescription = "옵션") }
                    AppMenu(expanded = menu, onDismiss = { menu = false }) {
                        AppMenuItem("선택", enabled = s.recipes.isNotEmpty(), onClick = { menu = false; selection = emptySet() })
                        AppMenuItem("휴지통", onClick = { menu = false; startActivity(TrashActivity.intent(this@MainActivity)) })
                        AppMenuItem("로그", onClick = { menu = false; startActivity(LogActivity.intent(this@MainActivity)) })
                    }
                }
            } else {
                TextButton(onClick = {
                    selection = if (sel.size == s.recipes.size) emptySet() else s.recipes.map { it.id }.toSet()
                }) { Text(if (sel.size == s.recipes.size) "모두 해제" else "모두") }
                TextButton(onClick = { selection = null }) { Text("취소") }
            }
        }
        val q = query?.trim().orEmpty()
        if (query != null) {
            val focus = remember { FocusRequester() }
            OutlinedTextField(
                value = query.orEmpty(),
                onValueChange = { query = it },
                modifier = Modifier.fillMaxWidth().focusRequester(focus),
                placeholder = { Text("이름으로 찾기") },
                leadingIcon = { Icon(Icons.Filled.Search, contentDescription = null) },
                singleLine = true,
            )
            LaunchedEffect(Unit) { focus.requestFocus() }
        }
        val shown = if (q.isEmpty()) s.recipes else s.recipes.filter { it.name.contains(q, ignoreCase = true) || it.id.contains(q, ignoreCase = true) }
        if (s.recipes.isEmpty()) Text("레시피가 없습니다. 녹화 탭에서 만들어 보세요.")
        else if (shown.isEmpty()) Hint("'$q'와(과) 맞는 레시피가 없습니다.")
        else if (sel == null && q.isEmpty()) Hint("누르면 편집 · 꾹 눌러 끌면 순서 바꾸기")

        // 끄는 동안의 순서 (손을 떼면 저장)
        val order = remember(shown) { mutableStateListOf<Machine>().apply { addAll(shown) } }
        ReorderColumn(
            items = order,
            key = { it.id },
            onMove = { from, to -> order.add(to, order.removeAt(from)) },
            onDragEnd = {
                if (order.map { it.id } != s.recipes.map { it.id }) {
                    RecipeRepository.setOrder(this@MainActivity, order.map { it.id })
                    refresh()
                }
            },
            enabled = sel == null && q.isEmpty(), // 검색 중엔 일부만 보이므로 순서 바꾸기 끔
            spacing = 8.dp,
        ) { r, _, dragging, wasDragged ->
            val picked = sel != null && r.id in sel
            Card(
                Modifier.fillMaxWidth(),
                colors = when {
                    dragging -> CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer)
                    picked -> CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer)
                    else -> CardDefaults.cardColors()
                },
            ) {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clickable {
                            if (wasDragged()) return@clickable
                            if (sel != null) selection = if (picked) sel - r.id else sel + r.id
                            else startActivity(MachineActivity.intent(this@MainActivity, r.id))
                        }
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (sel != null) Checkbox(checked = picked, onCheckedChange = { selection = if (it) sel + r.id else sel - r.id })
                    Column(Modifier.weight(1f)) {
                        Text(r.name, style = MaterialTheme.typography.titleMedium)
                        Text("전이 ${r.transitions.size}개 · ${r.id}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    if (sel == null) FilledTonalIconButton(onClick = { runRecipe(r) }) {
                        Icon(Icons.Filled.PlayArrow, contentDescription = "실행")
                    }
                }
            }
        }
        s.errors.forEach { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }

        s.last?.let { last ->
            Text("마지막 실행", style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(top = 8.dp))
            val at = SimpleDateFormat("MM-dd HH:mm", Locale.KOREA).format(Date(last.at))
            val name = s.recipes.firstOrNull { it.id == last.recipeId }?.name ?: last.recipeId
            // 누르면 실행 기록(로그) 화면
            Card(Modifier.fillMaxWidth().clickable { startActivity(LogActivity.intent(this@MainActivity)) }) {
                Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        if (last.success) Icons.Filled.CheckCircle else Icons.Filled.Warning,
                        contentDescription = if (last.success) "성공" else "실패",
                        tint = if (last.success) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
                        modifier = Modifier.size(20.dp),
                    )
                    Column(Modifier.weight(1f).padding(start = 12.dp)) {
                        Text(name, style = MaterialTheme.typography.titleSmall)
                        Text("$at · ${last.message}", style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2)
                    }
                }
            }
        }
    }

    @Composable
    private fun RecordTab() {
        Text("녹화로 레시피 만들기", style = MaterialTheme.typography.titleLarge)
        IconTextButton(Icons.Filled.Record, "녹화 시작", onClick = { startRecording() }, modifier = Modifier.fillMaxWidth())
        Hint(
            "누르면 홈으로 갑니다. 앱을 열고 평소처럼 누른 뒤, 화면 오른쪽 아래 팝업의 ✓로 저장합니다(✕ 취소). " +
                "클릭 신호가 없는 누르기(메뉴 항목 등)는 터치 직접 감지가 켜져 있으면 손가락이 닿은 자리로 알아내고, 꺼져 있으면 화면 카드로 묻습니다.",
        )
        Hint("녹화 때만 우연히 나온 화면(안내 등)의 단계는 다음 실행에서 그 화면이 안 나오면 건너뜁니다.")
        Hint("이름 없는 카드(재생목록 등)는 편집 화면에서 앱 실행 단계에 링크를 넣는 편이 확실합니다.")
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
            var touch by remember { mutableStateOf(AppSettings.recordTouch(this@MainActivity)) }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("터치 직접 감지 (시험)")
                    Text(
                        "녹화하는 동안 손가락이 닿은 자리를 직접 봅니다. 클릭 신호를 안 보내는 누르기를 카드 없이 알아내고, 이름 없는 아이콘은 그림으로 기록합니다. " +
                            "Shizuku가 켜져 있으면 화면 동영상과 손가락 경로도 씁니다. 녹화 중 터치가 이상하면 끄세요",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(checked = touch, onCheckedChange = {
                    touch = it
                    AppSettings.setRecordTouch(this@MainActivity, it)
                    SrLog.i(TAG, "터치 직접 감지 설정: $it")
                })
            }
        }
        HorizontalDivider()
        Text("녹화 없이 만들기", style = MaterialTheme.typography.titleLarge)
        var pick by remember { mutableStateOf(false) }
        OutlinedButton(onClick = { pick = true }, modifier = Modifier.fillMaxWidth()) { Text("앱 고르고 직접 만들기") }
        Hint(
            "앱 실행 → 누르기 하나 → 완료로 된 뼈대를 만들고 편집 화면을 엽니다. 단계를 눌러 '앞에 단계 넣기'로 동작을 더합니다. " +
                "단계 뒤의 화면은 처음엔 모르는 화면이고, 성공한 실행에서 그 화면을 배웁니다.",
        )
        if (pick) NewRecipeDialog(onDismiss = { pick = false }) { pkg, appName, label ->
            pick = false
            createRecipe(pkg, appName, label)
        }
    }

    /** 실행할 수 있는 앱 (이 앱 빼고, 이름순) */
    private fun launchableApps(): List<Pair<String, String>> {
        val pm = packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        return pm.queryIntentActivities(intent, 0)
            .map { it.activityInfo.packageName to it.loadLabel(pm).toString() }
            .filter { it.first != packageName }
            .distinctBy { it.first }
            .sortedBy { it.second }
    }

    @Composable
    private fun NewRecipeDialog(onDismiss: () -> Unit, onCreate: (pkg: String, appName: String, label: String) -> Unit) {
        val apps = remember { launchableApps() }
        var query by remember { mutableStateOf("") }
        var chosen by remember { mutableStateOf<Pair<String, String>?>(null) }
        var label by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = onDismiss,
            title = { Text(chosen?.let { "${it.second}: 처음 누를 것" } ?: "앱 고르기") },
            text = {
                val c = chosen
                if (c == null) {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        OutlinedTextField(query, { query = it }, Modifier.fillMaxWidth(), label = { Text("검색") }, singleLine = true)
                        val shown = apps.filter { query.isBlank() || it.second.contains(query.trim(), ignoreCase = true) || it.first.contains(query.trim(), ignoreCase = true) }
                        LazyColumn(Modifier.heightIn(max = 360.dp)) {
                            items(shown, key = { it.first }) { app ->
                                Text(app.second, Modifier.fillMaxWidth().clickable { chosen = app }.padding(vertical = 10.dp))
                            }
                        }
                    }
                } else {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        OutlinedTextField(label, { label = it }, Modifier.fillMaxWidth(), label = { Text("누를 글자 (버튼·탭 이름)") }, singleLine = true)
                        Hint("앱을 켠 뒤 처음 누를 글자입니다. 나중에 편집 화면에서 고치고 단계를 더할 수 있습니다.")
                    }
                }
            },
            confirmButton = {
                val c = chosen
                if (c != null) TextButton(enabled = label.isNotBlank(), onClick = { onCreate(c.first, c.second, label.trim()) }) { Text("만들기") }
            },
            dismissButton = { TextButton(onClick = { if (chosen != null) chosen = null else onDismiss() }) { Text(if (chosen != null) "뒤로" else "취소") } },
        )
    }

    private fun createRecipe(pkg: String, appName: String, label: String) {
        val id = "new_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val name = "새 레시피 ${SimpleDateFormat("MM-dd HH:mm", Locale.KOREA).format(Date())} ($appName)"
        runCatching {
            val m = MachineEdit.skeleton(id, name, pkg, appName, label)
            RecipeRepository.save(this, id, MachineJson.write(m), backup = false)
        }.fold(
            onSuccess = {
                SrLog.i(TAG, "녹화 없이 만듦: $id ($pkg, '$label')")
                startActivity(MachineActivity.intent(this, id))
            },
            onFailure = {
                SrLog.e(TAG, "새 레시피 만들기 실패", it)
                toast("새 레시피를 만들지 못했습니다: ${it.message}")
            },
        )
    }

    @Composable
    private fun SettingsTab(s: UiState, askNotif: () -> Unit) {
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
                    action = if (s.notifGranted) null else ("허용" to askNotif),
                )
            }
        }

        s.ai?.let { AiCard(it, s.localModelReady) }

        s.settings?.let { SettingsCard(it) }

        // 레시피를 손으로 쓰거나 문제를 조사할 때만 필요한 도구. 평소엔 접어 둔다
        TextButton(onClick = { devToolsOpen = !devToolsOpen }) {
            Icon(if (devToolsOpen) Icons.Filled.KeyboardArrowDown else Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = null)
            Text("개발자 도구")
        }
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

    /** AI 복구: 로컬 모델 받기, 클라우드 키, 자동 개선 */
    @Composable
    private fun AiCard(initial: AiSettings.Values, localReady: Boolean) {
        var enabled by remember(initial) { mutableStateOf(initial.enabled) }
        var key by remember(initial) { mutableStateOf(initial.apiKey) }
        var model by remember(initial) { mutableStateOf(initial.cloudModel) }
        var improve by remember(initial) { mutableStateOf(initial.autoImprove) }
        var shot by remember(initial) { mutableStateOf(initial.sendScreenshot) }
        var mode by remember(initial) { mutableStateOf(initial.mode) }
        var blocked by remember(initial) { mutableStateOf(BlockedWords.format(initial.blocked)) }
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("AI 복구", style = MaterialTheme.typography.titleMedium)
                Text(
                    "레시피의 버튼을 못 찾으면 AI가 화면을 보고 대신 찾습니다. 성공한 실행에서 찾은 것은 레시피에 저장합니다.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                SwitchRow("AI 복구 사용", null, enabled) { enabled = it }
                Text("기본 방식", style = MaterialTheme.typography.titleSmall)
                ChoiceRow(listOf(AiMode.AUTO, AiMode.LOCAL, AiMode.CLOUD).map { it to it.label }, mode) { mode = it }
                Hint("자동: 글자 있는 화면은 로컬 먼저(안 되면 클라우드), 게임처럼 글자 없는 화면은 클라우드 먼저. 레시피마다 바꿀 수 있습니다(레시피 편집).")

                Text("로컬 (이 폰에서, 무료·오프라인)", style = MaterialTheme.typography.titleSmall)
                Text(
                    "Gemma 4 E2B가 화면 요소 목록을 읽고 바뀐 버튼이나 가로막는 팝업을 찾습니다. 한 번 판단에 1~2초, 처음 불러올 때 10초 정도. 2.5GB라 Wi-Fi에서 받으세요.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                val p = ModelDownloader.progress.collectAsState().value
                LaunchedEffect(p) { if (p == null) refresh() } // 다 받으면 "준비됨"으로
                when {
                    p != null -> Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("받는 중… $p%", Modifier.weight(1f))
                        OutlinedButton(onClick = { ModelDownloader.cancel() }) { Text("멈추기") }
                    }
                    localReady -> Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Filled.CheckCircle, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                        Text("준비됨", Modifier.weight(1f).padding(start = 8.dp))
                        OutlinedButton(onClick = { deleteModel() }) { Text("지우기") }
                    }
                    else -> Button(onClick = { downloadModel() }, modifier = Modifier.fillMaxWidth()) { Text("모델 받기 (2.5GB)") }
                }

                Text("클라우드 (Gemini Decision)", style = MaterialTheme.typography.titleSmall)
                Text(
                    "로컬이 못 찾으면 클라우드에 묻습니다. 글자 없는 화면(게임)은 스크린샷을 보고 판단하며, 빠르고 정확해야 하므로 클라우드를 먼저 씁니다. 게임에 쓸 거면 키를 넣는 것을 권장합니다. Google AI Studio(aistudio.google.com)에서 무료 키를 받아 넣으세요. 키는 이 폰에만 저장되고 백업되지 않습니다.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedTextField(
                    key, { key = it }, Modifier.fillMaxWidth(),
                    label = { Text("API 키") }, singleLine = true, visualTransformation = PasswordVisualTransformation(),
                )
                OutlinedTextField(model, { model = it }, Modifier.fillMaxWidth(), label = { Text("모델") }, placeholder = { Text(AiSettings.DEFAULT_CLOUD_MODEL) }, singleLine = true)
                SwitchRow("스크린샷도 보내기", "글자 없는 화면은 꺼져 있어도 보냅니다", shot) { shot = it }
                SwitchRow("성공하면 레시피 자동 개선", null, improve) { improve = it }

                Text("AI가 누르지 않는 버튼", style = MaterialTheme.typography.titleSmall)
                Hint("AI가 고르는 후보에서 뺍니다. 한 줄에 하나, 버튼 글자에 들어 있으면 뺍니다. 끝에 \$를 붙이면 그 글자로 끝나는 버튼만 뺍니다(설치\$: '앱 이름 설치'는 빼고 '설치된 앱' 메뉴는 둠). 레시피에 적힌 동작은 상관없습니다.")
                OutlinedTextField(blocked, { blocked = it }, Modifier.fillMaxWidth(), label = { Text("한 줄에 하나") }, minLines = 4, maxLines = 10)
                TextButton(onClick = { blocked = BlockedWords.format(BlockedWords.DEFAULT) }) { Text("기본값으로") }

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = {
                        val words = BlockedWords.parse(blocked)
                        AiSettings.save(this@MainActivity, AiSettings.Values(enabled, key, model.ifBlank { AiSettings.DEFAULT_CLOUD_MODEL }, improve, shot, mode, words))
                        SrLog.i(TAG, "AI 설정 저장: enabled=$enabled, mode=${mode.key}, key=${if (key.isBlank()) "없음" else "있음"}, model=$model, improve=$improve, shot=$shot, 누르지 않는 버튼 ${words.size}개" + if (words == BlockedWords.DEFAULT) " (기본)" else "")
                        toast(if (words.isEmpty()) "저장했습니다. 누르지 않는 버튼이 없어 AI가 어떤 버튼이든 누를 수 있습니다" else "저장했습니다")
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
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("기본 설정 (알림 · 팝업)", style = MaterialTheme.typography.titleMedium)
                Hint("모든 레시피의 기본값입니다. 레시피 편집에서 레시피마다 바꿀 수 있습니다.")
                Text(
                    "알림 제목이 이 문구 그대로 나옵니다. 모드 및 루틴의 알림 트리거(앱: SmartRoutine, 키워드)로 다음 루틴을 이어서 실행할 수 있습니다.\n" +
                        "치환: {name} 레시피 이름, {id} 레시피 id, {sec} 걸린 초, {message} 결과 설명",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedTextField(success, { success = it }, Modifier.fillMaxWidth(), label = { Text("성공") }, placeholder = { Text(AppSettings.DEFAULT_SUCCESS) }, singleLine = true)
                OutlinedTextField(fail, { fail = it }, Modifier.fillMaxWidth(), label = { Text("실패") }, placeholder = { Text(AppSettings.DEFAULT_FAIL) }, singleLine = true)
                OutlinedTextField(stopped, { stopped = it }, Modifier.fillMaxWidth(), label = { Text("중단") }, placeholder = { Text(AppSettings.DEFAULT_STOPPED) }, singleLine = true)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("실행 중 화면 팝업")
                        Text("오른쪽 아래에 경과 시간 · ❚❚ 일시정지 · ✕ 중단. 끄면 대신 실행 중 알림([중단])이 뜹니다", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Switch(checked = overlay, onCheckedChange = { overlay = it })
                }
                Hint("일시정지는 10분이 넘으면 중단합니다.")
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
            Icon(
                if (ok) Icons.Filled.CheckCircle else Icons.Filled.Warning,
                contentDescription = if (ok) "정상" else "문제",
                tint = if (ok) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
            )
            Text(label, Modifier.weight(1f).padding(start = 8.dp))
            action?.let { (text, onClick) -> Button(onClick = onClick) { Text(text) } }
        }
    }
}
