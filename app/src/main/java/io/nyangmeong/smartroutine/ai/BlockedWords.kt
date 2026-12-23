package io.nyangmeong.smartroutine.ai

/**
 * AI가 누르지 않을 버튼 (설정 탭 "AI가 누르지 않는 버튼"). 되돌릴 수 없거나 부작용이 큰 버튼을 AI 선택지에서 뺀다.
 * 레시피에 적힌 전이(갤스 '업데이트' 등)는 상관없다: AI가 고르는 후보에만 쓴다.
 *
 * 한 줄에 하나. 대소문자는 가리지 않는다.
 * - `결제`: 버튼 글자에 들어 있으면 뺀다 ('결제하기', '바로 결제')
 * - `설치$`: 그 글자로 끝날 때만 뺀다. 스토어 카드의 '<앱 이름> 설치'는 빼고 '설치된 앱' 메뉴는 둔다
 */
object BlockedWords {
    val DEFAULT = listOf(
        "결제", "구매", "삭제", "탈퇴", "해지", "송금", "주문", "제거", "초기화",
        "pay", "buy", "purchase", "delete", "uninstall", "remove", "order", "reset",
        // 글·영상을 올리거나 만드는 버튼: 목표 복구에서 Gemma가 YouTube '동영상 또는 게시물 만들기'를 고른 적 있음 (QA.md T)
        "만들기", "게시물", "업로드", "라이브 스트리밍", "실시간 스트리밍", "create", "upload", "post", "go live",
        // 앱 설치: 스토어 카드마다 '<앱 이름> 설치' 버튼이 있어 찾던 앱 대신 누를 수 있다 (QA.md AF)
        "설치$", "설치하기$", "install$",
    )

    /** 입력 칸(한 줄에 하나) → 목록. 빈 줄·겹치는 것·'$'만 있는 줄은 뺀다 */
    fun parse(text: String): List<String> =
        text.lines().map { it.trim() }.filter { it.isNotEmpty() && it != "$" }.distinct()

    fun format(words: List<String>): String = words.joinToString("\n")

    class Matcher(words: List<String>) {
        // (적은 그대로, 비교할 소문자)
        private val contains = words.filterNot { it.endsWith("$") }.map { it to it.lowercase() }
        private val endsWith = words.filter { it.endsWith("$") }.map { it to it.dropLast(1).trim().lowercase() }.filter { it.second.isNotEmpty() }

        /** 이 글자의 버튼을 빼야 하면 걸린 단어(설정에 적은 그대로), 아니면 null */
        fun hit(label: String): String? {
            val l = label.trim().lowercase()
            if (l.isEmpty()) return null
            contains.firstOrNull { l.contains(it.second) }?.let { return it.first }
            return endsWith.firstOrNull { l.endsWith(it.second) }?.first
        }
    }
}
