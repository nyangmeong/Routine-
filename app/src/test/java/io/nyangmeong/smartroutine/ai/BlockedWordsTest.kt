package io.nyangmeong.smartroutine.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/** AI가 누르지 않는 버튼 (설정 탭) */
class BlockedWordsTest {
    private val m = BlockedWords.Matcher(BlockedWords.DEFAULT)

    @Test fun `기본 목록 - 들어 있으면 뺌, 대소문자 무시`() {
        for (l in listOf("결제하기", "바로 구매", "계정 탈퇴", "Delete", "Buy now", "동영상 또는 게시물 만들기")) assertNotNull(l, m.hit(l))
        for (l in listOf("혜택", "출석체크하기", "이벤트 참여하기", "동의", "셔플")) assertNull(l, m.hit(l))
    }

    @Test fun `끝에 달러 - 그 글자로 끝날 때만 (스토어 카드 설치 버튼, 설치된 앱 메뉴)`() {
        assertEquals("설치$", m.hit("명일방주: 엔드필드 설치"))
        assertNotNull(m.hit("Install"))
        assertNull(m.hit("설치된 앱"))
        assertNull(m.hit("설치 파일 관리"))
    }

    @Test fun `입력 칸 - 빈 줄·겹침·달러만인 줄은 뺌, 고친 목록만 씀`() {
        assertEquals(listOf("광고", "설치$"), BlockedWords.parse("  광고 \n\n설치$\n광고\n$\n"))
        val mine = BlockedWords.Matcher(BlockedWords.parse("광고\n설치$"))
        assertNotNull(mine.hit("광고 보기"))
        assertNull(mine.hit("결제하기")) // 기본 목록에서 지웠으면 뺀 것으로 안 봄
        assertNull(BlockedWords.Matcher(emptyList()).hit("삭제"))
        assertEquals("Roblox", BlockedWords.Matcher(listOf("Roblox")).hit("roblox 설치")) // 기록에는 적은 그대로
        assertEquals("광고\n설치$", BlockedWords.format(listOf("광고", "설치$")))
    }
}
