# PITFALLS

증상 → 원인 → 조치. 증상 줄은 실제로 보게 되는 문장 그대로 적어 grep이 되게 둔다.

## 매크로가 통째로 빈 목록이 됐다

- **Symptom:** 앱을 켰는데 매크로 목록이 비어 있고, 그 상태로 뭔가를 저장하면 영구히 사라진다
- **Cause:** `macros.json` 파싱이 실패하면 `runCatching{...}.getOrDefault(emptyList())`로 조용히 빈
  목록이 된다 (`app/src/main/java/com/wemade/smartnoti/MacroStore.kt:30`). 손상 감지도 백업도 없어
  이후 `save()`가 원본을 덮어쓴다
- **Fix:** 파싱 실패를 조용히 삼키는 이 경로를 손댈 때는 반드시 실패를 사용자에게 알리거나 원본을
  보존하는 쪽으로만 바꾼다. 저장 형식을 바꾸는 작업은 [docs/tasks/ADD_ACTION.md](tasks/ADD_ACTION.md)의
  하위호환 항목을 먼저 읽는다

## 옛 백업을 불러오니 트리거가 없다

- **Symptom:** 예전 `macros.json` 또는 예전 백업을 읽으면 매크로는 있는데 트리거가 비어 있다
- **Cause:** `Macro.trigger`(옛 단일 트리거)를 죽은 코드로 보고 지웠기 때문. 현재는 옛 필드와 새
  `triggers` 리스트를 둘 다 들고 `allTriggers()`가 병합한다
  (`app/src/main/java/com/wemade/smartnoti/Model.kt:26`,
  `app/src/main/java/com/wemade/smartnoti/Model.kt:46`)
- **Fix:** `trigger` 필드는 참조가 한 곳뿐이어도 지우지 않는다. 스키마 버전 필드가 없어서 옛 필드를
  남겨두는 것이 유일한 마이그레이션 수단이다

## 꺼 둔 매크로가 나중에 실행됐다

- **Symptom:** 스위치를 껐거나 삭제한 매크로가 최대 30분 뒤에 브로드캐스트를 쏜다
- **Cause:** 매크로를 끄거나 지울 때 예약된 알람을 같이 취소하지 않았다. 대기는 앱 메모리가 아니라
  AlarmManager에 있다 (`app/src/main/java/com/wemade/smartnoti/Alarms.kt:35`)
- **Fix:** `MacroStore.delete`/`upsert(enabled = false)` 호출과 `Alarms.dropWait`를 한 덩어리로 묶는다.
  현재 호출 지점 4곳이 모두 그 순서를 지킨다
  (`app/src/main/java/com/wemade/smartnoti/MainActivity.kt:241`)

## 30분 대기가 32분 뒤에 왔다

- **Symptom:** 긴 대기가 설정값보다 1~2분 늦게 깨어난다
- **Cause:** 정확 알람을 쓰지 않고 `setAndAllowWhileIdle`을 쓴다
  (`app/src/main/java/com/wemade/smartnoti/Alarms.kt:76`). 안드로이드12+ 정확 알람 권한을 요구하지
  않으려는 의도된 선택이다
- **Fix:** 오차 자체는 정상 동작이다. 분 단위 정확도가 필요해지면 `USE_EXACT_ALARM`으로 승급한다
  (자체 배포라 Play 정책 제약이 없다). `HANDOFF_SECONDS`·`WATCH_MINUTES`
  (`app/src/main/java/com/wemade/smartnoti/Alarms.kt:21`)는 도즈의 9분 하한에 맞춘 값이라 줄이면
  시스템이 무시한다

## 홈 화면 위젯이 옛 이름을 계속 보여준다

- **Symptom:** 매크로 이름을 바꾸거나 지웠는데 위젯 라벨이 그대로다
- **Cause:** 위젯은 주기 갱신이 꺼져 있고(`updatePeriodMillis="0"`), 다시 그리는 경로가 핀 확정과
  위젯 설정 화면 두 곳뿐이다 (`app/src/main/java/com/wemade/smartnoti/MacroWidget.kt:147`)
- **Fix:** 표시만 오염되고 실행은 정확하다(탭하면 실시간 재조회). 표시까지 맞추려면 매크로 수정·삭제
  경로에서 `MacroWidget.render`를 부르는 코드를 새로 넣어야 한다 — 지금은 없다

## 새 APK를 올렸는데 폰이 갱신을 못 본다

- **Symptom:** GitHub Release에 새 APK가 있는데 앱은 최신이라고 한다
- **Cause:** 갱신 판정이 `versionCode`가 아니라 `versionName` 문자열 비교다
  (`app/src/main/java/com/wemade/smartnoti/Updater.kt:78`,
  `app/src/main/java/com/wemade/smartnoti/Updater.kt:233`)
- **Fix:** 릴리스마다 `versionName`을 올린다. 절차는 [docs/tasks/RELEASE.md](tasks/RELEASE.md)

## 앱이 설치되지 않음 / 확인창이 매번 뜬다

- **Symptom:** 자가 업데이트가 "앱이 설치되지 않음"으로 끝나거나, 두 번째 갱신부터도 설치 확인창이 뜬다
- **Cause:** 릴리스 서명 키가 바뀌면 시스템이 서명 불일치로 거부한다. 조용한 설치는 "이 앱이 스스로
  설치했다"는 판정(`app/src/main/java/com/wemade/smartnoti/Updater.kt:105`) + SDK31 이상 +
  `UPDATE_PACKAGES_WITHOUT_USER_ACTION` 권한이 모두 성립할 때만 된다
- **Fix:** `local.properties`의 릴리스 키를 유지한다(`app/build.gradle.kts:21`). 디버그 키로 만든 APK를
  릴리스에 올리지 않는다. 매니페스트의 자가설치 권한 2개를 지우지 않는다
  (`app/src/main/AndroidManifest.xml:6`)

## 미해결로 남아 있는 것

- WireGuard 프리셋을 골라도 "AdGuard는 start 또는 stop" 도움말이 그대로 뜬다
  (`app/src/main/java/com/wemade/smartnoti/EditScreen.kt:1052`). 2차 UX 크리티크가 지적했으나 이후
  커밋에서 빠졌다
