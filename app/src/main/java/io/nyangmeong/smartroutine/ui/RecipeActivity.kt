package io.nyangmeong.smartroutine.ui

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.material3.IconButton
import androidx.compose.foundation.layout.size
import androidx.compose.material3.FilterChipDefaults
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.nyangmeong.smartroutine.SrLog
import io.nyangmeong.smartroutine.ai.AiSettings
import io.nyangmeong.smartroutine.recipe.AiMode
import io.nyangmeong.smartroutine.recipe.PathStore
import io.nyangmeong.smartroutine.recipe.RecipeParser
import io.nyangmeong.smartroutine.recipe.RecipeRepository
import io.nyangmeong.smartroutine.recipe.StateGraph
import io.nyangmeong.smartroutine.recipe.StateGraphStore
import io.nyangmeong.smartroutine.recipe.Step
import io.nyangmeong.smartroutine.runner.RecipeRunner
import io.nyangmeong.smartroutine.service.RoutineAccessibilityService
import io.nyangmeong.smartroutine.settings.AppSettings
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

/**
 * 레시피 하나를 보고 고치는 화면. 위쪽 탭: 단계 / 설정 / 상태 머신 / JSON. 실행·메뉴(되돌리기, 삭제)는 맨 위 막대.
 *
 * 고치면 잠시 뒤 **바로 저장**된다(저장 버튼 없음). 편집을 시작하고 처음 저장할 때만 이전 파일을 recipes/backup/에 남기고,
 * 메뉴의 "편집 전으로 되돌리기"로 이 화면을 열었을 때 상태로 돌릴 수 있다.
 * 원본 JSON 객체를 그대로 고쳐서 저장하므로 화면에 없는 필드(녹화 메모 _note, timeoutMs 등)는 그대로 남는다.
 */
class RecipeActivity : ComponentActivity() {
    companion object {
        private const val TAG = "RecipeEdit"
        private const val EXTRA_ID = "id"
        private const val SAVE_DELAY_MS = 700L
        private val AUTO_GOAL = Regex("""녹화로 만든 레시피: (.+?) 에서 .* 순서로 누른다""", RegexOption.DOT_MATCHES_ALL)

        fun intent(context: Context, id: String) = Intent(context, RecipeActivity::class.java).putExtra(EXTRA_ID, id)
    }

    /** 단계 하나. [uid]는 순서를 바꿔도 입력 칸 상태가 따라가게 하는 열쇠 */
    private class Item(val uid: Int, val obj: JSONObject)

    private lateinit var id: String
    private var root = JSONObject()
    private var builtIn = false
    private var hasUserFile = false
    private var fileInfo by mutableStateOf("")
    private val items = mutableStateListOf<Item>()
    private var nextUid = 0

    // 이름·목표·설정 (탭을 오가도 유지되게 화면 밖에 둔다)
    private var name by mutableStateOf("")
    private var goal by mutableStateOf("")
    private var ai by mutableStateOf<AiMode?>(null)
    private var success by mutableStateOf("")
    private var fail by mutableStateOf("")
    private var stopped by mutableStateOf("")

    /** 고칠 때마다 늘어나는 숫자: 설명 줄을 다시 그리고, 잠시 뒤 저장한다 */
    private var version by mutableIntStateOf(0)
    private var pending = false
    private var backedUp = false
    private var saveError by mutableStateOf<String?>(null)
    private var savedOnce by mutableStateOf(false)

    /** 이 화면을 열었을 때의 JSON (되돌리기용) */
    private var original = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        id = intent.getStringExtra(EXTRA_ID).orEmpty()
        val src = RecipeRepository.source(this, id)
        if (src == null) {
            SrLog.e(TAG, "레시피 '$id' 원본 없음")
            toast("레시피 '$id'를 찾지 못했습니다")
            finish()
            return
        }
        original = src.json
        builtIn = RecipeRepository.isBuiltIn(this, id)
        hasUserFile = src.userFile != null
        fileInfo = src.userFile?.absolutePath?.let { "파일: $it" + if (builtIn) " (내장 레시피를 덮어씀)" else "" }
            ?: "앱 내장 레시피 (고치면 사용자 폴더에 복사본을 만들어 덮어씀)"
        loadFrom(JSONObject(src.json))
        SrLog.i(TAG, "열기: $id (${items.size}단계, builtIn=$builtIn)")
        setContent {
            AppTheme {
                Screen()
            }
        }
    }

    /** 이전 버전 화면에서 돌아오면 파일이 바뀌었을 수 있으므로 다시 읽는다 */
    private var fromTrash = false

    override fun onResume() {
        super.onResume()
        if (!fromTrash) return
        fromTrash = false
        val src = RecipeRepository.source(this, id)
        if (src == null) {
            toast("레시피가 없어졌습니다")
            finish()
            return
        }
        loadFrom(JSONObject(src.json))
        version++
        pending = false
        SrLog.i(TAG, "이전 버전 화면에서 돌아와 다시 읽음: $id")
    }

    override fun onPause() {
        super.onPause()
        if (pending) saveNow()
    }

    private fun loadFrom(o: JSONObject) {
        root = o
        items.clear()
        val steps = o.optJSONArray("steps") ?: JSONArray()
        for (i in 0 until steps.length()) items += Item(nextUid++, steps.getJSONObject(i))
        name = o.optString("name", id)
        goal = o.optString("goal")
        ai = AiMode.of(o.optString("ai").ifBlank { null })
        val n = o.optJSONObject("notify")
        success = n?.optString("success").orEmpty()
        fail = n?.optString("fail").orEmpty()
        stopped = n?.optString("stopped").orEmpty()
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_LONG).show()

    private fun changed() {
        version++
        pending = true
    }

    // ── 저장·실행·삭제 ──

    private fun currentJson(): JSONObject {
        val o = JSONObject(root.toString())
        o.put("name", name.trim().ifEmpty { id })
        if (goal.isBlank()) o.remove("goal") else o.put("goal", goal.trim())
        if (ai == null) o.remove("ai") else o.put("ai", ai!!.key)
        if (success.isBlank() && fail.isBlank() && stopped.isBlank()) o.remove("notify")
        else o.put("notify", JSONObject().apply {
            if (success.isNotBlank()) put("success", success.trim())
            if (fail.isNotBlank()) put("fail", fail.trim())
            if (stopped.isNotBlank()) put("stopped", stopped.trim())
        })
        o.remove("maxRunSec") // 예전 전체 제한 시간 (없앰)
        o.put("steps", JSONArray().apply { items.forEach { put(it.obj) } })
        return o
    }

    /**
     * 녹화가 만든 목표 문구("녹화로 만든 레시피: 앱 에서 'A' → 'B' 순서로 누른다")면 지금 단계로 다시 쓴다.
     * 사용자가 직접 쓴 목표는 그대로 둔다 (AI 복구가 목표를 참고하므로 단계와 어긋나지 않게)
     */
    private fun autoGoal(): String? {
        val m = AUTO_GOAL.matchEntire(goal.trim()) ?: return null
        val taps = items.filter { it.obj.optString("action") == "tap" }.map { "'" + targetLabel(it.obj) + "'" }
        val next = "녹화로 만든 레시피: ${m.groupValues[1]} 에서 " + taps.joinToString(" → ") + " 순서로 누른다"
        return next.takeIf { it != goal }
    }

    private fun targetLabel(o: JSONObject): String {
        val t = o.optJSONObject("target") ?: return "?"
        for (k in listOf("textAny", "textContains")) {
            when (val v = t.opt(k)) {
                is JSONArray -> if (v.length() > 0) return v.getString(0)
                is String -> if (v.isNotBlank()) return v
            }
        }
        return t.optString("resourceId").substringAfter(":id/").ifBlank { "?" }
    }

    /** 지금 내용을 저장한다. 형식이 틀리면 저장하지 않고 화면 위에 이유를 보여 준다 */
    private fun saveNow(): Boolean {
        pending = false
        autoGoal()?.let {
            SrLog.i(TAG, "목표 문구를 단계에 맞춤: $it")
            goal = it
        }
        return try {
            val json = currentJson().toString(2)
            val file = RecipeRepository.save(this, id, json, backup = !backedUp)
            backedUp = true
            hasUserFile = true
            savedOnce = true
            saveError = null
            fileInfo = "파일: ${file.absolutePath}" + if (builtIn) " (내장 레시피를 덮어씀)" else ""
            SrLog.i(TAG, "자동 저장: $id (${items.size}단계)")
            true
        } catch (e: Exception) {
            SrLog.e(TAG, "저장 실패: $id", e)
            saveError = e.message ?: e.toString()
            false
        }
    }

    private fun revert() {
        try {
            RecipeRepository.save(this, id, original, backup = false)
            loadFrom(JSONObject(original))
            version++
            pending = false
            saveError = null
            SrLog.i(TAG, "편집 전으로 되돌림: $id")
            toast("편집 전으로 되돌렸습니다")
        } catch (e: Exception) {
            SrLog.e(TAG, "되돌리기 실패: $id", e)
            toast("되돌리기 실패: ${e.message}")
        }
    }

    private fun run() {
        if (pending && !saveNow()) {
            toast("저장되지 않아 실행할 수 없습니다: $saveError")
            return
        }
        val service = RoutineAccessibilityService.instance
        val recipe = RecipeRepository.find(this, id)
        when {
            service == null -> toast("먼저 접근성 서비스를 켜 주세요.")
            recipe == null -> toast("레시피를 읽지 못했습니다 (형식 오류는 메인 화면에 표시)")
            !RecipeRunner.start(service, recipe, source = "recipe_screen") -> toast("이미 다른 레시피가 실행 중이거나 녹화 중입니다.")
            else -> toast("${recipe.name} 실행")
        }
    }

    private fun delete() {
        try {
            pending = false
            val result = RecipeRepository.delete(this, id)
            toast("삭제했습니다: $result")
            finish()
        } catch (e: Exception) {
            SrLog.e(TAG, "삭제 실패: $id", e)
            toast("삭제 실패: ${e.message}")
        }
    }

    // ── 화면 ──

    @OptIn(ExperimentalMaterial3Api::class)
    @Composable
    private fun Screen() {
        var tab by remember { mutableIntStateOf(0) }
        var menu by remember { mutableStateOf(false) }
        var confirmDelete by remember { mutableStateOf(false) }
        var confirmRevert by remember { mutableStateOf(false) }
        var settingsOpen by remember { mutableStateOf(false) }
        val snackbar = remember { SnackbarHostState() }

        // 고치고 잠시 손을 떼면 저장 (글자를 칠 때마다 저장하지 않게)
        LaunchedEffect(version) {
            if (!pending) return@LaunchedEffect
            delay(SAVE_DELAY_MS)
            if (pending) saveNow()
        }
        BackHandler { if (pending) saveNow(); finish() }

        Scaffold(
            topBar = {
                TopAppBar(
                    title = { Text(name.ifBlank { id }, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    navigationIcon = {
                        IconButton(onClick = { if (pending) saveNow(); finish() }) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "뒤로") }
                    },
                    actions = {
                        FilledIconButton(onClick = { run() }) { Icon(Icons.Filled.PlayArrow, contentDescription = "실행") }
                        IconButton(onClick = { settingsOpen = true }) { Icon(Icons.Filled.Settings, contentDescription = "레시피 설정") }
                        Box {
                            IconButton(onClick = { menu = true }) { Icon(Icons.Filled.MoreVert, contentDescription = "메뉴") }
                            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                                DropdownMenuItem(
                                    text = { Text("이전 버전") },
                                    onClick = {
                                        menu = false
                                        if (pending) saveNow()
                                        fromTrash = true
                                        startActivity(TrashActivity.intent(this@RecipeActivity, id))
                                    },
                                )
                                DropdownMenuItem(
                                    text = { Text("편집 전으로 되돌리기") },
                                    enabled = savedOnce,
                                    onClick = { menu = false; confirmRevert = true },
                                )
                                DropdownMenuItem(
                                    text = { Text(if (builtIn) "삭제 (내장이라 숨김)" else "삭제", color = MaterialTheme.colorScheme.error) },
                                    onClick = { menu = false; confirmDelete = true },
                                )
                            }
                        }
                    },
                )
            },
            snackbarHost = { SnackbarHost(snackbar) },
        ) { pad ->
            Column(Modifier.padding(pad).fillMaxSize()) {
                PrimaryTabRow(selectedTabIndex = tab) {
                    listOf("단계", "상태 머신", "JSON").forEachIndexed { i, t ->
                        Tab(selected = tab == i, onClick = { if (pending) saveNow(); tab = i }, text = { Text(t, maxLines = 1) })
                    }
                }
                saveError?.let {
                    Text(
                        "저장 안 됨: $it",
                        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                Box(Modifier.weight(1f)) {
                    when (tab) {
                        0 -> StepsTab(snackbar)
                        1 -> GraphTab()
                        2 -> JsonTab()
                    }
                }
            }
        }

        if (confirmDelete) AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text("'${name.ifBlank { id }}' 삭제") },
            text = {
                Text(
                    (if (hasUserFile) "휴지통에 ${RecipeRepository.BACKUP_KEEP_DAYS}일 보관되어 되살릴 수 있습니다. " else "") +
                        (if (builtIn) "내장 레시피는 목록에서 숨기고, 메인 화면에서 다시 보이게 할 수 있습니다. " else "") +
                        "모드 및 루틴에 이 바로가기를 넣어 두었다면 그 루틴은 동작하지 않게 됩니다."
                )
            },
            confirmButton = { TextButton(onClick = { confirmDelete = false; delete() }) { Text("삭제", color = MaterialTheme.colorScheme.error) } },
            dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text("취소") } },
        )

        if (settingsOpen) ModalBottomSheet(
            onDismissRequest = { settingsOpen = false; if (pending) saveNow() },
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        ) { SettingsSheet() }

        if (confirmRevert) AlertDialog(
            onDismissRequest = { confirmRevert = false },
            title = { Text("편집 전으로 되돌리기") },
            text = { Text("이 화면을 열었을 때 상태로 돌립니다. 그 뒤에 고친 것은 모두 사라집니다.") },
            confirmButton = { TextButton(onClick = { confirmRevert = false; revert() }) { Text("되돌리기") } },
            dismissButton = { TextButton(onClick = { confirmRevert = false }) { Text("취소") } },
        )
    }

    // ── 단계 탭 ──

    @Composable
    private fun StepsTab(snackbar: SnackbarHostState) {
        val scope = rememberCoroutineScope()
        var open by remember { mutableStateOf<Int?>(null) }
        var adding by remember { mutableStateOf(false) }
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Hint("누르면 자세히 · 꾹 눌러 끌면 순서 바꾸기 · '건너뛰기'를 켠 단계는 화면에 없으면 실패하지 않고 넘어갑니다 (가끔 나오는 팝업·동의용)")
            OptimizeButton()
            ReorderColumn(
                items = items,
                key = { it.uid },
                onMove = { from, to -> items.add(to, items.removeAt(from)) },
                onDragEnd = { changed() },
                spacing = 6.dp,
            ) { item, i, dragging, wasDragged ->
                StepRow(i, item, expanded = open == item.uid, dragging = dragging, onToggle = {
                    if (!wasDragged()) open = if (open == item.uid) null else item.uid
                }, onDelete = {
                    val at = items.indexOf(item)
                    items.remove(item)
                    open = null
                    changed()
                    scope.launch {
                        val r = snackbar.showSnackbar("${at + 1}단계를 지웠습니다", actionLabel = "되돌리기", withDismissAction = true)
                        if (r == SnackbarResult.ActionPerformed) {
                            items.add(at.coerceAtMost(items.size), item)
                            changed()
                        }
                    }
                })
            }
            OutlinedButton(onClick = { adding = true }, modifier = Modifier.fillMaxWidth(), contentPadding = ButtonDefaults.ButtonWithIconContentPadding) {
                Icon(Icons.Filled.Add, contentDescription = null, Modifier.size(ButtonDefaults.IconSize))
                androidx.compose.foundation.layout.Spacer(Modifier.width(ButtonDefaults.IconSpacing))
                Text("단계 추가")
            }
            Hint("펼친 단계가 있으면 그 아래에, 없으면 마지막 확인 단계 앞에 넣습니다.")
        }
        if (adding) {
            // 넣을 자리: 펼친 단계 다음, 없으면 맨 끝의 확인 단계 앞, 그것도 없으면 맨 끝
            val at = open?.let { u -> items.indexOfFirst { it.uid == u } + 1 }?.takeIf { it > 0 }
                ?: items.size - (if (items.lastOrNull()?.obj?.optString("action") == "verify") 1 else 0)
            AddStepSheet(onDismiss = { adding = false }) { obj ->
                adding = false
                val item = Item(nextUid++, obj)
                items.add(at.coerceIn(0, items.size), item)
                open = item.uid
                changed()
                SrLog.i(TAG, "단계 추가: ${obj.optString("action")} → ${at + 1}번째")
            }
        }
    }

    @Composable
    private fun StepRow(i: Int, item: Item, expanded: Boolean, dragging: Boolean, onToggle: () -> Unit, onDelete: () -> Unit) {
        val o = item.obj
        val action = o.optString("action")
        @Suppress("UNUSED_VARIABLE") val redraw = version // 단계 내용이 바뀌면 설명 줄을 다시 그림
        Card(
            Modifier.fillMaxWidth(),
            colors = if (dragging) CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer) else CardDefaults.cardColors(),
        ) {
            Column {
                Row(
                    Modifier.fillMaxWidth().clickable(onClick = onToggle).heightIn(min = 48.dp).padding(horizontal = 12.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("${i + 1}", Modifier.width(28.dp), color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.titleSmall)
                    Text(describe(o, withFlags = false), Modifier.weight(1f), maxLines = if (expanded) 4 else 2, overflow = TextOverflow.Ellipsis)
                    if (action == "tap") FilterChip(
                        selected = o.optBoolean("optional"),
                        onClick = { o.put("optional", !o.optBoolean("optional")); changed() },
                        label = { Text("건너뛰기") },
                        leadingIcon = if (o.optBoolean("optional")) {
                            { Icon(Icons.Filled.Check, contentDescription = null, Modifier.size(FilterChipDefaults.IconSize)) }
                        } else null,
                    )
                }
                if (expanded) {
                    HorizontalDivider()
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        o.optString("_note").ifBlank { o.optString("note") }.takeIf { it.isNotBlank() }?.let { Hint("메모: $it") }
                        o.optJSONObject("screen")?.optString("name")?.takeIf { it.isNotBlank() }?.let { Hint("녹화 때 화면: $it") }
                        when (action) {
                            "tap", "verify", "ifSeen" -> TargetField(o)
                            "wait" -> NumberField("대기 (ms)", o, "ms")
                            "launch", "open" -> LinkField(o)
                        }
                        if (action == "tap" && o.optBoolean("scroll")) Hint("화면에 없으면 넘기며 찾습니다")
                        if (action == "ifSeen") {
                            val inner = o.optJSONArray("steps") ?: JSONArray()
                            for (k in 0 until inner.length()) Hint("   ${i + 1}.${k + 1} ${describe(inner.getJSONObject(k))}")
                        }
                        TextButton(onClick = onDelete) { Text("이 단계 지우기", color = MaterialTheme.colorScheme.error) }
                    }
                }
            }
        }
    }

    // ── 단계 추가 (템플릿) ──

    /** 단계 템플릿 하나. [input]은 고른 뒤 물어볼 값 */
    private enum class Input { NONE, TEXT, SECONDS, APP, URL, DIRECTION }

    private data class Template(val title: String, val desc: String, val input: Input, val inputLabel: String = "", val build: (String) -> JSONObject)

    private fun textList(v: String) = JSONArray(v.split(',').map { it.trim() }.filter { it.isNotEmpty() })

    private val templates = listOf(
        Template("누르기", "글자·설명이 같은 버튼을 찾아 누릅니다", Input.TEXT, "찾을 글자 (쉼표로 여러 개)") {
            JSONObject().put("action", "tap").put("target", JSONObject().put("textAny", textList(it)))
        },
        Template("보이면 누르기", "가끔 나오는 팝업·동의: 보이면 누르고, 없으면 넘어갑니다", Input.TEXT, "찾을 글자 (예: 동의, 확인, 닫기)") {
            val t = JSONObject().put("textAny", textList(it))
            JSONObject().put("action", "ifSeen").put("target", t)
                .put("steps", JSONArray().put(JSONObject().put("action", "tap").put("target", JSONObject(t.toString()))))
        },
        Template("확인", "이 글자가 보이면 성공 (보통 마지막 단계)", Input.TEXT, "포함된 글자 (쉼표로 여러 개)") {
            JSONObject().put("action", "verify").put("target", JSONObject().put("textContains", textList(it)))
        },
        Template("기다리기", "정해진 시간만큼 기다립니다", Input.SECONDS, "초") {
            JSONObject().put("action", "wait").put("ms", ((it.toDoubleOrNull() ?: 1.0) * 1000).toLong())
        },
        Template("앱 실행", "앱을 처음 화면부터 엽니다", Input.APP) { JSONObject().put("action", "launch").put("package", it) },
        Template("링크 열기", "앱에서 '공유 → 링크 복사'한 주소로 그 화면을 바로 엽니다", Input.URL, "링크") {
            JSONObject().put("action", "open").put("url", it.trim())
        },
        Template("화면 넘기기", "목록을 한 번 넘깁니다", Input.DIRECTION) { JSONObject().put("action", "scroll").put("direction", it) },
        Template("뒤로가기", "시스템 뒤로", Input.NONE) { JSONObject().put("action", "back") },
        Template("홈으로", "홈 화면으로", Input.NONE) { JSONObject().put("action", "home") },
        Template("스크린샷", "실행 기록에 화면을 남깁니다", Input.NONE) { JSONObject().put("action", "screenshot") },
    )

    private data class AppEntry(val label: String, val pkg: String)

    private fun launchableApps(): List<AppEntry> = runCatching {
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        packageManager.queryIntentActivities(intent, 0)
            .map { AppEntry(it.loadLabel(packageManager).toString(), it.activityInfo.packageName) }
            .distinctBy { it.pkg }.sortedBy { it.label }
    }.onFailure { SrLog.e(TAG, "앱 목록 읽기 실패", it) }.getOrDefault(emptyList())

    @OptIn(ExperimentalMaterial3Api::class)
    @Composable
    private fun AddStepSheet(onDismiss: () -> Unit, onAdd: (JSONObject) -> Unit) {
        var picked by remember { mutableStateOf<Template?>(null) }
        ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
            Column(
                Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp).padding(bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                val t = picked
                if (t == null) {
                    Text("단계 추가", style = MaterialTheme.typography.titleLarge)
                    templates.forEach { tpl ->
                        Card(Modifier.fillMaxWidth()) {
                            Column(
                                Modifier.fillMaxWidth().clickable {
                                    if (tpl.input == Input.NONE) onAdd(tpl.build("")) else picked = tpl
                                }.padding(horizontal = 16.dp, vertical = 12.dp),
                            ) {
                                Text(tpl.title, style = MaterialTheme.typography.titleMedium)
                                Hint(tpl.desc)
                            }
                        }
                    }
                } else {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        IconButton(onClick = { picked = null }) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "템플릿 목록") }
                        Text(t.title, style = MaterialTheme.typography.titleLarge)
                    }
                    Hint(t.desc)
                    TemplateInput(t, onAdd)
                }
            }
        }
    }

    @Composable
    private fun TemplateInput(t: Template, onAdd: (JSONObject) -> Unit) {
        when (t.input) {
            Input.TEXT, Input.SECONDS, Input.URL -> {
                var v by remember { mutableStateOf(if (t.input == Input.SECONDS) "2" else "") }
                OutlinedTextField(
                    v, { v = it }, Modifier.fillMaxWidth(), label = { Text(t.inputLabel) }, singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = when (t.input) {
                        Input.SECONDS -> KeyboardType.Decimal
                        Input.URL -> KeyboardType.Uri
                        else -> KeyboardType.Text
                    }),
                )
                val ok = when (t.input) {
                    Input.SECONDS -> (v.toDoubleOrNull() ?: 0.0) > 0
                    Input.URL -> v.trim().contains("://")
                    else -> v.split(',').any { it.isNotBlank() }
                }
                Button(onClick = { onAdd(t.build(v)) }, enabled = ok, modifier = Modifier.fillMaxWidth()) { Text("추가") }
            }
            Input.DIRECTION -> Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { onAdd(t.build("down")) }, modifier = Modifier.weight(1f)) { Text("아래로") }
                Button(onClick = { onAdd(t.build("up")) }, modifier = Modifier.weight(1f)) { Text("위로") }
            }
            Input.APP -> {
                val apps = remember { launchableApps() }
                var q by remember { mutableStateOf("") }
                OutlinedTextField(q, { q = it }, Modifier.fillMaxWidth(), label = { Text("앱 이름으로 찾기") }, singleLine = true)
                apps.filter { q.isBlank() || it.label.contains(q, ignoreCase = true) || it.pkg.contains(q, ignoreCase = true) }.take(40).forEach { a ->
                    Column(Modifier.fillMaxWidth().clickable { onAdd(t.build(a.pkg)) }.padding(vertical = 8.dp)) {
                        Text(a.label)
                        Hint(a.pkg)
                    }
                }
            }
            Input.NONE -> Unit
        }
    }

    // ── 레시피 설정 (위 막대 톱니 → 아래에서 올라오는 시트) ──

    @Composable
    private fun SettingsSheet() {
        val appSettings = remember { AppSettings.load(this) }
        val aiSettings = remember { AiSettings.load(this) }
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp).padding(bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("레시피 설정", style = MaterialTheme.typography.titleLarge)
            OutlinedTextField(name, { name = it; changed() }, Modifier.fillMaxWidth(), label = { Text("이름") }, singleLine = true)
            OutlinedTextField(goal, { goal = it; changed() }, Modifier.fillMaxWidth(), label = { Text("목표 (AI 복구가 참고)") })
            Hint("이름은 바로가기와 결과 알림({name})에 쓰입니다.")
            HorizontalDivider()
            Text("AI 복구", style = MaterialTheme.typography.titleSmall)
            ChoiceRow(
                listOf<Pair<AiMode?, String>>(null to "기본값(${aiSettings.mode.label})") + AiMode.entries.map { it to it.label },
                ai,
            ) { ai = it; changed() }
            Hint("자동: 글자 있는 화면은 로컬 먼저, 게임처럼 글자 없는 화면은 클라우드 먼저. 빠른 처리가 필요하면 클라우드만.")
            HorizontalDivider()
            Text("결과 알림 문구 (비우면 기본값)", style = MaterialTheme.typography.titleSmall)
            OutlinedTextField(success, { success = it; changed() }, Modifier.fillMaxWidth(), label = { Text("성공 (기본 ${appSettings.successText})") }, singleLine = true)
            OutlinedTextField(fail, { fail = it; changed() }, Modifier.fillMaxWidth(), label = { Text("실패 (기본 ${appSettings.failText})") }, singleLine = true)
            OutlinedTextField(stopped, { stopped = it; changed() }, Modifier.fillMaxWidth(), label = { Text("중단 (기본 ${appSettings.stoppedText})") }, singleLine = true)
            HorizontalDivider()
            Hint("id: $id · $fileInfo")
            Hint("고치면 바로 저장됩니다. 위 오른쪽 메뉴에서 편집 전으로 되돌리거나 이전 버전을 볼 수 있습니다.")
        }
    }

    // ── 상태 머신 탭 ──

    private class Optimized(val result: StateGraph.Result<JSONObject>, val fromRun: Boolean, val nodes: Int, val edges: Int)

    /**
     * 지금 단계들을 이 레시피의 상태 머신으로 줄여 본다.
     * 단계마다의 화면은 마지막 성공 실행 기준(없으면 녹화 때 화면). 그래프가 없으면 null
     */
    private fun computeOptimized(): Optimized? = runCatching {
        val g = StateGraphStore.load(this, id)
        if (g.edges.isEmpty()) return null
        val steps = RecipeParser.parse(currentJson().toString(), "편집 중 $id").steps
        val fromRun = PathStore.load(this, id, steps)
        val screens = fromRun ?: steps.map { (it as? Step.Tap)?.screen }
        Optimized(g.optimize(steps, screens), fromRun != null, g.nodes.size, g.edges.size)
    }.onFailure { SrLog.w(TAG, "경로 최적화 계산 실패: ${it.message}") }.getOrNull()

    /** 녹화 때 단계마다 저장한 화면(screen)으로 만든 임시 상태 머신. 실패하면 빈 그래프 */
    private fun recordedGraph(): StateGraph<JSONObject> = runCatching {
        val json = currentJson()
        val arr = json.optJSONArray("steps") ?: JSONArray()
        val steps = RecipeParser.parse(json.toString(), "편집 중 $id").steps
        val g = StateGraph<JSONObject>()
        g.record(steps, steps.map { (it as? Step.Tap)?.screen }, (0 until arr.length()).map { arr.optJSONObject(it) }, System.currentTimeMillis())
        SrLog.i(TAG, "임시 상태 머신 (녹화 화면): $id → 화면 ${g.nodes.size}개, 누르기 ${g.edges.size}개")
        g
    }.onFailure { SrLog.w(TAG, "임시 상태 머신 만들기 실패: ${it.message}") }.getOrElse { StateGraph() }

    /** [경로 최적화] 버튼과 미리보기 창 (단계 탭 위) */
    @Composable
    private fun OptimizeButton() {
        var shown by remember { mutableStateOf<Optimized?>(null) }
        OutlinedButton(onClick = {
            if (pending) saveNow()
            val o = computeOptimized()
            if (o == null) toast("아직 기록이 없습니다. 레시피를 한 번 성공적으로 실행하면 생깁니다.")
            else if (o.result.changes.isEmpty()) toast("더 짧은 경로가 없습니다 (화면 ${o.nodes}개, 이동 ${o.edges}개 기준)")
            shown = o?.takeIf { it.result.changes.isNotEmpty() }
            SrLog.i(TAG, "경로 최적화 계산: $id → ${o?.result?.changes?.size ?: "기록 없음"}개 구간")
        }, modifier = Modifier.fillMaxWidth()) { Text("경로 최적화") }

        val o = shown ?: return
        AlertDialog(
            onDismissRequest = { shown = null },
            title = { Text("${items.size}단계 → ${o.result.items.size}단계") },
            text = {
                Text(
                    o.result.changes.joinToString("\n") { "· ${it.first + 1}~${it.last + 1}단계 → ${it.path}" } +
                        "\n\n바뀐 뒤:\n" + o.result.items.joinToString("\n") { item ->
                            when (item) {
                                is StateGraph.Item.Keep -> "· " + describe(items[item.index].obj)
                                is StateGraph.Item.FromGraph -> "· " + describe(item.edge.step) + " (기록, ${item.edge.count}번 확인)"
                            }
                        } +
                        "\n\n탭 바꾸기·뒤로처럼 이동만 하는 누르기만 바꿉니다. " +
                        (if (o.fromRun) "마지막 성공 실행에서 본 화면 기준." else "녹화 때 화면 기준 (한 번 실행하면 더 정확).") +
                        " 적용하면 바로 저장되고, 메뉴에서 편집 전으로 되돌릴 수 있습니다."
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    shown = null
                    val before = items.size
                    val next = o.result.items.map { item ->
                        when (item) {
                            is StateGraph.Item.Keep -> items[item.index]
                            is StateGraph.Item.FromGraph -> Item(nextUid++, JSONObject(item.edge.step.toString()))
                        }
                    }
                    items.clear()
                    items.addAll(next)
                    changed()
                    saveNow()
                    SrLog.i(TAG, "경로 최적화 적용: $id $before → ${items.size}단계 (fromRun=${o.fromRun})")
                    toast("$before → ${items.size}단계로 바꿨습니다")
                }) { Text("적용") }
            },
            dismissButton = { TextButton(onClick = { shown = null }) { Text("취소") } },
        )
    }

    @Composable
    private fun GraphTab() {
        var graphVersion by remember { mutableIntStateOf(0) }
        var confirmClear by remember { mutableStateOf(false) }
        var listOpen by remember { mutableStateOf(false) }
        val stored = remember(graphVersion) { StateGraphStore.load(this, id) }
        // 아직 성공한 실행이 없으면 녹화 때 단계마다 저장한 화면으로 임시 그림을 만든다 (저장하지 않음)
        val g = if (stored.nodes.isNotEmpty()) stored else remember(version) { recordedGraph() }
        val provisional = stored.nodes.isEmpty()
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if (g.nodes.isEmpty()) {
                Hint("그릴 화면 정보가 없습니다. 녹화로 만든 레시피는 녹화 때 화면으로 바로 그려지고, 그 밖의 레시피는 한 번 성공하면 '어느 화면에서 무엇을 누르니 어느 화면'이 여기에 그려집니다 (AI가 찾은 단계는 빼고).")
                return@Column
            }
            if (provisional) Card(
                Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer),
            ) {
                Text(
                    "녹화 때 화면으로 그린 임시 그림입니다. 레시피가 한 번 성공하면 실제로 본 화면으로 확정되고 경로 최적화에 쓰입니다.",
                    Modifier.padding(12.dp),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                )
            }
            Text("화면 ${g.nodes.size}개 · 누르기 ${g.edges.size}개", style = MaterialTheme.typography.titleSmall)
            Legend()
            Card(Modifier.fillMaxWidth()) { GraphDiagram(g, Modifier.padding(vertical = 8.dp)) }
            Hint("굵은 테두리가 처음 기록된 화면입니다. 화살표가 굵을수록 여러 번 확인된 누르기입니다. 경로 최적화(단계 탭)는 실선(이동)만 지름길로 씁니다.")

            TextButton(onClick = { listOpen = !listOpen }) { Text(if (listOpen) "목록 접기" else "목록으로 보기") }
            if (listOpen) g.nodes.forEach { n ->
                val out = g.edges.filter { it.from == n.id }.sortedByDescending { it.count }
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(n.hint.name, style = MaterialTheme.typography.bodyMedium)
                    if (out.isEmpty()) Hint("   (여기서 나간 기록 없음)")
                    out.forEach { e ->
                        val to = g.nodes.firstOrNull { it.id == e.to }?.hint?.name ?: e.to
                        val date = java.text.SimpleDateFormat("MM-dd", java.util.Locale.KOREA).format(java.util.Date(e.last))
                        Hint("   '${e.sig}' → $to · ${if (g.isNav(e)) "이동" else "동작"} · ${e.count}번 · $date")
                    }
                }
            }
            if (!provisional) OutlinedButton(
                onClick = { confirmClear = true },
                modifier = Modifier.fillMaxWidth(),
                colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error),
            ) { Text("기록 지우기") }
            Hint("화면은 앱·액티비티·제목·선택된 탭으로만 구분합니다 (화면 안 글자는 저장 안 함). 누르기 기록은 최대 ${StateGraph.MAX_EDGES}개, 60일 넘게 안 쓰면 지웁니다.")
        }

        if (confirmClear) AlertDialog(
            onDismissRequest = { confirmClear = false },
            title = { Text("상태 머신 기록 지우기") },
            text = { Text("이 레시피의 화면·누르기 기록을 지웁니다. 다음 성공 실행부터 다시 쌓입니다.") },
            confirmButton = {
                TextButton(onClick = {
                    confirmClear = false
                    StateGraphStore.delete(this, id)
                    PathStore.delete(this, id)
                    SrLog.i(TAG, "상태 머신 기록 지움: $id")
                    graphVersion++
                }) { Text("지우기", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { confirmClear = false }) { Text("취소") } },
        )
    }

    @Composable
    private fun Legend() {
        val cs = MaterialTheme.colorScheme
        Row(horizontalArrangement = Arrangement.spacedBy(16.dp), verticalAlignment = Alignment.CenterVertically) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                androidx.compose.foundation.Canvas(Modifier.width(28.dp).heightIn(min = 4.dp)) {
                    drawLine(cs.primary, androidx.compose.ui.geometry.Offset(0f, size.height / 2), androidx.compose.ui.geometry.Offset(size.width, size.height / 2), 3.dp.toPx())
                }
                Text("이동 (탭·뒤로)", style = MaterialTheme.typography.bodySmall)
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                androidx.compose.foundation.Canvas(Modifier.width(28.dp).heightIn(min = 4.dp)) {
                    drawLine(
                        cs.tertiary, androidx.compose.ui.geometry.Offset(0f, size.height / 2), androidx.compose.ui.geometry.Offset(size.width, size.height / 2), 3.dp.toPx(),
                        pathEffect = androidx.compose.ui.graphics.PathEffect.dashPathEffect(floatArrayOf(10f, 7f)),
                    )
                }
                Text("동작 (버튼 등)", style = MaterialTheme.typography.bodySmall)
            }
        }
    }

    // ── JSON 탭 ──

    @Composable
    private fun JsonTab() {
        val start = remember { currentJson().toString(2) }
        var text by remember { mutableStateOf(start) }
        var error by remember { mutableStateOf<String?>(null) }
        // [적용] 줄은 위에 고정하고 JSON만 넘긴다 (길어도 버튼이 안 사라지게)
        Column(Modifier.fillMaxSize().padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Button(onClick = {
                    try {
                        val parsed = RecipeParser.parse(text, "JSON 탭")
                        require(parsed.id == id) { "id는 바꿀 수 없음 ($id → ${parsed.id})" }
                        loadFrom(JSONObject(text))
                        changed()
                        if (saveNow()) {
                            error = null
                            toast("JSON을 적용했습니다")
                        } else error = saveError
                    } catch (e: Exception) {
                        error = e.message ?: e.toString()
                    }
                }, enabled = text != start) { Text("적용") }
                TextButton(onClick = { text = start; error = null }, enabled = text != start) { Text("고친 것 버리기") }
            }
            error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
            OutlinedTextField(
                text,
                { text = it },
                Modifier.fillMaxWidth().weight(1f),
                textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
            )
        }
    }

    /**
     * 앱 실행 단계의 링크 칸. 넣으면 "링크 열기"(open)로 바뀌어 그 화면이 바로 열린다
     * (YouTube 재생목록처럼 이름 없는 카드를 눌러야 갈 수 있는 화면). 비우면 다시 앱 실행
     */
    @Composable
    private fun LinkField(o: JSONObject) {
        var url by remember { mutableStateOf(o.optString("url")) }
        OutlinedTextField(
            url,
            { value ->
                url = value
                val v = value.trim()
                if (v.isEmpty()) {
                    o.put("action", "launch")
                    o.remove("url")
                } else {
                    o.put("action", "open")
                    o.put("url", v)
                    o.remove("fresh")
                }
                changed()
            },
            Modifier.fillMaxWidth(),
            label = { Text("링크 (비우면 앱 첫 화면부터)") },
            placeholder = { Text("https://www.youtube.com/playlist?list=…") },
            singleLine = true,
        )
        Hint("앱에서 '공유 → 링크 복사'한 주소를 넣으면 그 화면이 바로 열립니다.")
    }

    /** 찾을 글자. textAny가 있거나 아무 글자 조건이 없으면 textAny("정확히 같음"), textContains만 있으면 그것("포함") */
    @Composable
    private fun TargetField(o: JSONObject) {
        val target = o.optJSONObject("target") ?: JSONObject().also { o.put("target", it) }
        val field = if (target.has("textAny") || !target.has("textContains")) "textAny" else "textContains"
        val initial = when (val v = target.opt(field)) {
            is JSONArray -> (0 until v.length()).joinToString(", ") { v.getString(it) }
            is String -> v
            else -> ""
        }
        var text by remember { mutableStateOf(initial) }
        OutlinedTextField(
            text,
            { value ->
                text = value
                val list = value.split(',').map { it.trim() }.filter { it.isNotEmpty() }
                if (list.isEmpty()) target.remove(field) else target.put(field, JSONArray(list))
                changed()
            },
            Modifier.fillMaxWidth(),
            label = { Text(if (field == "textAny") "찾을 글자 (정확히 같음, 쉼표로 여러 개)" else "찾을 글자 (포함, 쉼표로 여러 개)") },
            singleLine = true,
        )
        val extra = buildList {
            target.optString("resourceId").takeIf { it.isNotBlank() }?.let { add("id=${it.substringAfter(":id/")}") }
            target.optString("className").takeIf { it.isNotBlank() }?.let { add("종류=$it") }
            if (target.optInt("index") > 0) add("${target.optInt("index") + 1}번째")
        }
        if (extra.isNotEmpty()) Hint("다른 조건(그대로 유지): ${extra.joinToString()}")
    }

    @Composable
    private fun NumberField(label: String, o: JSONObject, key: String) {
        var text by remember { mutableStateOf(o.optLong(key).toString()) }
        OutlinedTextField(
            text,
            { value ->
                text = value.filter(Char::isDigit)
                text.toLongOrNull()?.let { o.put(key, it); changed() }
            },
            Modifier.fillMaxWidth(),
            label = { Text(label) },
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
        )
    }

    // ── 단계 설명 ──

    private fun describe(o: JSONObject, withFlags: Boolean = true): String = when (o.optString("action")) {
        "launch" -> "앱 실행: ${appLabel(o.optString("package"))}" + if (o.optBoolean("fresh", true)) "" else " (이어서)"
        "open" -> "링크 열기: " + (o.optString("package").takeIf { it.isNotBlank() }?.let { appLabel(it) + " " } ?: "") + o.optString("url")
        "tap" -> "누르기: ${targetText(o)}" + (if (withFlags && o.optBoolean("optional")) " (없으면 건너뜀)" else "") + (if (withFlags && o.optBoolean("scroll")) " (넘기며 찾기)" else "")
        "verify" -> "확인: ${targetText(o)} 보이면 성공"
        "wait" -> "기다리기 ${o.optLong("ms") / 1000.0}초"
        "scroll" -> "화면 넘기기 " + if (o.optString("direction") == "up") "위로" else "아래로"
        "ifSeen" -> "조건: ${targetText(o)} 보이면 아래 ${o.optJSONArray("steps")?.length() ?: 0}단계"
        "waitAppUpdated" -> "업데이트 설치 끝날 때까지 기다리기: ${appLabel(o.optString("package"))}"
        "back" -> "뒤로가기"
        "home" -> "홈으로"
        "screenshot" -> "스크린샷"
        else -> o.optString("action")
    }

    private fun targetText(o: JSONObject): String {
        val t = o.optJSONObject("target") ?: return "(조건 없음)"
        fun list(k: String): List<String> = when (val v = t.opt(k)) {
            is JSONArray -> (0 until v.length()).map { v.getString(it) }
            is String -> listOf(v)
            else -> emptyList()
        }
        val any = list("textAny")
        val contains = list("textContains")
        return when {
            any.isNotEmpty() -> any.joinToString(" / ") { "'$it'" }
            contains.isNotEmpty() -> contains.joinToString(" / ") { "'…$it…'" }
            t.optString("resourceId").isNotBlank() -> "id ${t.optString("resourceId").substringAfter(":id/")}"
            t.optString("className").isNotBlank() -> t.optString("className")
            else -> "(조건 없음)"
        }
    }

    private fun appLabel(pkg: String): String = runCatching {
        packageManager.getApplicationLabel(packageManager.getApplicationInfo(pkg, 0)).toString() + " ($pkg)"
    }.getOrDefault(pkg)
}
