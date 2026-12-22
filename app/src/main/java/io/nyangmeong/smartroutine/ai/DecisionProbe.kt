package io.nyangmeong.smartroutine.ai

import com.google.mlkit.genai.common.DownloadStatus
import com.google.mlkit.genai.common.FeatureStatus
import com.google.mlkit.genai.decision.DecisionMaking
import com.google.mlkit.genai.decision.Content
import com.google.mlkit.genai.decision.DecisionRequest
import com.google.mlkit.genai.decision.TextPart
import com.google.mlkit.genai.decision.ChoiceQuestion as MlChoice
import com.google.mediapipe.tasks.decision.ChoiceQuestion
import com.google.mediapipe.tasks.decision.DecisionMaker
import com.google.mediapipe.tasks.decision.DecisionMakerOptions
import io.nyangmeong.smartroutine.SrLog
import io.nyangmeong.smartroutine.runner.Notifier
import io.nyangmeong.smartroutine.runner.RunStorage
import io.nyangmeong.smartroutine.screen.ScreenReader
import io.nyangmeong.smartroutine.screen.UiElement
import io.nyangmeong.smartroutine.service.RoutineAccessibilityService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * 로컬 결정 모델 시험 (S25에서 쓸 수 있는지, 얼마나 빠르고 정확한지).
 *
 * smartroutine://aitest?backend=mlkit|mediapipe&delay=초&goal=목표
 * - delay 동안 다른 앱(예: 갤럭시 스토어 혜택 화면)을 앞에 띄워 둔다 → 접근성 서비스에서 부를 때 막히는지 확인
 * - 화면 요소 중 글자/설명이 있는 것을 선택지로 만들어 "목표를 위해 무엇을 누를까?"를 묻는다
 * - 결과(고른 요소, 상위 확률, 걸린 시간, 오류)를 로그·알림·runs/aitest_*.txt로 남긴다. 누르지는 않는다.
 *
 * 시험이 끝나면 결과에 따라 AI 복구 백엔드로 정리하고 이 파일은 지운다.
 */
object DecisionProbe {
    private const val TAG = "AiTest"
    const val MEDIAPIPE_MODEL = "embeddinggemma-2-text-270m.litertlm"

    /** ML Kit은 선택지 26개까지. 하나는 "none"에 쓴다 */
    private const val MLKIT_MAX = 25
    private const val MEDIAPIPE_MAX = 60

    private var mediaPipe: DecisionMaker? = null

    fun modelDir(service: RoutineAccessibilityService): File? = service.getExternalFilesDir("models")

    fun start(service: RoutineAccessibilityService, backend: String, delaySec: Int, goal: String) {
        service.scope.launch {
            val log = StringBuilder()
            fun note(s: String) {
                SrLog.i(TAG, s)
                log.append(s).append('\n')
            }
            note("시험 시작: backend=$backend, delay=${delaySec}s, goal='$goal'")
            delay(delaySec * 1000L)
            val snap = ScreenReader.snapshot(service)
            note("화면: ${snap.foregroundPackage}, 요소 ${snap.elements.size}개")
            val candidates = candidates(snap.elements)
            note("선택지 후보 ${candidates.size}개")
            val summary = try {
                when (backend) {
                    "mlkit" -> mlkit(service, goal, candidates.take(MLKIT_MAX), ::note)
                    "mediapipe" -> mediapipe(service, goal, candidates.take(MEDIAPIPE_MAX), ::note)
                    else -> "알 수 없는 backend '$backend' (mlkit 또는 mediapipe)"
                }
            } catch (e: Exception) {
                SrLog.e(TAG, "시험 오류", e)
                "오류: ${e.javaClass.simpleName}: ${e.message}" + (e.cause?.let { " / 원인: ${it.javaClass.simpleName}: ${it.message}" } ?: "")
            }
            note("결과: $summary")
            val f = RunStorage.saveText(service.applicationContext, "runs", "${RunStorage.timestamp()}_aitest_$backend.txt", log.toString())
            note("저장: ${f?.absolutePath}")
            Notifier.info(service.applicationContext, "AI 시험 ($backend)", summary)
        }
    }

    /** 글자나 설명이 있는 요소. 같은 라벨은 하나만 (WebView는 같은 글자가 여러 겹으로 나온다) */
    private fun candidates(elements: List<UiElement>): List<UiElement> {
        val seen = HashSet<String>()
        return elements.filter { e ->
            val label = label(e)
            label.isNotEmpty() && !e.bounds.isEmpty && seen.add(label)
        }
    }

    private fun label(e: UiElement): String = (e.text.ifBlank { e.desc }).trim().replace('\n', ' ').take(60)

    private fun describe(e: UiElement): String = buildString {
        append(e.className.substringAfterLast('.'))
        append(" '").append(label(e)).append('\'')
        if (e.clickable) append(" (누를 수 있음)")
    }

    private suspend fun mlkit(service: RoutineAccessibilityService, goal: String, cands: List<UiElement>, note: (String) -> Unit): String {
        val dm = DecisionMaking.getClient()
        try {
            var t = System.currentTimeMillis()
            val status = dm.checkStatus()
            note("ML Kit checkStatus=$status (${statusName(status)}), ${System.currentTimeMillis() - t}ms")
            when (status) {
                FeatureStatus.AVAILABLE -> Unit
                FeatureStatus.DOWNLOADABLE, FeatureStatus.DOWNLOADING -> {
                    note("모델 다운로드 시작")
                    dm.download().collect { s ->
                        when (s) {
                            is DownloadStatus.DownloadStarted -> note("다운로드 시작: ${s.bytesToDownload} bytes")
                            is DownloadStatus.DownloadCompleted -> note("다운로드 완료")
                            is DownloadStatus.DownloadFailed -> note("다운로드 실패: ${s.e.message}")
                            else -> Unit
                        }
                    }
                    val after = dm.checkStatus()
                    if (after != FeatureStatus.AVAILABLE) return "다운로드 후에도 사용 불가 (${statusName(after)})"
                }
                else -> return "이 기기에서 사용 불가 (${statusName(status)})"
            }
            t = System.currentTimeMillis()
            dm.warmup()
            note("warmup ${System.currentTimeMillis() - t}ms")
            val labels = cands.mapIndexed { i, e -> "e$i" to describe(e) }
            val state = "목표: $goal\n화면에 보이는 요소:\n" + labels.joinToString("\n") { "${it.first}: ${it.second}" }
            note("state ${state.length}자, 선택지 ${labels.size + 1}개")
            val options = labels.map { (l, d) -> MlChoice.Option(l, d) } + MlChoice.Option("none", "알맞은 요소가 없음")
            val request = DecisionRequest(Content(TextPart(state)), listOf(MlChoice("tap", "목표를 이루려면 지금 어느 요소를 눌러야 하나?", options)))
            var last: com.google.mlkit.genai.decision.ChoiceResult? = null
            repeat(3) { round ->
                t = System.currentTimeMillis()
                val c = dm.decide(request).choiceResult("tap") ?: return "응답에 tap 결과 없음"
                note("[${round + 1}회] ${System.currentTimeMillis() - t}ms, 선택=${c.selectedLabel}, confidence=${"%.2f".format(c.confidence)}, 상위=${top(c.probabilities, labels)}")
                last = c
            }
            val c = last!!
            val pick = labels.firstOrNull { it.first == c.selectedLabel }?.second ?: c.selectedLabel
            return "ML Kit 선택: $pick (confidence ${"%.2f".format(c.confidence)})"
        } finally {
            dm.close()
        }
    }

    private suspend fun mediapipe(service: RoutineAccessibilityService, goal: String, cands: List<UiElement>, note: (String) -> Unit): String {
        val model = modelDir(service)?.let { File(it, MEDIAPIPE_MODEL) }
        if (model == null || !model.exists()) return "모델 파일 없음: ${model?.absolutePath} (adb push로 넣어 주세요)"
        return withContext(Dispatchers.Default) {
            var t = System.currentTimeMillis()
            val dm = mediaPipe ?: DecisionMaker.createFromOptions(
                service.applicationContext,
                DecisionMakerOptions.Builder().setModelPath(model.absolutePath).setMaxNumTokens(512).build(),
            ).also { mediaPipe = it }
            note("MediaPipe 로드 ${System.currentTimeMillis() - t}ms (${model.length() / 1_000_000}MB)")
            val labels = cands.mapIndexed { i, e -> "e$i" to describe(e) }
            val q = ChoiceQuestion(labels.toMap() + ("none" to "알맞은 요소가 없음"))
            t = System.currentTimeMillis()
            dm.prewarm(q)
            note("prewarm(선택지 ${labels.size}개) ${System.currentTimeMillis() - t}ms")
            var last: com.google.mediapipe.tasks.decision.ChoiceResult? = null
            repeat(3) { round ->
                t = System.currentTimeMillis()
                val c = dm.evaluate(goal, q)
                note("[${round + 1}회] ${System.currentTimeMillis() - t}ms, 선택=${c.selectedKey}, confidence=${"%.2f".format(c.confidence)}, 상위=${top(c.probabilities, labels)}")
                last = c
            }
            val c = last!!
            val pick = labels.firstOrNull { it.first == c.selectedKey }?.second ?: c.selectedKey
            "MediaPipe 선택: $pick (confidence ${"%.2f".format(c.confidence)})"
        }
    }

    private fun top(p: Map<String, Float>, labels: List<Pair<String, String>>): String {
        val names = labels.toMap()
        return p.entries.sortedByDescending { it.value }.take(3)
            .joinToString(", ") { "${names[it.key] ?: it.key}=${"%.2f".format(it.value)}" }
    }

    private fun statusName(s: Int) = when (s) {
        FeatureStatus.AVAILABLE -> "AVAILABLE"
        FeatureStatus.DOWNLOADABLE -> "DOWNLOADABLE"
        FeatureStatus.DOWNLOADING -> "DOWNLOADING"
        FeatureStatus.UNAVAILABLE -> "UNAVAILABLE"
        else -> "?"
    }

}
