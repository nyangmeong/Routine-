package io.nyangmeong.smartroutine.ui

import androidx.compose.material.icons.Icons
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
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.nyangmeong.smartroutine.SrLog
import io.nyangmeong.smartroutine.recipe.RecipeRepository
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 휴지통: recipes/backup/의 백업을 보고 되살리거나 영구 삭제한다.
 * - 지운 레시피: 같은 id의 레시피가 지금 없는 백업
 * - 이전 버전: 지금 있는 레시피의 고치기 전 파일 (되살리면 지금 파일과 바꿔치기)
 * - 숨긴 내장 레시피: 다시 보이기
 * [EXTRA_ID]를 주면 그 레시피의 이전 버전만 보인다 (편집 화면 ⋮ → 이전 버전).
 * 백업은 [RecipeRepository.BACKUP_KEEP_DAYS]일·[RecipeRepository.BACKUP_MAX_BYTES]까지만 남는다.
 */
class TrashActivity : ComponentActivity() {
    companion object {
        private const val TAG = "Trash"
        private const val EXTRA_ID = "id"

        fun intent(context: Context, id: String? = null) =
            Intent(context, TrashActivity::class.java).apply { id?.let { putExtra(EXTRA_ID, it) } }
    }

    private var onlyId: String? = null
    private var version by mutableIntStateOf(0)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        onlyId = intent.getStringExtra(EXTRA_ID)
        SrLog.i(TAG, "열기: ${onlyId ?: "전체"}")
        setContent { AppTheme { Screen() } }
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_LONG).show()

    private fun restore(b: RecipeRepository.Backup) {
        try {
            RecipeRepository.restoreBackup(this, b.file)
            toast(if (b.deleted) "'${b.name}'을(를) 되살렸습니다" else "'${b.name}'을(를) ${fmt(b.at)} 버전으로 바꿨습니다 (지금 파일은 이전 버전으로)")
        } catch (e: Exception) {
            SrLog.e(TAG, "되살리기 실패: ${b.file.name}", e)
            toast("되살리기 실패: ${e.message}")
        }
        version++
    }

    private fun fmt(t: Long) = SimpleDateFormat("MM-dd HH:mm", Locale.KOREA).format(Date(t))

    @OptIn(ExperimentalMaterial3Api::class)
    @Composable
    private fun Screen() {
        val v = version
        val all = remember(v) { RecipeRepository.listBackups(this).filter { onlyId == null || it.id == onlyId } }
        val hidden = remember(v) { if (onlyId == null) RecipeRepository.loadAll(this).hidden else emptyList() }
        var confirm by remember { mutableStateOf<Pair<String, List<RecipeRepository.Backup>>?>(null) }
        val deleted = all.filter { it.deleted }
        val versions = all.filter { !it.deleted }

        Scaffold(topBar = {
            TopAppBar(
                title = { Text(if (onlyId == null) "휴지통" else "이전 버전") },
                navigationIcon = { IconButton(onClick = { finish() }) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "뒤로") } },
            )
        }) { pad ->
            Column(
                Modifier.padding(pad).fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Hint("백업은 ${RecipeRepository.BACKUP_KEEP_DAYS}일 동안, 모두 합쳐 ${RecipeRepository.BACKUP_MAX_BYTES / 1024 / 1024}MB까지 남고 오래된 것부터 지워집니다.")

                if (onlyId == null) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("지운 레시피", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                        if (deleted.isNotEmpty()) TextButton(onClick = { confirm = "지운 레시피 모두 영구 삭제" to deleted }) {
                            Text("비우기", color = MaterialTheme.colorScheme.error)
                        }
                    }
                    if (deleted.isEmpty()) Hint("없음")
                    // 같은 레시피를 여러 번 지웠으면 가장 최근 것만 위에, 나머지는 그 아래 작게
                    deleted.groupBy { it.id }.values.forEach { group -> BackupCard(group.first(), group.drop(1)) { confirm = it } }

                    if (hidden.isNotEmpty()) {
                        Text("숨긴 내장 레시피", style = MaterialTheme.typography.titleMedium)
                        hidden.forEach { id ->
                            Card(Modifier.fillMaxWidth()) {
                                Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                                    Text(id, Modifier.weight(1f))
                                    OutlinedButton(onClick = {
                                        RecipeRepository.unhide(this@TrashActivity, id)
                                        toast("'$id'을(를) 다시 보이게 했습니다")
                                        version++
                                    }) { Text("다시 보이기") }
                                }
                            }
                        }
                    }
                }

                Text(
                    "이전 버전",
                    style = MaterialTheme.typography.titleMedium,
                )
                Hint("고치기 전 파일입니다. 되살리면 지금 레시피와 바꿔치기되고, 지금 것은 이전 버전으로 남습니다.")
                if (versions.isEmpty()) Hint("없음")
                versions.forEach { BackupCard(it, emptyList()) { confirm = it } }
            }
        }

        confirm?.let { (title, files) ->
            AlertDialog(
                onDismissRequest = { confirm = null },
                title = { Text("$title") },
                text = { Text("되살릴 수 없습니다.") },
                confirmButton = {
                    TextButton(onClick = {
                        confirm = null
                        val n = runCatching { RecipeRepository.deleteBackups(this@TrashActivity, files.map { it.file }) }
                            .onFailure { SrLog.e(TAG, "영구 삭제 중 화면 모델 정리 실패", it) }
                        toast(n.fold({ "${it}개를 지웠습니다" }, { "지웠지만 화면 모델 정리에 실패: ${it.message}" }))
                        version++
                    }) { Text("영구 삭제", color = MaterialTheme.colorScheme.error) }
                },
                dismissButton = { TextButton(onClick = { confirm = null }) { Text("취소") } },
            )
        }
    }

    @Composable
    private fun BackupCard(
        b: RecipeRepository.Backup,
        older: List<RecipeRepository.Backup>,
        askDelete: (Pair<String, List<RecipeRepository.Backup>>) -> Unit,
    ) {
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(b.name, style = MaterialTheme.typography.titleSmall)
                Text("전이 ${b.transitions}개 · ${fmt(b.at)} · ${b.id}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (older.isNotEmpty()) Hint("그 전 백업 ${older.size}개 (${older.joinToString { fmt(it.at) }})")
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { restore(b) }) { Text(if (b.deleted) "되살리기" else "이 버전으로") }
                    TextButton(onClick = { askDelete("'${b.name}' ${if (older.isEmpty()) "" else "백업 ${older.size + 1}개 "}영구 삭제" to listOf(b) + older) }) {
                        Text("영구 삭제", color = MaterialTheme.colorScheme.error)
                    }
                }
            }
        }
    }
}
