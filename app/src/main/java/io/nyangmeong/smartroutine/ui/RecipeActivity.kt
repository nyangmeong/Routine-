package io.nyangmeong.smartroutine.ui

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.unit.dp
import io.nyangmeong.smartroutine.SrLog
import io.nyangmeong.smartroutine.ai.AiSettings
import io.nyangmeong.smartroutine.recipe.AiMode
import io.nyangmeong.smartroutine.recipe.RecipeRepository
import io.nyangmeong.smartroutine.runner.RecipeRunner
import io.nyangmeong.smartroutine.service.RoutineAccessibilityService
import io.nyangmeong.smartroutine.settings.AppSettings
import org.json.JSONArray
import org.json.JSONObject

/**
 * 레시피 하나를 보고 고치는 화면: 이름·목표, 단계(순서 바꾸기·지우기·찾을 글자·선택 여부·대기 시간),
 * 이 레시피만의 설정(AI 방식, 결과 알림 문구, 제한 시간), 실행, 삭제.
 * 비워 둔 설정은 앱 기본값(메인 화면)을 따른다.
 *
 * 원본 JSON 객체를 그대로 고쳐서 저장하므로 화면에 없는 필드(녹화 메모 _note, timeoutMs 등)는 그대로 남는다.
 */
class RecipeActivity : ComponentActivity() {
    companion object {
        private const val TAG = "RecipeEdit"
        private const val EXTRA_ID = "id"

        fun intent(context: Context, id: String) = Intent(context, RecipeActivity::class.java).putExtra(EXTRA_ID, id)
    }

    /** 단계 하나. [uid]는 순서를 바꿔도 입력 칸 상태가 따라가게 하는 열쇠 */
    private class Item(val uid: Int, val obj: JSONObject)

    private lateinit var id: String
    private var root = JSONObject()
    private var builtIn = false
    private var hasUserFile = false
    private var fileInfo = ""
    private val items = mutableStateListOf<Item>()
    private var nextUid = 0

    /** 단계 안 내용을 고쳤을 때 설명 줄을 다시 그리게 하는 숫자 */
    private var version by mutableIntStateOf(0)
    private var dirty by mutableStateOf(false)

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
        root = JSONObject(src.json)
        builtIn = RecipeRepository.isBuiltIn(this, id)
        hasUserFile = src.userFile != null
        fileInfo = src.userFile?.absolutePath?.let { "파일: $it" + if (builtIn) " (내장 레시피를 덮어씀)" else "" }
            ?: "앱 내장 레시피 (저장하면 사용자 폴더에 복사본을 만들어 덮어씀)"
        val steps = root.optJSONArray("steps") ?: JSONArray()
        for (i in 0 until steps.length()) items += Item(nextUid++, steps.getJSONObject(i))
        SrLog.i(TAG, "열기: $id (${items.size}단계, builtIn=$builtIn)")
        setContent {
            MaterialTheme {
                Surface(Modifier.fillMaxSize()) { Screen() }
            }
        }
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_LONG).show()

    private fun changed() {
        version++
        dirty = true
    }

    // ── 저장·실행·삭제 ──

    private fun save(name: String, goal: String, ai: AiMode?, notify: Triple<String, String, String>, maxRunSec: String): Boolean {
        val json = try {
            val o = JSONObject(root.toString())
            o.put("name", name.trim().ifEmpty { id })
            if (goal.isBlank()) o.remove("goal") else o.put("goal", goal.trim())
            if (ai == null) o.remove("ai") else o.put("ai", ai.key)
            val (s, f, st) = notify
            if (s.isBlank() && f.isBlank() && st.isBlank()) o.remove("notify")
            else o.put("notify", JSONObject().apply {
                if (s.isNotBlank()) put("success", s.trim())
                if (f.isNotBlank()) put("fail", f.trim())
                if (st.isNotBlank()) put("stopped", st.trim())
            })
            if (maxRunSec.isBlank()) o.remove("maxRunSec")
            else o.put("maxRunSec", maxRunSec.trim().toIntOrNull()?.takeIf { it >= 10 } ?: error("제한 시간은 10 이상의 숫자(초)"))
            o.put("steps", JSONArray().apply { items.forEach { put(it.obj) } })
            o.toString(2)
        } catch (e: Exception) {
            toast("저장 실패: ${e.message}")
            return false
        }
        return try {
            val file = RecipeRepository.save(this, id, json)
            root = JSONObject(json)
            dirty = false
            hasUserFile = true
            fileInfo = "파일: ${file.absolutePath}" + if (builtIn) " (내장 레시피를 덮어씀)" else ""
            SrLog.i(TAG, "저장: $id → $file")
            toast("저장했습니다 (이전 파일은 recipes/backup/)")
            true
        } catch (e: Exception) {
            SrLog.e(TAG, "저장 실패: $id", e)
            toast("저장 실패: ${e.message}")
            false
        }
    }

    private fun run() {
        val service = RoutineAccessibilityService.instance
        val recipe = RecipeRepository.find(this, id)
        when {
            service == null -> toast("먼저 접근성 서비스를 켜 주세요.")
            recipe == null -> toast("레시피를 읽지 못했습니다 (형식 오류는 메인 화면에 표시)")
            !RecipeRunner.start(service, recipe, source = "recipe_screen") -> toast("이미 다른 레시피가 실행 중이거나 녹화 중입니다.")
            else -> toast("${recipe.name} 실행" + if (dirty) " (저장 안 한 변경은 반영 안 됨)" else "")
        }
    }

    private fun delete() {
        try {
            val result = RecipeRepository.delete(this, id)
            toast("삭제했습니다: $result")
            finish()
        } catch (e: Exception) {
            SrLog.e(TAG, "삭제 실패: $id", e)
            toast("삭제 실패: ${e.message}")
        }
    }

    // ── 화면 ──

    @Composable
    private fun Screen() {
        val appSettings = remember { AppSettings.load(this) }
        val aiSettings = remember { AiSettings.load(this) }
        val notifyObj = root.optJSONObject("notify")
        var name by remember { mutableStateOf(root.optString("name", id)) }
        var goal by remember { mutableStateOf(root.optString("goal")) }
        var ai by remember { mutableStateOf(AiMode.of(root.optString("ai").ifBlank { null })) }
        var success by remember { mutableStateOf(notifyObj?.optString("success").orEmpty()) }
        var fail by remember { mutableStateOf(notifyObj?.optString("fail").orEmpty()) }
        var stopped by remember { mutableStateOf(notifyObj?.optString("stopped").orEmpty()) }
        var maxRun by remember { mutableStateOf(if (root.has("maxRunSec")) root.optInt("maxRunSec").toString() else "") }
        var confirmDelete by remember { mutableStateOf(false) }
        var confirmLeave by remember { mutableStateOf(false) }
        val doSave = { save(name, goal, ai, Triple(success, fail, stopped), maxRun) }

        BackHandler(enabled = dirty) { confirmLeave = true }

        Column(
            Modifier.fillMaxSize().safeDrawingPadding().verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text("레시피 편집", style = MaterialTheme.typography.headlineSmall)
            Hint("id: $id · $fileInfo")

            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(name, { name = it; dirty = true }, Modifier.fillMaxWidth(), label = { Text("이름") }, singleLine = true)
                    OutlinedTextField(goal, { goal = it; dirty = true }, Modifier.fillMaxWidth(), label = { Text("목표 (AI 복구가 참고)") })
                    Hint("이름은 바로가기와 결과 알림({name})에 쓰입니다. 바로가기는 저장하면 바뀝니다.")
                }
            }

            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("단계 (${items.size})", style = MaterialTheme.typography.titleMedium)
                    Hint("단계를 더하려면 녹화로 새로 만들거나 JSON 파일을 고치세요.")
                    items.forEachIndexed { i, item -> key(item.uid) { StepCard(i, item) } }
                }
            }

            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("이 레시피 설정", style = MaterialTheme.typography.titleMedium)
                    Hint("비워 두거나 '기본값'이면 메인 화면의 설정을 따릅니다.")
                    Text("AI 복구", style = MaterialTheme.typography.titleSmall)
                    ChoiceRow(
                        listOf<Pair<AiMode?, String>>(null to "기본값(${aiSettings.mode.label})") +
                            AiMode.entries.map { it to it.label },
                        ai,
                    ) { ai = it; dirty = true }
                    Hint("자동: 글자 있는 화면은 로컬 먼저, 게임처럼 글자 없는 화면은 클라우드 먼저. 빠른 처리가 필요하면 클라우드만.")
                    Text("결과 알림 문구", style = MaterialTheme.typography.titleSmall)
                    OutlinedTextField(success, { success = it; dirty = true }, Modifier.fillMaxWidth(), label = { Text("성공 (비우면 ${appSettings.successText})") }, singleLine = true)
                    OutlinedTextField(fail, { fail = it; dirty = true }, Modifier.fillMaxWidth(), label = { Text("실패 (비우면 ${appSettings.failText})") }, singleLine = true)
                    OutlinedTextField(stopped, { stopped = it; dirty = true }, Modifier.fillMaxWidth(), label = { Text("중단 (비우면 ${appSettings.stoppedText})") }, singleLine = true)
                    OutlinedTextField(
                        maxRun, { maxRun = it.filter(Char::isDigit); dirty = true }, Modifier.fillMaxWidth(),
                        label = { Text("전체 제한 시간 (초, 비우면 ${appSettings.maxRunSec})") }, singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    )
                    Hint("이 시간을 넘기면 화면에 갇힌 것으로 보고 실패 처리합니다 (일시정지 시간 제외).")
                }
            }

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { doSave() }, enabled = dirty, modifier = Modifier.weight(1f)) { Text("저장") }
                OutlinedButton(onClick = { run() }, modifier = Modifier.weight(1f)) { Text("실행") }
            }
            OutlinedButton(
                onClick = { confirmDelete = true },
                modifier = Modifier.fillMaxWidth(),
                colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error),
            ) { Text(if (builtIn) "레시피 삭제 (내장이라 숨김)" else "레시피 삭제") }
        }

        if (confirmDelete) AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text("'${root.optString("name", id)}' 삭제") },
            text = {
                Text(
                    (if (hasUserFile) "파일은 recipes/backup/에 옮겨 두니 나중에 되살릴 수 있습니다. " else "") +
                        (if (builtIn) "내장 레시피는 목록에서 숨기고, 메인 화면에서 다시 보이게 할 수 있습니다. " else "") +
                        "모드 및 루틴에 이 바로가기를 넣어 두었다면 그 루틴은 동작하지 않게 됩니다."
                )
            },
            confirmButton = { TextButton(onClick = { confirmDelete = false; delete() }) { Text("삭제", color = MaterialTheme.colorScheme.error) } },
            dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text("취소") } },
        )

        if (confirmLeave) AlertDialog(
            onDismissRequest = { confirmLeave = false },
            title = { Text("저장하지 않은 변경") },
            text = { Text("고친 내용을 저장할까요?") },
            confirmButton = { TextButton(onClick = { confirmLeave = false; if (doSave()) finish() }) { Text("저장") } },
            dismissButton = { TextButton(onClick = { confirmLeave = false; finish() }) { Text("버리고 나가기") } },
        )
    }

    @Composable
    private fun StepCard(i: Int, item: Item) {
        val o = item.obj
        val action = o.optString("action")
        @Suppress("UNUSED_VARIABLE") val redraw = version // 단계 내용이 바뀌면 설명 줄을 다시 그림 (읽기만 해도 다시 그려짐)
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("${i + 1}. ${describe(o)}", Modifier.weight(1f), maxLines = 3)
                }
                o.optString("_note").ifBlank { o.optString("note") }.takeIf { it.isNotBlank() }?.let { Hint("메모: $it") }
                o.optJSONObject("screen")?.optString("name")?.takeIf { it.isNotBlank() }?.let { Hint("녹화 때 화면: $it") }

                when (action) {
                    "tap", "verify", "ifSeen" -> TargetField(o)
                    "wait" -> NumberField("대기 (ms)", o, "ms")
                }
                if (action == "tap") {
                    SwitchRow("없으면 건너뛰기", "가끔만 나오는 버튼이면 켜기 (못 찾아도 실패 아님, AI도 안 부름)", o.optBoolean("optional")) {
                        o.put("optional", it); changed()
                    }
                }
                if (action == "ifSeen") {
                    val inner = o.optJSONArray("steps") ?: JSONArray()
                    for (k in 0 until inner.length()) Hint("   ${i + 1}.${k + 1} ${describe(inner.getJSONObject(k))}")
                }

                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    val pad = PaddingValues(horizontal = 10.dp, vertical = 0.dp)
                    TextButton(onClick = { move(i, -1) }, enabled = i > 0, contentPadding = pad) { Text("▲ 위로") }
                    TextButton(onClick = { move(i, 1) }, enabled = i < items.size - 1, contentPadding = pad) { Text("▼ 아래로") }
                    TextButton(onClick = { items.removeAt(i); changed() }, contentPadding = pad) {
                        Text("지우기", color = MaterialTheme.colorScheme.error)
                    }
                }
            }
        }
    }

    private fun move(i: Int, d: Int) {
        val j = i + d
        if (j !in items.indices) return
        val a = items[i]
        items[i] = items[j]
        items[j] = a
        changed()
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

    private fun describe(o: JSONObject): String = when (o.optString("action")) {
        "launch" -> "앱 실행: ${appLabel(o.optString("package"))}" + if (o.optBoolean("fresh", true)) "" else " (이어서)"
        "tap" -> "누르기: ${targetText(o)}" + (if (o.optBoolean("optional")) " (없으면 건너뜀)" else "") + (if (o.optBoolean("scroll")) " (넘기며 찾기)" else "")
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
