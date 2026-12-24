# SmartRoutine — 갤럭시 스토어 출석체크 자동화 (삼성 모드 및 루틴 연동)

**갤럭시 스토어(Galaxy Store) 매일 출석체크를 자동으로** 해 주는 안드로이드 앱입니다.
삼성 **모드 및 루틴**으로 매일 정해진 시간에 실행하면, 갤럭시 스토어를 열고 혜택 → 출석체크 → '출석체크하기'까지 알아서 누릅니다.
루팅이나 PC 연결 없이 폰 안에서 돌고, 좌표를 찍는 터치 매크로가 아니라 **화면의 글자를 읽어** 누르기 때문에
스토어 화면이 바뀌거나 업데이트 안내·광고 팝업이 떠도 대응합니다. 레시피대로 안 되면 AI가 목표를 보고 길을 찾고, 찾은 길을 다음 실행에 씁니다.

갤스 출석 말고도 **매일 반복하는 앱 터치 작업**(출석 체크, 보상 받기 등)을 한 번 녹화해서 자동으로 돌릴 수 있습니다.

> Galaxy Store daily check-in (attendance) automation for Samsung Galaxy phones. Works with Samsung Modes and Routines,
> reads the screen through an accessibility service instead of tapping fixed coordinates, and uses AI to recover when the UI changes.

## 갤럭시 스토어 출석체크 자동화 하는 법
1. 앱을 설치하고(지금은 APK를 직접 빌드합니다: 아래 [빌드](#빌드)) 설정 > 접근성 > 설치된 앱 > **SmartRoutine**을 켭니다. 알림도 허용합니다.
   (직접 빌드한 APK라 접근성이 회색으로 막혀 있으면: 앱 정보 → ⋮ → 제한된 설정 허용)
2. 앱의 레시피 탭에서 내장 레시피 **"갤럭시 스토어 출석"**을 ▶로 한 번 실행해 봅니다.
3. **모드 및 루틴** → 루틴 추가
   - 조건: 시간(예: 매일 오전 7시). 화면이 꺼진 시간이면 "화면 켜기"·"잠금 해제"를 먼저 넣습니다.
   - 실행할 동작: **앱 바로가기** → SmartRoutine → "갤럭시 스토어 출석"
4. 끝나면 "갤럭시 스토어 출석 완료" 알림이 옵니다. 이 알림을 다른 루틴의 조건(알림 받음)으로 쓰면 화면 끄기 같은 원래대로 돌리기도 이어서 할 수 있습니다.

- 출석 완료 팝업("출석 체크가 완료되었습니다")을 보고 성공을 판단하고, 이미 출석했으면 "이미 완료"로 끝냅니다.
- 월요일(새 주차)의 이벤트 참여·동의 화면은 아직 실제로 확인하지 못했습니다. 안 되면 AI가 이어서 시도합니다(앱 설정 탭에서 AI를 준비해 둔 경우).
- 지원: Android 11 이상 64비트 폰. 모드 및 루틴 연동은 갤럭시에서만 됩니다(다른 폰은 다른 자동화 앱에서 바로가기·딥링크로 실행).

## 이 앱이 하는 일
화면을 읽고 누르는 "똑똑한 터치 단계". 트리거·잠금 해제·원복은 삼성 **모드 및 루틴 / 루틴+**가 맡고,
이 앱은 그 사이에서 **레시피**대로 화면 요소를 찾아 누릅니다. 좌표가 아니라 글자·설명·id로 찾기 때문에
버튼 위치가 바뀌어도 동작합니다. 레시피는 **상태 머신**(화면 = 상태, 누르기 = 전이)이라 가끔 나오는 화면도
상태 인식만으로 갈리고, 레시피대로 안 되면 AI가 목표를 보고 움직인 뒤 찾은 길을 레시피에 배웁니다.

**자세한 기능 설명: [docs/FEATURES.md](docs/FEATURES.md)**

## 기능
- **레시피 실행**: 앱 바로가기·딥링크로 실행. 지금 화면을 인식 → 다음 이정표까지 길 → 전이 하나 → 도착 확인을 되풀이. 실행 중 팝업(일시정지·중단), 결과 알림·기록
- **녹화**: 직접 한 번 누르면 상태 머신 레시피가 만들어짐 (클릭 신호를 안 보내는 메뉴·휴대폰 뒤로가기는 카드로 물음)
- **AI**: 모르는 화면이거나 길이 없으면 AI가 레시피 흐름과 목표를 보고 누르고, 아는 화면이 되면 상태 머신이 이어받음. 로컬 Gemma 4 E2B 또는 클라우드 Gemini Decision
- **배우기**: 성공한 실행이 AI가 찾은 길(새 상태·갈래), 전이 사용 기록, 화면 특징을 레시피에 저장. '이동' 전이는 건너뛰어 헤맨 길이 줄어듦
- **편집 화면**: 경로·그림·상태·JSON, 효과(이동/할 일/미확인) 바꾸기, 자동 저장, 휴지통, 실행 로그
- **갇힘 방지**: 다른 앱 사용 감지, 같은 화면 맴돎 감지, 전이·AI 횟수·시간 제한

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
