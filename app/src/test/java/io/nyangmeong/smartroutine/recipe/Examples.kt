package io.nyangmeong.smartroutine.recipe

/** 여러 테스트가 같이 쓰는 예 레시피 */
object Examples {
    const val STORE = "com.sec.android.app.samsungapps"

    /** 갤럭시 스토어 출석 예 */
    val galaxyV3 = """
        {
          "format": 3, "id": "g", "name": "갤럭시 스토어 출석", "app": "$STORE",
          "states": {
            "스토어": { "activity": ".SamsungAppsMainActivity", "states": {
              "혜택": { "selected": ["혜택"] },
              "업데이트 안내": { "popup": true, "seen": [{ "textAny": ["업데이트"], "className": "Button" }] } } },
            "출석 페이지": { "activity": ".promotion.gmp.GmpWebViewActivity", "heading": "위클리 출석체크", "states": {
              "참여 전": { "seen": ["이벤트 참여하기"] },
              "동의": { "seen": [{ "textAny": ["동의", "모두 동의"] }] },
              "출석 전": { "seen": ["출석체크하기"] },
              "이미 함": { "final": "already", "anytime": true, "seen": [{ "textContains": ["이미 출석"] }] } } },
            "완료": { "final": "success", "anytime": true, "seen": [{ "textContains": ["출석 체크가 완료"] }], "recentMs": 20000,
              "sig": { "n": 3, "f": { "id:webview": [3, 3], "t:확인": [2, 3], "h:5c1e9a07d2": [1, 3] } } }
          },
          "transitions": [
            { "id": "t1", "route": 1, "from": "@start", "launch": "$STORE", "to": "스토어" },
            { "from": "스토어/업데이트 안내", "tap": { "textAny": ["업데이트"], "className": "Button" },
              "then": [{ "waitAppUpdated": "$STORE", "timeoutMs": 300000 }], "to": "@start" },
            { "id": "t3", "route": 2, "from": "스토어", "tap": "혜택", "to": "스토어/혜택", "settleMs": 2000 },
            { "id": "t4", "route": 3, "from": "스토어/혜택", "tap": { "textAny": ["출석체크", "출석 체크"] }, "to": "출석 페이지" },
            { "id": "t5", "from": "출석 페이지/참여 전", "tap": "이벤트 참여하기", "to": ["출석 페이지/동의", "출석 페이지/출석 전"] },
            { "id": "t6", "from": "출석 페이지/동의", "tap": "동의", "to": "출석 페이지/출석 전" },
            { "id": "t7", "route": 4, "from": "출석 페이지/출석 전", "tap": "출석체크하기", "scrollToFind": true, "to": "완료", "assume": true }
          ]
        }
    """.trimIndent()

    /** 녹화 + AI가 공지 팝업 닫기를 배운 YouTube 레시피 모양 (화면 이름은 지어낸 것) */
    val ytV3 = """
        {
          "format": 3, "id": "rec_yt", "name": "셔플", "goal": "재생목록 셔플", "app": "yt.app",
          "states": {
            "YouTube": { "activity": "com.google.app.MainActivity", "states": {
              "홈": { "selected": ["홈"], "states": { "'확인' 보임": { "seen": ["확인"] } } },
              "내 페이지": { "selected": ["내 페이지"] },
              "노래 모음 [내 페이지]": { "heading": "노래 모음", "selected": ["내 페이지"] },
              "팝업": { "popup": true } } },
            "완료": { "final": "success", "seen": [{ "textContains": ["동영상 재생"] }], "recentMs": 20000 }
          },
          "transitions": [
            { "id": "t1", "route": 1, "from": "@start", "launch": "yt.app", "to": ["YouTube/홈/'확인' 보임", "YouTube/홈"], "effect": "none", "by": "record" },
            { "id": "t2", "from": "YouTube/홈/'확인' 보임", "tap": "확인", "to": "YouTube/홈", "effect": "unknown", "by": "ai" },
            { "id": "t3", "route": 2, "from": "YouTube/홈", "tap": "내 페이지", "to": "YouTube/내 페이지", "effect": "none", "by": "record" },
            { "id": "t4", "route": 3, "from": "YouTube/내 페이지", "tap": { "textContains": ["노래 모음"] }, "to": "YouTube/노래 모음 [내 페이지]", "effect": "needed", "by": "record" },
            { "id": "t5", "route": 4, "from": "YouTube/노래 모음 [내 페이지]", "tap": "옵션 더보기", "to": "YouTube/팝업", "effect": "none", "by": "record" },
            { "id": "t6", "route": 5, "from": "YouTube/팝업", "tap": "셔플", "to": "완료", "effect": "needed", "by": "record" }
          ]
        }
    """.trimIndent()
}
