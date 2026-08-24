# ARCHITECTURE

알림 리스너에 얹은 안드로이드 매크로 앱. 트리거를 감시하다 조건이 맞으면 액션을 실행한다.

## 구조

```
app/src/main/java/com/wemade/smartnoti/
  Model.kt         Macro / Trigger / Condition / Action (sealed) + 직렬화 + parts() 요약
  MacroStore.kt    filesDir/macros.json 읽기·쓰기. 최초 1회 로드 후 메모리 보관
  MacroService.kt  NotificationListenerService = 엔진. 감시 루프 · evaluate · runAction
  Alarms.kt        긴 대기와 주기 점검을 AlarmManager로 넘김
  MacroWidget.kt   홈 화면 위젯 (매크로 1개 실행 버튼)
  Updater.kt       GitHub Releases에서 APK 받아 자가 설치
  MainActivity.kt  목록 화면, EditScreen.kt 편집 화면, Rail.kt 흐름 그림, Theme.kt 테마
app/src/test/      순수 로직·직렬화 왕복 테스트 (Compose UI 테스트 없음)
docs/              UPPERCASE.md = AI·팀 룰, lowercase.md = 분석·참고
.impeccable/       UX 크리티크 기록. 지적사항을 커밋으로 해소하는 사이클의 원장
```

## 실행 흐름

1. 시스템이 `NotificationListenerService`를 붙이면 `onListenerConnected()`가 저장소·이력·밀린
   대기·진단을 재로드한다 (`app/src/main/java/com/wemade/smartnoti/MacroService.kt:167`).
2. 트리거가 걸리면 조건을 평가하고(`app/src/main/java/com/wemade/smartnoti/MacroService.kt:261` `evaluate`) 액션을 순서대로
   실행한다(`app/src/main/java/com/wemade/smartnoti/MacroService.kt:458` `runAction`).
3. 2분(`Alarms.HANDOFF_SECONDS`)을 넘는 대기는 코루틴에 두지 않고 `PendingWaits`에 남은 단계를
   적고 알람으로 넘긴다 (`app/src/main/java/com/wemade/smartnoti/Alarms.kt:21`).

## 상주하지 않는다는 뜻

엔진은 별도 포그라운드 서비스가 아니라 알림 리스너 프로세스에 얹혀 있다. 프로세스가 정리되면
메모리 상태가 전부 사라진다.

| 살아남는 것 | 사라지는 것 |
|---|---|
| `macros.json`, `PendingWaits`, `runlog.txt` | 중복 실행 방지 맵, 블루투스 연결 캐시, 와이파이 상태 |
| 알람으로 넘긴 대기 | 코루틴 `delay` 안에 있던 대기 |

`MacroService.instance`(`app/src/main/java/com/wemade/smartnoti/MacroService.kt:535`)가 null인지가
곧 "엔진이 꺼졌다"의 판정 기준이며, 위젯과 알람 수신부가 이 값을 본다.

## 하위호환 방식

스키마 버전 필드가 없다. `Json { ignoreUnknownKeys = true }`
(`app/src/main/java/com/wemade/smartnoti/Model.kt:14`)와 옛 필드를 지우지 않는 방식으로만
버틴다. 새 필드는 기본값을 주면 되고, 별도 마이그레이션 등록 지점은 없다.

## 배포 경로

`assembleRelease`로 서명 APK를 만들고 GitHub Release에 올린다. 폰에서는 `Updater.kt`가 그 릴리스를
읽어 스스로 갈아끼운다. 즉 **릴리스가 곧 배포**다. 자세한 절차는
[docs/tasks/RELEASE.md](tasks/RELEASE.md).
