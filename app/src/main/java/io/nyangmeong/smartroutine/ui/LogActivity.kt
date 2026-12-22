package io.nyangmeong.smartroutine.ui

import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.nyangmeong.smartroutine.SrLog
import io.nyangmeong.smartroutine.recipe.RecipeRepository
import io.nyangmeong.smartroutine.runner.RunStorage
import java.io.File
import java.text.SimpleDateFormat
import java.util.Locale

/**
 * 실행 기록 보기: files/runs/의 기록 파일(<시각>_<레시피 id>.txt)을 최근 것부터 보여 주고,
 * 누르면 내용과 같은 이름의 결과 스크린샷(.jpg, 예전 기록은 .png)을 보여 준다.
 * AI에게 보낸 질문 기록(…_gemma_r1.txt 등)은 '결과:' 줄이 없어서 따로 거른다.
 */
class LogActivity : ComponentActivity() {
    companion object {
        private const val TAG = "Logs"
        fun intent(context: Context) = Intent(context, LogActivity::class.java)
        private val NAME = Regex("""^(\d{8}_\d{6})_(.+)\.txt$""")
    }

    private enum class Kind { SUCCESS, FAILED, STOPPED, AI }

    private class Entry(val file: File, val at: String, val title: String, val kind: Kind, val result: String)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        SrLog.i(TAG, "열기")
        setContent { AppTheme { Screen() } }
    }

    private fun load(): List<Entry> {
        val dir = getExternalFilesDir(null)?.let { File(it, "runs") }
        if (dir == null) {
            SrLog.e(TAG, "외부 저장소를 쓸 수 없음")
            Toast.makeText(this, "기록 폴더를 열 수 없습니다", Toast.LENGTH_LONG).show()
            return emptyList()
        }
        RunStorage.pruneRuns(dir, System.currentTimeMillis())
        val names = runCatching { RecipeRepository.loadAll(this).recipes.associate { it.id to it.name } }
            .onFailure { SrLog.w(TAG, "레시피 이름 읽기 실패: ${it.message}") }.getOrDefault(emptyMap())
        val inFmt = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)
        val outFmt = SimpleDateFormat("MM-dd HH:mm:ss", Locale.KOREA)
        return (dir.listFiles { f -> f.name.endsWith(".txt") } ?: emptyArray())
            .sortedByDescending { it.name }
            .mapNotNull { f ->
                val m = NAME.find(f.name) ?: return@mapNotNull null
                val (ts, rest) = m.destructured
                val at = runCatching { outFmt.format(inFmt.parse(ts)!!) }.getOrDefault(ts)
                val id = names.keys.filter { rest == it || rest.startsWith(it + "_") }.maxByOrNull { it.length }
                val title = id?.let { names[it] + if (rest != it) " · " + rest.removePrefix(it + "_") else "" } ?: rest
                val last = runCatching { tail(f) }.getOrDefault("")
                val result = last.lineSequence().lastOrNull { "결과: " in it }?.substringAfter("결과: ")
                val kind = when {
                    result == null -> Kind.AI
                    result.startsWith("성공") -> Kind.SUCCESS
                    result.startsWith("중단") || result.startsWith("중지") -> Kind.STOPPED
                    else -> Kind.FAILED
                }
                Entry(f, at, title, kind, result ?: "AI 질문 기록")
            }
    }

    /** 파일 끝 2KB (결과 줄만 보면 되므로) */
    private fun tail(f: File): String = f.inputStream().use { s ->
        val skip = (f.length() - 2048).coerceAtLeast(0)
        s.skip(skip)
        s.readBytes().toString(Charsets.UTF_8)
    }

    @OptIn(ExperimentalMaterial3Api::class)
    @Composable
    private fun Screen() {
        val all = remember { load() }
        var showAi by remember { mutableStateOf(false) }
        var open by remember { mutableStateOf<Entry?>(null) }
        val cur = open
        BackHandler(enabled = cur != null) { open = null }

        Scaffold(topBar = {
            TopAppBar(
                title = { Text(cur?.title ?: "실행 기록") },
                navigationIcon = {
                    IconButton(onClick = { if (cur != null) open = null else finish() }) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "뒤로")
                    }
                },
            )
        }) { pad ->
            if (cur != null) Detail(cur, Modifier.padding(pad))
            else LazyColumn(
                Modifier.padding(pad).fillMaxSize().padding(horizontal = 16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                item {
                    Row(Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(selected = showAi, onClick = { showAi = !showAi }, label = { Text("AI 질문 기록도 보기") })
                    }
                }
                val shown = all.filter { showAi || it.kind != Kind.AI }
                if (shown.isEmpty()) item { Hint("아직 기록이 없습니다. 레시피를 실행하면 여기에 남습니다.") }
                items(shown, key = { it.file.name }) { e ->
                    Card(Modifier.fillMaxWidth().clickable {
                        SrLog.i(TAG, "보기: ${e.file.name}")
                        open = e
                    }) {
                        Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                            KindIcon(e.kind)
                            Column(Modifier.weight(1f).padding(start = 12.dp)) {
                                Text(e.title, style = MaterialTheme.typography.titleSmall)
                                Text("${e.at} · ${e.result}", style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2)
                            }
                        }
                    }
                }
                item { Hint("기록은 ${RunStorage.RUNS_KEEP_DAYS}일 동안, 최근 ${RunStorage.RUNS_MAX}개까지 남습니다. 위치: Android/data/io.nyangmeong.smartroutine/files/runs") }
            }
        }
    }

    @Composable
    private fun KindIcon(k: Kind) {
        val (icon, tint, desc) = when (k) {
            Kind.SUCCESS -> Triple(Icons.Filled.CheckCircle, MaterialTheme.colorScheme.primary, "성공")
            Kind.FAILED -> Triple(Icons.Filled.Warning, MaterialTheme.colorScheme.error, "실패")
            Kind.STOPPED -> Triple(Icons.Filled.Warning, MaterialTheme.colorScheme.onSurfaceVariant, "중단")
            Kind.AI -> Triple(Icons.Filled.Info, MaterialTheme.colorScheme.tertiary, "AI")
        }
        Icon(icon, contentDescription = desc, tint = tint, modifier = Modifier.size(20.dp))
    }

    @Composable
    private fun Detail(e: Entry, modifier: Modifier) {
        val text = remember(e) {
            runCatching { e.file.readText() }.getOrElse {
                SrLog.e(TAG, "읽기 실패: ${e.file}", it)
                "읽기 실패: ${it.message}"
            }
        }
        val png = remember(e) {
            val base = e.file.name.removeSuffix(".txt")
            listOf(".jpg", ".png").map { File(e.file.parentFile, base + it) }.firstOrNull { it.exists() }
                ?.let { f -> runCatching { BitmapFactory.decodeFile(f.path)?.asImageBitmap() }.getOrNull() }
        }
        Column(
            modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text("${e.at} · ${e.result}", style = MaterialTheme.typography.bodyMedium)
            Card(Modifier.fillMaxWidth()) {
                Text(
                    text,
                    Modifier.horizontalScroll(rememberScrollState()).padding(12.dp),
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp,
                    lineHeight = 15.sp,
                )
            }
            if (png != null) {
                Text("끝났을 때 화면", style = MaterialTheme.typography.titleSmall)
                Card(Modifier.fillMaxWidth(0.7f).align(Alignment.CenterHorizontally)) {
                    Image(png, contentDescription = "끝났을 때 화면", Modifier.fillMaxWidth(), contentScale = ContentScale.FillWidth)
                }
            }
            Hint(e.file.name)
        }
    }
}
