# SmartRoutine

화면을 읽고 누르는 "똑똑한 터치 단계". 트리거·잠금 해제·원복은 삼성 **모드 및 루틴 / 루틴+**가 맡고,
이 앱은 그 사이에서 **레시피**대로 화면 요소를 찾아 누릅니다. 좌표가 아니라 글자·설명·id로 찾기 때문에
버튼 위치가 바뀌어도 동작합니다. 레시피는 **상태 머신**(화면 = 상태, 누르기 = 전이)이라 가끔 나오는 화면도
상태 인식만으로 갈리고, 레시피대로 안 되면 AI가 목표를 보고 움직인 뒤 찾은 길을 레시피에 배웁니다.

**자세한 기능 설명: [docs/FEATURES.md](docs/FEATURES.md)**

## 기능
- **레시피 실행**: 앱 바로가기·딥링크로 실행. 지금 화면을 인식 → 다음 이정표까지 길 → 전이 하나 → 도착 확인을 되풀이. 실행 중 팝업(일시정지·중지), 결과 알림·기록
- **녹화**: 직접 한 번 누르면 상태 머신 레시피가 만들어짐 (클릭 신호를 안 보내는 메뉴·휴대폰 뒤로가기는 카드로 물음)
- **AI**: 모르는 화면이거나 길이 없으면 AI가 레시피 흐름과 목표를 보고 누르고, 아는 화면이 되면 상태 머신이 이어받음. 로컬 Gemma 4 E2B 또는 클라우드 Gemini Decision
- **배우기**: 성공한 실행이 AI가 찾은 길(새 상태·갈래), 전이 사용 기록, 화면 특징을 레시피에 저장. 이동만 하는 전이는 건너뛰어 헤맨 길이 줄어듦
- **편집 화면**: 경로·그림·상태·JSON, 효과(이동만/해야 함/모름) 바꾸기, 자동 저장, 휴지통, 실행 로그
- **갇힘 방지**: 다른 앱 사용 감지, 같은 화면 맴돎 감지, 전이·AI 횟수·시간 제한
- 예전 형식(단계 목록) 레시피도 그대로 실행·편집되고, 편집 화면에서 상태 머신으로 바꿀 수 있음

## 시작하기
1. 설치 후 설정 > 접근성 > 설치된 앱 > **SmartRoutine** 켜기, 알림 허용
2. (선택) 앱 설정 탭에서 AI 복구 준비: 로컬 모델 받기(2.5GB) 또는 클라우드 API 키
3. 녹화 탭에서 레시피를 만들거나, 내장 레시피를 실행
4. 모드 및 루틴에서 동작 "앱 바로가기" → SmartRoutine의 레시피 선택. 끝나면 결과 알림 제목(기본 `{name} 완료`)을 알림 트리거로 써서 원복 루틴을 이어 실행

```sh
adb shell am start -a android.intent.action.VIEW -d "smartroutine://run/settings_test"
```

## 레시피 예
```json
{
  "format": 3,
  "id": "galaxy_store_attendance",
  "name": "갤럭시 스토어 출석",
  "goal": "위클리 출석체크에서 오늘 출석 도장을 받는다. 월요일엔 이벤트 참여와 동의가 먼저 나온다.",
  "app": "com.sec.android.app.samsungapps",
  "states": {
    "스토어": { "activity": ".SamsungAppsMainActivity", "states": { "혜택": { "selected": ["혜택"] } } },
    "출석 페이지": {
      "activity": ".promotion.gmp.GmpWebViewActivity",
      "states": {
        "참여 전": { "seen": ["이벤트 참여하기"] },
        "출석 전": { "seen": ["출석체크하기"] }
      }
    },
    "완료": { "final": "success", "anytime": true, "seen": [{ "textContains": ["출석 체크가 완료"] }], "recentMs": 20000 }
  },
  "transitions": [
    { "id": "t1", "route": 1, "from": "@start", "launch": "com.sec.android.app.samsungapps", "to": "스토어" },
    { "id": "t2", "route": 2, "from": "스토어", "tap": { "textAny": ["혜택", "Benefits"] }, "to": "스토어/혜택" },
    { "id": "t3", "route": 3, "from": "스토어/혜택", "tap": "출석체크", "to": "출석 페이지" },
    { "id": "t4", "from": "출석 페이지/참여 전", "tap": "이벤트 참여하기", "to": "출석 페이지/출석 전" },
    { "id": "t5", "route": 4, "from": "출석 페이지/출석 전", "tap": "출석체크하기", "scrollToFind": true, "to": "완료", "assume": true }
  ]
}
```
`route`가 있는 전이가 기본 경로, 없는 것(t4, 월요일)은 그 화면이 인식될 때만 쓰는 갈래입니다.
형식 전체는 [docs/FEATURES.md의 4장](docs/FEATURES.md#4-레시피-파일), 규칙의 근거는 [docs/RECIPE_SPEC.md](docs/RECIPE_SPEC.md).

## 빌드
`./gradlew assembleDebug` · 테스트 `./gradlew testDebugUnitTest` · 로그 `adb logcat | grep "SR/"`

## 라이선스
Apache 2.0. PokeClaw(Apache 2.0)에서 필요한 부분만 참고했습니다.
