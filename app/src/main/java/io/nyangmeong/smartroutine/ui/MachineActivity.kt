package io.nyangmeong.smartroutine.ui

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.nyangmeong.smartroutine.SrLog
import io.nyangmeong.smartroutine.recipe.Action
import io.nyangmeong.smartroutine.recipe.Effect
import io.nyangmeong.smartroutine.recipe.MState
import io.nyangmeong.smartroutine.recipe.Machine
import io.nyangmeong.smartroutine.recipe.MachineEdit
import io.nyangmeong.smartroutine.recipe.MachineJson
import io.nyangmeong.smartroutine.recipe.RecipeRepository
import io.nyangmeong.smartroutine.recipe.ScreenModel
import io.nyangmeong.smartroutine.recipe.ScreenStore
import io.nyangmeong.smartroutine.recipe.Selector
import io.nyangmeong.smartroutine.recipe.Sig
import io.nyangmeong.smartroutine.recipe.Transition
import io.nyangmeong.smartroutine.runner.RecipeRunner
import io.nyangmeong.smartroutine.service.RoutineAccessibilityService
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 레시피(상태 머신) 편집.
 * - 경로: 지금 고를 길을 한 줄씩, 그 앞 상태의 갈래와 함께. 효과 칩을 누르면 바뀜, 줄을 누르면 전이 고치기. 안 쓰는 갈래 [정리]
 * - 그림: 상자(상태)·화살표 이름(전이)을 누르면 고치기
 * - 상태: 상태 나무. 누르면 조건·화면 특징(필수·보조·후보), [조건으로], [특징 다시 배우기], 이름 바꾸기
 * - JSON: 고쳐서 [적용]
 * 고칠 때마다 바로 저장한다. 이 화면을 연 뒤 처음 저장할 때만 백업(⋮ 편집 전으로 되돌리기·이전 버전)
 */
class MachineActivity : ComponentActivity() {
    companion object {
        private const val TAG = "MachineEdit"
        private const val EXTRA_ID = "id"
        fun intent(context: Context, id: String) = Intent(context, MachineActivity::class.java).putExtra(EXTRA_ID, id)
    }

    private var id = ""
    private var m by mutableStateOf<Machine?>(null)
    private var original = ""
    private var backedUp = false
    private var savedOnce by mutableStateOf(false)
    private var fileInfo = ""
    /** 사용자 사본이 내장 레시피를 덮고 있음 (⋮ 내장본으로 되돌리기) */
    private var overridesBuiltIn by mutableStateOf(false)
    private var saveError by mutableStateOf<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        id = intent.getStringExtra(EXTRA_ID).orEmpty()
        if (!load()) {
            toast("레시피 '$id'를 읽지 못했습니다")
            finish()
            return
        }
        original = MachineJson.write(m!!)
        setContent { AppTheme { m?.let { Screen(it) } } }
    }

    /**
     * 돌아올 때마다 파일을 다시 읽는다. 이 화면을 연 채로 실행하면 실행이 사용 기록·특징·배운 길을 파일에 쓰는데,
     * 들고 있던 것으로 고치면 그것을 덮어쓰게 된다 (휴지통에서 이전 버전으로 바꿔치기한 경우도 같음)
     */
    override fun onResume() {
        super.onResume()
        if (m == null) return
        val before = m?.let { MachineJson.write(it) }
        if (!load()) {
            toast("레시피가 없어졌습니다")
            finish()
            return
        }
        if (before != MachineJson.write(m!!)) SrLog.i(TAG, "다시 읽음: $id (파일이 바뀜)")
    }

    private fun load(): Boolean {
        val src = RecipeRepository.source(this, id)
        val mm = src?.let { runCatching { RecipeRepository.parseWithScreens(this, it.json, id) }.onFailure { e -> SrLog.e(TAG, "읽기 실패: $id", e) }.getOrNull() }
            ?: return false
        m = mm
        overridesBuiltIn = src.userFile != null && RecipeRepository.isBuiltIn(this, id)
        fileInfo = src.userFile?.absolutePath?.let { "파일: $it" + if (RecipeRepository.isBuiltIn(this, id)) " (내장 레시피를 덮어씀)" else "" }
            ?: "앱 내장 레시피 (고치면 사용자 폴더에 복사본을 만들어 덮어씀)"
        SrLog.i(TAG, "열기: $id (상태 ${mm.allStates.size}, 전이 ${mm.transitions.size})")
        return true
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()

    /** 고친 것을 바로 저장. 실패하면 화면 위에 이유를 보이고 고친 것은 되돌린다 */
    private fun apply(next: Machine, what: String): Boolean {
        val prev = m
        return try {
            val text = MachineJson.write(next)
            MachineJson.parse(text, "저장할 레시피 $id")
            RecipeRepository.save(this, id, text, backup = !backedUp)
            backedUp = true
            savedOnce = true
            saveError = null
            // 저장하며 화면 모델의 이름에 맞춰질 수 있으므로 파일에서 다시 읽는다
            if (!load()) m = next
            SrLog.i(TAG, "저장: $id — $what")
            true
        } catch (e: Exception) {
            SrLog.e(TAG, "저장 실패: $id — $what", e)
            saveError = e.message ?: e.javaClass.simpleName
            m = prev
            toast("저장 안 됨: $saveError")
            false
        }
    }

    private fun run() {
        val service = RoutineAccessibilityService.instance
        val recipe = RecipeRepository.find(this, id)
        when {
            service == null -> toast("먼저 접근성 서비스를 켜 주세요.")
            recipe == null -> toast("레시피를 읽지 못했습니다 (형식 오류는 메인 화면에 표시)")
            !RecipeRunner.start(service, recipe, source = "machine_screen") -> toast("이미 다른 레시피가 실행 중이거나 녹화 중입니다.")
            else -> toast("${recipe.name} 실행")
        }
    }

    private fun delete() {
        try {
            toast("삭제했습니다: ${RecipeRepository.delete(this, id)}")
            finish()
        } catch (e: Exception) {
            SrLog.e(TAG, "삭제 실패: $id", e)
            toast("삭제 실패: ${e.message}")
        }
    }

    private fun restoreBuiltIn() {
        try {
            val msg = RecipeRepository.restoreBuiltIn(this, id)
            if (!load()) throw IllegalStateException("내장본을 읽지 못함")
            original = MachineJson.write(m!!)
            backedUp = false
            savedOnce = false
            saveError = null
            toast("내장본으로 되돌렸습니다: $msg")
        } catch (e: Exception) {
            SrLog.e(TAG, "내장본으로 되돌리기 실패: $id", e)
            toast("내장본으로 되돌리기 실패: ${e.message}")
        }
    }

    private fun revert() {
        try {
            RecipeRepository.save(this, id, original, backup = false)
            m = MachineJson.parse(original, id)
            savedOnce = false
            saveError = null
            toast("편집 전으로 되돌렸습니다")
        } catch (e: Exception) {
            SrLog.e(TAG, "되돌리기 실패: $id", e)
            toast("되돌리기 실패: ${e.message}")
        }
    }

    /** 특징(sig)과 사용 기록을 뺀 JSON을 공유 시트로. 파일은 그대로 */
    private fun exportWithoutSig(mm: Machine) {
        val text = MachineJson.write(MachineEdit.withoutSig(mm))
        SrLog.i(TAG, "특징 빼고 내보내기: $id (${text.length}자)")
        startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("application/json").putExtra(Intent.EXTRA_TEXT, text).putExtra(Intent.EXTRA_SUBJECT, "$id.json"), "레시피 보내기"))
    }

    // ── 화면 ──

    private sealed interface Sheet {
        data class T(val id: String) : Sheet
        data class S(val path: String) : Sheet
        data object Settings : Sheet
    }

    @OptIn(ExperimentalMaterial3Api::class)
    @Composable
    private fun Screen(mm: Machine) {
        var tab by remember { mutableIntStateOf(0) }
        var menu by remember { mutableStateOf(false) }
        var confirmDelete by remember { mutableStateOf(false) }
        var confirmRevert by remember { mutableStateOf(false) }
        var confirmBuiltIn by remember { mutableStateOf(false) }
        var sheet by remember { mutableStateOf<Sheet?>(null) }
        Scaffold(
            topBar = {
                TopAppBar(
                    title = { Text(mm.name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    navigationIcon = { IconButton(onClick = { finish() }) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "뒤로") } },
                    actions = {
                        FilledIconButton(onClick = { run() }) { Icon(Icons.Filled.PlayArrow, contentDescription = "실행") }
                        IconButton(onClick = { sheet = Sheet.Settings }) { Icon(Icons.Filled.Settings, contentDescription = "레시피 설정") }
                        Box {
                            IconButton(onClick = { menu = true }) { Icon(Icons.Filled.MoreVert, contentDescription = "메뉴") }
                            AppMenu(expanded = menu, onDismiss = { menu = false }, offset = DpOffset((-12).dp, 4.dp)) {
                                AppMenuItem("이전 버전", onClick = { menu = false; startActivity(TrashActivity.intent(this@MachineActivity, id)) })
                                AppMenuItem("편집 전으로 되돌리기", enabled = savedOnce, onClick = { menu = false; confirmRevert = true })
                                if (overridesBuiltIn) AppMenuItem("내장본으로 되돌리기", onClick = { menu = false; confirmBuiltIn = true })
                                AppMenuItem("특징 빼고 내보내기", onClick = { menu = false; exportWithoutSig(mm) })
                                AppMenuItem("삭제", color = MaterialTheme.colorScheme.error, onClick = { menu = false; confirmDelete = true })
                            }
                        }
                    },
                )
            },
        ) { pad ->
            Column(Modifier.padding(pad).fillMaxSize()) {
                PrimaryTabRow(selectedTabIndex = tab) {
                    listOf("경로", "그림", "상태", "JSON").forEachIndexed { i, t -> Tab(selected = tab == i, onClick = { tab = i }, text = { Text(t, maxLines = 1) }) }
                }
                saveError?.let {
                    Text("저장 안 됨: $it", Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                }
                when (tab) {
                    3 -> JsonTab(mm)
                    else -> Column(
                        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        when (tab) {
                            0 -> RouteTab(mm) { sheet = Sheet.T(it.id) }
                            1 -> {
                                Hint("상자를 누르면 상태, 화살표 이름을 누르면 전이를 고칩니다. 실선 = 이동, 점선 = 할 일, 흐린 점선 = 미확인. 굵은 선 = 기본 경로")
                                // 화면 너비에 맞추고, 한 줄에 상자가 많으면 옆으로 넘겨 봄
                                BoxWithConstraints(Modifier.fillMaxWidth()) {
                                    val w = maxOf(maxWidth.value.toInt(), machineDiagramWidth(mm))
                                    Box(Modifier.horizontalScroll(rememberScrollState())) {
                                        MachineDiagram(mm, onState = { sheet = Sheet.S(it) }, onTransition = { sheet = Sheet.T(it.id) }, modifier = Modifier.width(w.dp))
                                    }
                                }
                            }
                            else -> StatesTab(mm) { sheet = Sheet.S(it) }
                        }
                    }
                }
            }
        }

        sheet?.let { sh ->
            ModalBottomSheet(onDismissRequest = { sheet = null }, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
                Column(
                    Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp).padding(bottom = 24.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    when (sh) {
                        is Sheet.T -> mm.transitions.firstOrNull { it.id == sh.id }?.let { TransitionSheet(mm, it, close = { sheet = null }, openOther = { id -> sheet = Sheet.T(id) }) }
                        is Sheet.S -> mm.state(sh.path)?.let { StateSheet(mm, it, onRenamed = { p -> sheet = Sheet.S(p) }) }
                        Sheet.Settings -> SettingsSheet(mm) { sheet = null }
                    }
                }
            }
        }

        if (confirmDelete) AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text("'${mm.name}' 삭제") },
            text = { Text("휴지통에서 되살릴 수 있습니다. 모드 및 루틴에 이 바로가기를 넣어 두었다면 그 루틴은 동작하지 않게 됩니다.") },
            confirmButton = { TextButton(onClick = { confirmDelete = false; delete() }) { Text("삭제", color = MaterialTheme.colorScheme.error) } },
            dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text("취소") } },
        )
        if (confirmBuiltIn) AlertDialog(
            onDismissRequest = { confirmBuiltIn = false },
            title = { Text("내장본으로 되돌리기") },
            text = { Text("이 폰에서 고치거나 실행하며 배운 사본을 휴지통으로 옮기고, 앱에 들어 있는 레시피를 씁니다. 바로가기와 모드 및 루틴은 그대로 동작합니다.") },
            confirmButton = { TextButton(onClick = { confirmBuiltIn = false; restoreBuiltIn() }) { Text("되돌리기") } },
            dismissButton = { TextButton(onClick = { confirmBuiltIn = false }) { Text("취소") } },
        )
        if (confirmRevert) AlertDialog(
            onDismissRequest = { confirmRevert = false },
            title = { Text("편집 전으로 되돌리기") },
            text = { Text("이 화면을 열었을 때 상태로 돌립니다. 그 뒤에 고친 것은 모두 사라집니다.") },
            confirmButton = { TextButton(onClick = { confirmRevert = false; revert() }) { Text("되돌리기") } },
            dismissButton = { TextButton(onClick = { confirmRevert = false }) { Text("취소") } },
        )
    }

    @Composable
    private fun Hint(s: String) = Text(s, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)

    // ── 경로 ──

    @Composable
    private fun RouteTab(mm: Machine, open: (Transition) -> Unit) {
        val route = remember(mm) { MachineEdit.route(mm) }
        val today = remember { SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date()) }
        val unused = remember(mm) { MachineEdit.unused(mm, today).map { it.id }.toSet() }
        var confirmClean by remember { mutableStateOf(false) }
        Text(mm.goal, style = MaterialTheme.typography.bodyMedium)
        if (!route.reachesEnd) Text(
            "끝 상태까지 가는 길이 없습니다" + (route.stuckAt?.let { " (막힌 곳: $it)" } ?: "") + ". 실행하면 그 자리에서 AI 복구로 넘어갑니다.",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error,
        )
        MachineJson.check(mm).forEach { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
        Hint("실행할 때 고를 길입니다. 오른쪽 칩을 누르면 바뀝니다(이동 → 할 일 → 미확인). 기본 경로의 '할 일'은 꼭 지나는 이정표이고, '이동'은 더 짧은 길이 있으면 건너뜁니다. 단계를 누르면 고치거나 그 앞에 새 단계를 넣을 수 있습니다.")
        var n = 0
        route.lines.forEach { line ->
            if (!line.branch) n++
            TransitionRow(mm, line.t, if (line.branch) null else n, line.milestone, line.t.id in unused, open)
        }
        if (unused.isNotEmpty()) {
            OutlinedButton(onClick = { confirmClean = true }) { Text("안 쓰는 갈래 정리") }
            Hint("${MachineEdit.UNUSED_DAYS}일 넘게 쓰이지 않은 갈래(흐리게 보임)를 지웁니다. 필요하면 다음 실행에서 AI가 다시 찾습니다.")
        }
        if (confirmClean) AlertDialog(
            onDismissRequest = { confirmClean = false },
            title = { Text("안 쓰는 갈래 정리") },
            text = { Text(mm.transitions.filter { it.id in unused }.joinToString("\n") { "${it.id} ${actionText(it)}" }) },
            confirmButton = {
                TextButton(onClick = {
                    confirmClean = false
                    apply(unused.fold(mm) { acc, tid -> MachineEdit.deleteTransition(acc, tid) }, "안 쓰는 갈래 ${unused.size}개 지움")
                }) { Text("지우기", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { confirmClean = false }) { Text("취소") } },
        )
    }

    @Composable
    private fun TransitionRow(mm: Machine, t: Transition, no: Int?, milestone: Boolean, dim: Boolean, open: (Transition) -> Unit) {
        val effect = mm.effectOf(t)
        Card(
            Modifier.fillMaxWidth().padding(start = if (no == null) 24.dp else 0.dp).alpha(if (dim) 0.45f else 1f).clickable { open(t) },
            colors = if (no == null) CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow) else CardDefaults.cardColors(),
        ) {
            Row(Modifier.padding(horizontal = 12.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text((no?.let { "$it. " } ?: "갈래 · ") + actionText(t) + if (milestone) " (이정표)" else "", style = MaterialTheme.typography.bodyLarge)
                    Text(
                        "${t.from.joinToString()} → ${t.to?.joinToString()?.ifEmpty { "화면 바뀜" } ?: "모름"} · ${byText(t)}" +
                            (t.stats?.let { s -> " · 사용 ${s.uses}" + (if (s.fails > 0) ", 실패 ${s.fails}" else "") + (if (s.skips > 0) ", 건너뜀 ${s.skips}" else "") + (s.last?.let { ", $it" } ?: "") } ?: " · 아직 안 씀"),
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                FilterChip(
                    selected = effect != Effect.NONE,
                    onClick = {
                        val next = when (effect) { Effect.NONE -> Effect.NEEDED; Effect.NEEDED -> Effect.UNKNOWN; Effect.UNKNOWN -> Effect.NONE }
                        apply(MachineEdit.setEffect(mm, t.id, next), "${t.id} 효과 ${next.key}")
                    },
                    label = { Text(effectText(effect)) },
                )
            }
        }
    }

    @Composable
    private fun TransitionSheet(mm: Machine, t: Transition, close: () -> Unit, openOther: (String) -> Unit) {
        // 누를 요소가 있는 동작 (누르기·길게 누르기)
        val target = (t.action as? Action.Tap)?.target ?: (t.action as? Action.LongPress)?.target
        var labels by remember(t) { mutableStateOf(target?.textAny?.joinToString(", ").orEmpty()) }
        var scroll by remember(t) { mutableStateOf(t.scrollToFind) }
        var swipe by remember(t) { mutableStateOf(t.swipeToFind) }
        // 앱 실행 ↔ 링크로 열기: 링크를 넣으면 그 화면이 바로 열린다
        val launch = t.action as? Action.Launch
        val open = t.action as? Action.Open
        var link by remember(t) { mutableStateOf(open?.url.orEmpty()) }
        var fresh by remember(t) { mutableStateOf(launch?.fresh ?: true) }
        val input = t.action as? Action.Input
        var text by remember(t) { mutableStateOf(input?.text.orEmpty()) }
        var enter by remember(t) { mutableStateOf(input?.enter ?: false) }
        var assume by remember(t) { mutableStateOf(t.assume) }
        var timeout by remember(t) { mutableStateOf((t.timeoutMs / 1000).toString()) }
        var confirmDel by remember { mutableStateOf(false) }
        var addStep by remember { mutableStateOf(false) }
        Text("${t.id} · ${actionText(t)}", style = MaterialTheme.typography.titleLarge)
        Hint("${t.from.joinToString()} → ${t.to?.joinToString()?.ifEmpty { "화면 바뀜" } ?: "모름"} · ${t.route?.let { "기본 경로 ${it}번" } ?: "갈래"} · ${byText(t)}")
        t.extra["_note"]?.let { Hint("메모: $it") }
        Text("효과", style = MaterialTheme.typography.titleSmall)
        val effect = mm.effectOf(t)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Effect.entries.forEach { e ->
                FilterChip(selected = effect == e, onClick = { apply(MachineEdit.setEffect(mm, t.id, e), "${t.id} 효과 ${e.key}") }, label = { Text(effectText(e)) })
            }
        }
        Hint("이동: 화면만 옮겨 줌. 더 짧은 길이 있으면 건너뜀\n할 일: 꼭 해야 하는 동작. 기본 경로에 있으면 이정표라 건너뛰지 않음\n미확인: AI가 찾은 동작이라 할 일인지 아직 모름. 다른 길이 없을 때만 씀")
        HorizontalDivider()
        if (target != null) {
            OutlinedTextField(labels, { labels = it }, Modifier.fillMaxWidth(), label = { Text("누를 글자 (쉼표로 여러 개, 하나라도 맞으면)") })
            val other = target.copy(textAny = emptyList())
            if (other != Selector()) Hint("그 밖의 찾기 조건: ${other.toJson()}")
            Row(verticalAlignment = Alignment.CenterVertically) { Checkbox(scroll, { scroll = it }); Text("안 보이면 아래로 넘겨서 찾기") }
            Row(verticalAlignment = Alignment.CenterVertically) { Checkbox(swipe, { swipe = it }); Text("안 보이면 가로 목록을 옆으로 넘겨서 찾기") }
        }
        if (launch != null || open != null) {
            OutlinedTextField(
                link, { link = it.trim() }, Modifier.fillMaxWidth(), singleLine = true,
                label = { Text("링크 (비우면 앱 첫 화면부터)") },
            )
            Hint("앱에서 '공유 → 링크 복사'한 주소를 넣으면 그 화면이 바로 열립니다.")
            if (link.isEmpty()) Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(fresh, { fresh = it }); Text("앱을 새로 켜기 (끄면 떠 있던 화면 그대로)")
            }
        }
        if (input != null) {
            OutlinedTextField(text, { text = it }, Modifier.fillMaxWidth(), label = { Text("넣을 글자") })
            Row(verticalAlignment = Alignment.CenterVertically) { Checkbox(enter, { enter = it }); Text("넣은 뒤 완료·검색 키 누르기") }
        }
        if (t.to.orEmpty().any { mm.state(it)?.final != null }) {
            Row(verticalAlignment = Alignment.CenterVertically) { Checkbox(assume, { assume = it }); Text("끝 표시를 못 봐도 화면이 반응하면 추정 성공") }
        }
        OutlinedTextField(timeout, { timeout = it.filter(Char::isDigit) }, Modifier.fillMaxWidth(), label = { Text("기다릴 시간(초)") }, singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = {
                val list = labels.split(',').map { it.trim() }.filter { it.isNotEmpty() }
                val pkg = launch?.packageName ?: open?.packageName
                val action = when (val a = t.action) {
                    is Action.Tap -> Action.Tap(a.target.copy(textAny = list))
                    is Action.LongPress -> Action.LongPress(a.target.copy(textAny = list))
                    is Action.Launch, is Action.Open -> when {
                        link.isNotEmpty() -> Action.Open(link, pkg)
                        pkg != null -> Action.Launch(pkg, fresh)
                        else -> {
                            toast("링크를 비우려면 열 앱을 알아야 합니다. JSON 탭에서 launch로 바꾸세요")
                            return@Button
                        }
                    }
                    is Action.Input -> a.copy(text = text, enter = enter)
                    else -> a
                }
                val next = t.copy(
                    action = action,
                    scrollToFind = scroll,
                    swipeToFind = swipe,
                    assume = assume,
                    timeoutMs = (timeout.toLongOrNull()?.coerceIn(1, 600) ?: (t.timeoutMs / 1000)) * 1000,
                )
                if (apply(MachineEdit.replace(mm, next), "${t.id} 고침")) close()
            }) { Text("저장") }
            OutlinedButton(onClick = { confirmDel = true }) { Text("지우기", color = MaterialTheme.colorScheme.error) }
        }
        if (Machine.START !in t.from && Machine.ANY !in t.from) {
            OutlinedButton(onClick = { addStep = true }, modifier = Modifier.fillMaxWidth()) { Text("이 단계 앞에 단계 넣기") }
            Hint("누르기·글자 넣기 같은 동작을 이 단계 바로 앞에 넣습니다. 화면을 바꾸는 동작 뒤의 화면은 처음엔 모르는 화면으로 두고, 성공한 실행에서 그 화면을 배웁니다.")
        }
        if (addStep) AddStepDialog(onDismiss = { addStep = false }) { action ->
            addStep = false
            val (next, newId) = MachineEdit.insertBefore(mm, t.id, action)
            if (apply(next, "$newId 넣음 (${t.id} 앞)")) openOther(newId)
        }
        if (confirmDel) AlertDialog(
            onDismissRequest = { confirmDel = false },
            title = { Text("${t.id} 지우기") },
            text = { Text("이 전이를 지웁니다." + if (t.route != null) " 기본 경로 전이라 뒤 번호가 하나씩 당겨집니다." else "") },
            confirmButton = { TextButton(onClick = { confirmDel = false; if (apply(MachineEdit.deleteTransition(mm, t.id), "${t.id} 지움")) close() }) { Text("지우기", color = MaterialTheme.colorScheme.error) } },
            dismissButton = { TextButton(onClick = { confirmDel = false }) { Text("취소") } },
        )
    }

    /** 단계 템플릿: 고른 동작을 만들어 돌려준다 */
    private enum class StepKind(val label: String) {
        TAP("누르기"), LONG("길게 누르기"), INPUT("글자 넣기"), DOWN("아래로 넘기기"), NEXT("옆으로 넘기기"),
        BACK("뒤로"), WAIT("기다리기"), OPEN("링크 열기"),
    }

    @Composable
    private fun AddStepDialog(onDismiss: () -> Unit, onAdd: (Action) -> Unit) {
        var kind by remember { mutableStateOf(StepKind.TAP) }
        var text by remember { mutableStateOf("") }
        var enter by remember { mutableStateOf(false) }
        var sec by remember { mutableStateOf("2") }
        val needsText = kind in setOf(StepKind.TAP, StepKind.LONG, StepKind.INPUT, StepKind.OPEN)
        AlertDialog(
            onDismissRequest = onDismiss,
            title = { Text("단계 넣기") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    StepKind.entries.chunked(3).forEach { row ->
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            row.forEach { k -> FilterChip(selected = kind == k, onClick = { kind = k }, label = { Text(k.label) }) }
                        }
                    }
                    when (kind) {
                        StepKind.TAP, StepKind.LONG -> OutlinedTextField(text, { text = it }, Modifier.fillMaxWidth(), label = { Text("누를 글자 (쉼표로 여러 개)") })
                        StepKind.INPUT -> {
                            OutlinedTextField(text, { text = it }, Modifier.fillMaxWidth(), label = { Text("넣을 글자") })
                            Row(verticalAlignment = Alignment.CenterVertically) { Checkbox(enter, { enter = it }); Text("넣은 뒤 완료·검색 키") }
                            Hint("지금 입력 중인 칸, 없으면 화면의 첫 입력칸에 넣습니다. 칸을 먼저 누르는 단계가 필요할 수 있습니다.")
                        }
                        StepKind.WAIT -> OutlinedTextField(sec, { sec = it.filter(Char::isDigit) }, Modifier.fillMaxWidth(), label = { Text("기다릴 시간(초)") }, singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
                        StepKind.OPEN -> OutlinedTextField(text, { text = it.trim() }, Modifier.fillMaxWidth(), label = { Text("링크") }, singleLine = true)
                        StepKind.DOWN -> Hint("화면의 세로 목록을 한 번 아래로 넘깁니다.")
                        StepKind.NEXT -> Hint("가로 목록(탭 페이지·카드 줄)을 다음으로 한 번 넘깁니다.")
                        StepKind.BACK -> Hint("휴대폰 뒤로가기를 한 번 누릅니다.")
                    }
                }
            },
            confirmButton = {
                TextButton(enabled = !needsText || text.isNotBlank(), onClick = {
                    val labels = text.split(',').map { it.trim() }.filter { it.isNotEmpty() }
                    onAdd(
                        when (kind) {
                            StepKind.TAP -> Action.Tap(Selector(textAny = labels))
                            StepKind.LONG -> Action.LongPress(Selector(textAny = labels))
                            StepKind.INPUT -> Action.Input(text, null, enter)
                            StepKind.DOWN -> Action.Scroll(Action.Scroll.Dir.DOWN)
                            StepKind.NEXT -> Action.Scroll(Action.Scroll.Dir.NEXT)
                            StepKind.BACK -> Action.Back
                            StepKind.WAIT -> Action.Wait((sec.toLongOrNull() ?: 2).coerceIn(1, 600) * 1000)
                            StepKind.OPEN -> Action.Open(text)
                        },
                    )
                }) { Text("넣기") }
            },
            dismissButton = { TextButton(onClick = onDismiss) { Text("취소") } },
        )
    }

    // ── 상태 ──

    @Composable
    private fun StatesTab(mm: Machine, open: (String) -> Unit) {
        Hint("상태를 누르면 조건과 화면 특징을 봅니다. 화면 특징은 실행이 성공할 때마다 세어 늘 있는 것만 필수로 남습니다.")
        mm.allStates.forEach { s ->
            val depth = s.path.count { it == '/' }
            Column(Modifier.fillMaxWidth().padding(start = (depth * 16).dp).clickable { open(s.path) }.padding(vertical = 4.dp)) {
                Text(s.name + finalText(s), style = MaterialTheme.typography.bodyLarge)
                Hint(condText(s))
            }
        }
    }

    @Composable
    private fun StateSheet(mm: Machine, s: MState, onRenamed: (String) -> Unit) {
        var name by remember(s.path) { mutableStateOf(s.name) }
        var confirmRelearn by remember { mutableStateOf(false) }
        Text(s.path + finalText(s), style = MaterialTheme.typography.titleLarge)
        Hint(condText(s))
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(name, { name = it }, Modifier.weight(1f), label = { Text("이름") }, singleLine = true)
            OutlinedButton(enabled = name.trim() != s.name, onClick = {
                runCatching { RecipeRepository.renameState(this@MachineActivity, id, s.path, name) }.fold(
                    onSuccess = { others ->
                        backedUp = true
                        savedOnce = true
                        saveError = null
                        load()
                        if (others.isNotEmpty()) toast("같은 화면을 쓰는 레시피도 바꿨습니다: ${others.joinToString()}")
                        onRenamed(s.parentPath?.let { "$it/${name.trim()}" } ?: name.trim())
                    },
                    onFailure = {
                        SrLog.e(TAG, "이름 바꾸기 실패: $id '${s.path}'", it)
                        toast("이름을 바꿀 수 없음: ${it.message}")
                    },
                )
            }) { Text("바꾸기") }
        }
        val sharedWith = remember(s.path, mm) {
            ScreenModel.appOf(mm, s)?.let { app -> ScreenStore.load(this@MachineActivity, app) }
                ?.takeIf { ScreenModel.isShared(it, s.path) }?.let { (ScreenModel.usersOf(it, s.path) - id) }
        }
        when {
            sharedWith == null -> Hint("이 레시피만의 상태 (조건이 레시피 안에 있거나 아직 모르는 화면)")
            sharedWith.isEmpty() -> Hint("앱 화면 모델의 화면. 조건·특징을 고치면 화면 모델에 저장됩니다")
            else -> Hint("앱 화면 모델의 화면. 다른 레시피도 씁니다(${sharedWith.joinToString()}): 조건·특징·이름을 고치면 함께 바뀝니다")
        }
        HorizontalDivider()
        val sig = s.sig
        if (sig == null) {
            Hint("화면 특징 없음 (조건으로만 알아봄)")
            return
        }
        Text("화면 특징 (${sig.n}번 봄)", style = MaterialTheme.typography.titleSmall)
        Hint("[있었던 번수/센 번수]. 세 번 넘게 센 것만 필수(90% 이상)·보조(50% 이상)로 나뉩니다. 글자(t:) 특징은 [조건으로] 올리면 늘 그 글자가 있어야 이 상태로 봅니다.")
        val groups = sig.f.keys.groupBy { sig.kind(it) }
        listOf(Sig.Kind.REQUIRED to "필수", Sig.Kind.AUX to "보조", Sig.Kind.CANDIDATE to "후보", Sig.Kind.DROP to "버림").forEach { (k, title) ->
            val keys = groups[k].orEmpty()
            if (keys.isEmpty()) return@forEach
            Text("$title ${keys.size}", style = MaterialTheme.typography.labelLarge)
            keys.forEach { key ->
                val (hit, seen) = sig.f.getValue(key)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(featureText(key), Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium, fontFamily = if (key.startsWith("h:")) FontFamily.Monospace else null)
                    Text("$hit/$seen", style = MaterialTheme.typography.bodySmall)
                    if (key.startsWith("t:")) TextButton(onClick = { apply(MachineEdit.toCondition(mm, s.path, key), "'${s.path}' 조건으로: $key") }) { Text("조건으로") }
                }
            }
        }
        OutlinedButton(onClick = { confirmRelearn = true }) { Text("특징 다시 배우기") }
        if (confirmRelearn) AlertDialog(
            onDismissRequest = { confirmRelearn = false },
            title = { Text("특징 다시 배우기") },
            text = { Text("센 특징을 모두 지우고 다음 실행부터 다시 셉니다. 앱이 크게 바뀌어 이 상태를 못 알아볼 때 씁니다.") },
            confirmButton = { TextButton(onClick = { confirmRelearn = false; apply(MachineEdit.relearn(mm, s.path), "'${s.path}' 특징 다시 배우기") }) { Text("지우기") } },
            dismissButton = { TextButton(onClick = { confirmRelearn = false }) { Text("취소") } },
        )
    }

    @Composable
    private fun SettingsSheet(mm: Machine, close: () -> Unit) {
        var name by remember { mutableStateOf(mm.name) }
        var goal by remember { mutableStateOf(mm.goal) }
        Text("레시피 설정", style = MaterialTheme.typography.titleLarge)
        OutlinedTextField(name, { name = it }, Modifier.fillMaxWidth(), label = { Text("이름") }, singleLine = true)
        OutlinedTextField(goal, { goal = it }, Modifier.fillMaxWidth(), label = { Text("목표 (AI 복구가 참고)") })
        Hint("이름은 바로가기와 결과 알림({name})에 쓰입니다. AI 방식·알림 문구는 JSON 탭의 ai·notify로 고칩니다.")
        Button(enabled = name.isNotBlank(), onClick = { if (apply(mm.copy(name = name.trim(), goal = goal.trim()), "이름·목표")) close() }) { Text("저장") }
        HorizontalDivider()
        Hint("id: $id · $fileInfo")
    }

    // ── JSON ──

    @Composable
    private fun JsonTab(mm: Machine) {
        var text by remember(mm) { mutableStateOf(MachineJson.write(mm)) }
        var error by remember(mm) { mutableStateOf<String?>(null) }
        Column(Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = {
                    try {
                        val next = MachineJson.parse(text, "JSON 탭")
                        require(next.id == id) { "id는 바꿀 수 없음 ($id)" }
                        if (apply(next, "JSON 탭")) error = null
                    } catch (e: Exception) {
                        error = e.message
                    }
                }) { Text("적용") }
                Hint("고친 뒤 [적용]을 눌러야 저장됩니다.")
            }
            error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
            OutlinedTextField(text, { text = it }, Modifier.fillMaxWidth().weight(1f), textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace, fontSize = 12.sp))
        }
    }

    // ── 글자 ──

    private fun effectText(e: Effect) = when (e) {
        Effect.NONE -> "이동"
        Effect.NEEDED -> "할 일"
        Effect.UNKNOWN -> "미확인"
    }

    private fun byText(t: Transition) = when (t.by.key) { "record" -> "녹화"; "ai" -> "AI"; else -> "사용자" }

    private fun finalText(s: MState) = when (s.final?.key) { "success" -> " (끝: 성공)"; "already" -> " (끝: 이미 함)"; "fail" -> " (끝: 실패)"; else -> "" }

    private fun featureText(k: String) = when {
        k.startsWith("t:") -> "글자 '${k.removePrefix("t:")}'"
        k.startsWith("id:") -> "id ${k.removePrefix("id:")}"
        else -> "가린 글자 ${k.removePrefix("h:")}"
    }

    private fun condText(s: MState): String {
        val c = s.conds
        val parts = listOfNotNull(
            c.app?.let { "앱 $it" },
            c.activity?.let { "화면 ${it.substringAfterLast('.')}" },
            c.heading?.let { "제목 '$it'" },
            c.selected.takeIf { it.isNotEmpty() }?.let { "탭 " + it.joinToString() },
            c.popup?.let { if (it) "팝업" else "팝업 아님" },
            c.seen.takeIf { it.isNotEmpty() }?.let { "보임 " + it.joinToString { sel -> label(sel) } },
            c.notSeen.takeIf { it.isNotEmpty() }?.let { "안 보임 " + it.joinToString { sel -> label(sel) } },
            s.sig?.let { "특징 ${it.f.size}개 (${it.n}번 봄)" },
            s.recentMs.takeIf { it > 0 }?.let { "최근 ${it / 1000}초" },
        )
        return parts.joinToString(" · ").ifEmpty { if (s.final != null) "조건 없음 (반응이 있으면 추정)" else "진행 상태" } +
            if (s.isBareFinal && s.sig != null) " · 녹화 끝 화면과 비교" else ""
    }

    private fun label(s: Selector) = s.textAny.firstOrNull()?.let { "'$it'" } ?: s.textContains.firstOrNull()?.let { "'$it…'" }
        ?: s.resourceId?.substringAfter(":id/")?.let { "id $it" } ?: s.className ?: "요소"

    private fun findText(t: Transition) = (if (t.scrollToFind) " (아래로 넘겨서 찾음)" else "") + (if (t.swipeToFind) " (옆으로 넘겨서 찾음)" else "")

    private fun nearText(s: Selector) = s.near?.let { " (${label(it)} 옆)" }.orEmpty()

    private fun actionText(t: Transition): String = when (val a = t.action) {
        is Action.Tap -> label(a.target) + nearText(a.target) + " 누르기" + findText(t) + (if (t.tryEach) " (나올 때까지 차례로)" else "")
        is Action.LongPress -> label(a.target) + nearText(a.target) + " 길게 누르기" + findText(t)
        is Action.Launch -> "앱 실행 ${appLabel(a.packageName)}" + if (!a.fresh) " (떠 있던 화면 그대로)" else ""
        is Action.Open -> "링크로 열기 ${a.url}"
        Action.Back -> "뒤로"
        Action.Home -> "홈"
        is Action.Scroll -> when (a.dir) {
            Action.Scroll.Dir.DOWN -> "아래로 넘기기"
            Action.Scroll.Dir.UP -> "위로 넘기기"
            Action.Scroll.Dir.NEXT -> "옆으로 넘기기"
            Action.Scroll.Dir.PREV -> "옆으로 (이전) 넘기기"
        } + (a.within?.let { " (${label(it)} 있는 목록)" } ?: "")
        is Action.Wait -> "${a.ms / 1000.0}초 기다리기"
        is Action.Input -> "글자 넣기 '${a.text}'" + (a.into?.let { " (${label(it)} 칸)" } ?: "") + if (a.enter) " + 완료 키" else ""
        is Action.Drag -> "${label(a.from)}을(를) ${label(a.to)}(으)로 끌기"
    }

    private fun appLabel(pkg: String) = runCatching { packageManager.getApplicationLabel(packageManager.getApplicationInfo(pkg, 0)).toString() }.getOrDefault(pkg)
}
