package io.nyangmeong.smartroutine.recipe

/** 여러 테스트가 같이 쓰는 예 레시피 */
object Examples {
    const val STORE = "com.sec.android.app.samsungapps"

    /** 명세 6.1의 갤스 예 */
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

    /** 녹화 + AI가 고친 YouTube 레시피 모양 (화면 이름은 지어낸 것) */
    val ytV2 = """
        {
          "id": "rec_yt", "name": "셔플", "goal": "재생목록 셔플",
          "screens": {
            "YouTube [홈]": { "activity": "com.google.app.MainActivity", "selected": ["홈"] },
            "YouTube [내 페이지]": { "activity": "com.google.app.MainActivity", "selected": ["내 페이지"] },
            "YouTube: 노래 모음 [내 페이지]": { "activity": "com.google.app.MainActivity", "heading": "노래 모음", "selected": ["내 페이지"] },
            "팝업 창": { "activity": "com.google.app.MainActivity" }
          },
          "steps": [
            { "action": "launch", "package": "yt.app" },
            { "action": "ifSeen", "target": { "textAny": ["확인"] }, "timeoutMs": 1500, "note": "AI가 추가: 가끔 끼어드는 화면 닫기",
              "steps": [ { "action": "tap", "target": { "textAny": ["확인"] }, "settleMs": 1500 } ] },
            { "action": "tap", "target": { "textAny": ["내 페이지"] }, "screen": "YouTube [홈]" },
            { "action": "tap", "target": { "textContains": "노래 모음" }, "screen": "YouTube [내 페이지]" },
            { "action": "tap", "target": { "textAny": ["옵션 더보기"] }, "screen": "YouTube: 노래 모음 [내 페이지]" },
            { "action": "tap", "target": { "textAny": ["셔플"] }, "screen": "팝업 창" },
            { "action": "verify", "target": { "textContains": "동영상 재생" }, "recentMs": 20000 }
          ]
        }
    """.trimIndent()
}
