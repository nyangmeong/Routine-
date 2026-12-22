package io.nyangmeong.smartroutine.ai

import io.nyangmeong.smartroutine.SrLog
import io.nyangmeong.smartroutine.runner.Notifier
import io.nyangmeong.smartroutine.runner.RunStorage
import io.nyangmeong.smartroutine.screen.ScreenReader
import io.nyangmeong.smartroutine.service.RoutineAccessibilityService
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * 결정 모델 시험 도구 (QA용). 누르지 않고 고른 결과만 기록한다.
 *
 * smartroutine://aitest?backend=local|cloud&delay=초&goal=찾을 글자
 * smartroutine://aitest?backend=gemma&mode=text|vision|obstacle&goal=찾을 글자
 *   text: 접근성 요소 목록으로 상황+요소 판단, vision: 스크린샷 칸 번호 고르기(정답은 접근성 위치로 채점),
 *   obstacle: 동의 팝업이 가로막은 가상의 요소 목록으로 판단
 * 화면의 글자 있는 요소 중 [goal]에 맞는 것을 고르게 하고, 확률·걸린 시간을 로그·알림·runs 폴더의 aitest 파일로 남긴다.
 */
object DecisionProbe {
    private const val TAG = "AiTest"

    fun start(service: RoutineAccessibilityService, backend: String, delaySec: Int, goal: String, mode: String = "text") {
        service.scope.launch {
            val log = StringBuilder()
            fun note(s: String) {
                SrLog.i(TAG, s)
                log.append(s).append('\n')
            }
            note("시험 시작: backend=$backend, delay=${delaySec}s, goal='$goal'")
            delay(delaySec * 1000L)
            val snap = ScreenReader.snapshot(service)
            val seen = HashSet<String>()
            val cands = snap.elements.filter { e ->
                val l = e.text.ifBlank { e.desc }.trim()
                l.isNotEmpty() && !e.bounds.isEmpty && seen.add(l)
            }.take(60)
            val choices = cands.map { Choice("e${it.index}", it.className.substringAfterLast('.') + " '" + it.text.ifBlank { it.desc }.trim().take(60) + "'") }
            val names = choices.associate { it.key to it.description }
            note("화면: ${snap.foregroundPackage}, 선택지 ${choices.size}개")
            if (backend == "gemma") {
                val summary = try {
                    gemma(service, mode, goal, snap, cands, ::note)
                } catch (e: Throwable) {
                    SrLog.e(TAG, "Gemma 시험 오류", e)
                    "오류: ${e.javaClass.simpleName}: ${e.message}"
                }
                note("결과: $summary")
                RunStorage.saveText(service.applicationContext, "runs", "${RunStorage.timestamp()}_aitest_gemma_$mode.txt", log.toString())
                Notifier.info(service.applicationContext, "AI 시험 (gemma $mode)", summary)
                return@launch
            }
            val summary = try {
                val t = System.currentTimeMillis()
                val a = when (backend) {
                    "cloud" -> CloudDecider.decide(
                        AiSettings.load(service), "화면 요소 목록:\n" + choices.joinToString("\n") { "${it.key}: ${it.description}" }, null,
                        listOf(CloudDecider.Question("tap", "'$goal'에 해당하는 요소는?", choices + Choice("none", "없음"))),
                    ).getValue("tap")
                    else -> throw AiException("backend는 gemma 또는 cloud")
                }
                note("${System.currentTimeMillis() - t}ms, 상위: ${a.top(3, names)}")
                "${names[a.selected] ?: a.selected} (확률 ${"%.2f".format(a.probability)})"
            } catch (e: Exception) {
                SrLog.e(TAG, "시험 오류", e)
                "오류: ${e.message}"
            }
            note("결과: $summary")
            RunStorage.saveText(service.applicationContext, "runs", "${RunStorage.timestamp()}_aitest_$backend.txt", log.toString())
            Notifier.info(service.applicationContext, "AI 시험 ($backend)", summary)
        }
    }

    private const val ACTION_PATTERN = "(target|obstacle) e[0-9]+|scroll|back|wait|give_up"
    private val ANSWER = Regex("(target|obstacle)\\s+(e\\d+)|\\b(scroll|back|wait|give_up)\\b")

    private suspend fun gemma(
        service: RoutineAccessibilityService, mode: String, goal: String,
        snap: io.nyangmeong.smartroutine.screen.ScreenSnapshot,
        cands: List<io.nyangmeong.smartroutine.screen.UiElement>, note: (String) -> Unit,
    ): String {
        val ctx = service.applicationContext
        if (!GemmaLocal.isReady(ctx)) return "Gemma 모델 파일 없음 (files/models/${GemmaLocal.MODEL_FILE})"
        when (mode) {
            "text", "obstacle" -> {
                val list = if (mode == "obstacle") OBSTACLE_SCREEN else cands.joinToString("\n") { e ->
                    val y = e.bounds.centerY()
                    "e${e.index}: ${e.className.substringAfterLast('.')} '${e.text.ifBlank { e.desc }.trim().take(60)}'" +
                        (if (e.clickable) " (누를 수 있음)" else "") + (if (y < 500) ", 위쪽" else if (y > 1900) ", 아래쪽" else ", 가운데")
                }
                val prompt = """
                    너는 휴대폰 자동화 도우미다. 레시피의 지금 단계는 '$goal' 을(를) 누르는 것인데, 그 글자를 화면에서 찾지 못했다.
                    현재 화면 요소:
                    $list

                    지금 할 행동을 아래 형식 중 하나로, 한 줄로만 답하라.
                    target e번호   ← 찾던 것과 같은 역할의 요소가 화면에 있음
                    obstacle e번호 ← 팝업·동의·안내가 가로막고 있음. 닫거나 확인·동의할 요소
                    scroll | back | wait | give_up
                """.trimIndent()
                note("프롬프트 ${prompt.length}자")
                // 두 단계: (1) 누를 요소 번호만 (2) 그 요소가 찾던 것인지, 가로막는 화면을 치우는 것인지
                var last = ""
                repeat(2) { i ->
                    val t = System.currentTimeMillis()
                    val p1 = """
                        너는 휴대폰 자동화 도우미다. 레시피의 지금 단계는 '$goal' 을(를) 누르는 것인데, 그 글자를 화면에서 찾지 못했다.
                        현재 화면 요소:
                        $list

                        지금 눌러야 할 요소 번호 하나만 답하라. 찾던 것과 같은 역할의 요소가 있으면 그것을,
                        팝업·동의·안내가 가로막고 있으면 그것을 닫거나 확인·동의할 요소를 고른다. 알맞은 것이 없으면 none.
                    """.trimIndent()
                    val el = GemmaLocal.generate(ctx, p1, null, 6, note, "e[0-9]+|none")
                    val t1 = System.currentTimeMillis() - t
                    val kind = if (el == "none") "-" else GemmaLocal.generate(
                        ctx,
                        "$p1\n\n답: $el\n\n이 요소는 찾던 '$goal' 자체(또는 같은 역할)인가, 아니면 가로막는 화면을 치우는 요소인가? target 또는 obstacle 로만 답하라.",
                        null, 4, note, "target|obstacle",
                    )
                    last = "$kind $el"
                    note("[${i + 1}회, ${GemmaLocal.backendName}] 요소 ${t1}ms + 종류 ${System.currentTimeMillis() - t - t1}ms → $last")
                }
                return "답: $last (${GemmaLocal.backendName})"
            }

            "vision" -> {
                val shot = service.screenshot() ?: return "스크린샷 실패"
                val cols = 6
                val rows = 10
                val img = GemmaLocal.gridImage(shot, cols, rows)
                RunStorage.saveBytes(ctx, "runs", "${RunStorage.timestamp()}_aitest_grid.jpg", img)
                val truth = cands.firstOrNull { (it.text.ifBlank { it.desc }).trim() == goal }
                    ?: cands.firstOrNull { (it.text.ifBlank { it.desc }).contains(goal) }
                val truthCell = truth?.let {
                    val c = (it.bounds.exactCenterX() / shot.width * cols).toInt().coerceIn(0, cols - 1)
                    val r = (it.bounds.exactCenterY() / shot.height * rows).toInt().coerceIn(0, rows - 1)
                    r * cols + c + 1
                }
                note("정답 칸(접근성 위치 기준): ${truthCell ?: "모름"} (${truth?.toLine()})")
                val prompt = "휴대폰 화면 스크린샷이다. 빨간 선으로 가로 $cols 칸, 세로 $rows 칸으로 나누고 각 칸 왼쪽 위에 노란 번호를 붙였다. " +
                    "'$goal' 을(를) 하려면 몇 번 칸을 눌러야 하나? 칸 번호 숫자만 답하라."
                var answer = ""
                repeat(2) { i ->
                    val t = System.currentTimeMillis()
                    val out = GemmaLocal.generate(ctx, prompt, img, 8, note, if (i == 0) null else "[0-9]{1,2}")
                    answer = Regex("\\d+").find(out)?.value ?: out
                    note("[${i + 1}회 생성, ${GemmaLocal.backendName}] ${System.currentTimeMillis() - t}ms: '$out' → $answer ${if (answer == truthCell?.toString()) "✅" else "❌"}")
                }
                return "칸 $answer (정답 ${truthCell ?: "?"}) ${if (answer == truthCell?.toString()) "✅" else "❌"} (${GemmaLocal.backendName})"
            }

            "close" -> {
                GemmaLocal.close()
                return "Gemma 엔진 닫음"
            }

            else -> return "mode는 text, vision, obstacle, close"
        }
    }

    /** 월요일 출석 이벤트에서 나올 법한 동의 팝업이 출석 페이지를 가린 화면 (가상) */
    private val OBSTACLE_SCREEN = """
        e3: TextView '위클리 출석체크', 위쪽
        e8: WebView '', 가운데
        e20: TextView '이벤트 참여 동의', 가운데
        e21: TextView '이벤트 참여를 위해 아래 내용에 동의해 주세요. 수집 항목: 삼성 계정 정보', 가운데
        e22: CheckBox '개인정보 수집·이용 동의 (필수)' (누를 수 있음), 가운데
        e23: Button '닫기' (누를 수 있음), 가운데
        e24: Button '동의하고 참여하기' (누를 수 있음), 가운데
        e30: ImageButton '상위 메뉴로 이동' (누를 수 있음), 위쪽
    """.trimIndent()
}
