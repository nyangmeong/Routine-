# SmartRoutine

화면을 읽고 누르는 "똑똑한 터치 단계". 트리거·잠금 해제·원복은 삼성 **모드 및 루틴 / 루틴+**가 맡고,
이 앱은 그 사이에서 **레시피**대로 화면 요소를 찾아 누른다. 좌표가 아니라 텍스트/설명/id로 찾기 때문에
버튼 위치가 바뀌어도 동작한다.

## 진행 단계
1. **(현재)** 접근성 서비스 · 화면 덤프 · 레시피 실행기 · 바로가기/딥링크 입구 · 결과 스크린샷/알림
2. 갤스 출석 레시피를 실기기(S25) 덤프로 확정
3. AI 복구: 요소를 못 찾으면 로컬 LLM(기본, LiteRT-LM) 또는 클라우드(OpenAI 호환)가 다음 터치를 결정하고, 성공한 요소를 레시피에 저장
4. 녹화 모드(직접 한 번 하면 레시피 자동 생성), 실행 기록 화면

## 실행 입구
| 방법 | 내용 |
|---|---|
| 앱 바로가기 | 레시피마다 `run_<id>` 동적 바로가기 등록 (앱 아이콘 길게 누르기). 모드 및 루틴에서 선택 가능한지 확인 중 |
| 딥링크 | `smartroutine://run/<id>`, `smartroutine://dump?delay=5` |
| adb | `adb shell am start -a android.intent.action.VIEW -d "smartroutine://run/settings_test"` |

## 레시피 형식 (`app/src/main/assets/recipes/*.json`)
```json
{
  "id": "galaxy_store_attendance",
  "name": "갤럭시 스토어 출석",
  "goal": "AI 복구 때 쓰는 목표 문장",
  "steps": [
    { "action": "launch", "package": "com.sec.android.app.samsungapps" },
    { "action": "tap", "target": { "textContains": "출석" }, "scroll": true },
    { "action": "tap", "target": { "textAny": ["동의", "참여하기"] }, "optional": true },
    { "action": "verify", "target": { "textAny": ["출석 완료"] } }
  ]
}
```
- `ifSeen`: `target`이 `timeoutMs`(기본 3초) 안에 보이면 안쪽 `steps`를 실행하고, 안 보이면 건너뜀. 가끔만 나오는 화면용 (업데이트 안내, 월요일 참여/동의)
  ```json
  { "action": "ifSeen", "target": { "textAny": ["업데이트"], "className": "Button" }, "steps": [ ... ] }
  ```
- verify 옵션: `recentMs` — 지금 화면에 없어도 최근 그 시간(ms) 안에 화면이나 토스트로 본 글자면 통과 (잠깐 떴다 사라지는 "출석 체크가 완료되었습니다" 팝업용)
- `waitAppUpdated`: `package` 앱의 업데이트 설치가 끝날 때까지 대기 (기본 180초)
- launch 옵션: `fresh`(기본 true: 남은 화면을 지우고 첫 화면부터. false면 보던 화면으로 복귀)
- action: `launch` `tap` `verify` `wait`(ms) `scroll`(direction) `back` `home` `screenshot` `ifSeen` `waitAppUpdated`
- target(모두 AND): `textAny`(text/설명 정확히 일치 중 하나), `textContains`(문자열 또는 배열: 그중 하나 포함), `resourceId`, `className`, `index`
- tap 옵션: `optional`(없으면 건너뜀), `scroll`(안 보이면 아래로 넘기며 찾기), `timeoutMs`, `settleMs`(누른 뒤 대기)
- 기기의 `/sdcard/Android/data/io.nyangmeong.smartroutine/files/recipes/`에 같은 id의 JSON을 넣으면 내장본을 덮어씀 (재빌드 없이 수정)

## 결과 알림 → 다음 루틴 이어 실행
결과 알림의 **제목**이 설정한 문구 그대로 나온다. 모드 및 루틴의 알림 트리거(앱: SmartRoutine, 키워드)로 원복 루틴 등을 이어서 실행할 수 있다.
- 기본값: 성공 `{name} 완료`, 실패 `{name} 실패`, 중단 `{name} 중단` → 예: "갤럭시 스토어 출석 완료"
- 앱 메인 화면 "결과 알림 · 팝업"에서 변경. 치환자: `{name}` `{id}` `{sec}`(걸린 초) `{message}`(결과 설명)
- 레시피별로 바꾸려면 JSON에 `"notify": { "success": "출석 끝", "fail": "...", "stopped": "..." }`
- 자세한 내용(단계 수, 걸린 시간, 실패 이유)은 알림 본문에 들어간다

## 중단
폰을 쓰는 중에 실행될 수 있어서 언제든 멈출 수 있다.
- 실행 중 화면 오른쪽 아래 팝업: 경과 시간 · **❚❚** 일시정지(누르면 ▶ 재개) · **✕** 중지. 메인 화면에서 끌 수 있음
  - 일시정지 중엔 단계·제한 시간·경과 시간이 멈추고 다른 앱을 써도 자동 중단되지 않는다. 재개하면 실행하던 앱을 다시 앞으로 가져온다
- `smartroutine://pause`, `smartroutine://resume`
- 실행 중 알림의 **[중단]** 버튼
- `smartroutine://stop` (루틴에서 "앱 바로가기/링크"로도 호출 가능)
- 자동: 실행한 앱이 아닌 다른 앱이 2초 넘게 앞에 있으면 "폰을 쓰는 중"으로 보고 멈춘다 (알림창 내리기는 제외)

## 녹화로 레시피 만들기
메인 화면 **● 녹화로 레시피 만들기** (또는 `smartroutine://record/start`) → 홈으로 이동 → 앱을 열고 평소처럼 누름 → 화면 오른쪽 아래 팝업 **✓** 저장 / **✕** 취소
- 앱이 앞에 오면 `launch`, 누를 때마다 `tap` (글자 > 설명 > 자식 글자 > 안정적인 id 순으로 선택, `gmp-…`처럼 매번 바뀌는 id는 안 씀)
- 누르기 전에 화면의 큰 목록을 스크롤했으면 `scroll: true`
- 마지막으로 누른 뒤 새로 나타난 글자(잠깐 뜨는 완료 팝업 등) → 맨 끝 `verify` + `recentMs`
- 저장 위치: `files/recipes/rec_<시각>.json` → 바로 레시피 목록과 앱 바로가기에 나타남. 이름은 JSON의 `name`을 고치면 됨
- 한계: 가끔만 나오는 화면(동의, 업데이트)은 한 번 녹화로는 알 수 없음 → `ifSeen`을 손으로 넣거나 AI 복구(예정). 글자도 id도 없는 요소(게임)는 `className`과 `_note`만 남김

## 결과 확인
- 알림: 성공(조용히) / 실패(눈에 띄게)
- 파일: `/sdcard/Android/data/io.nyangmeong.smartroutine/files/runs/<시각>_<id>.{txt,png}` — 실패 시 그 순간 화면 덤프 포함
- 로그: `adb logcat | grep "SR/"`
