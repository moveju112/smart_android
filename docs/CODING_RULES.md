# CODING_RULES

## 주석

- **[MUST]** 주석은 한글 서술문으로, 그 코드가 왜 그 모양인지를 적는다. 무엇을 하는지는 코드가 말한다
  - why: 이 저장소의 주석은 전부 "이렇게 하던 자리다 / 이래서 이렇게 바꿨다" 형태의 기록이라, 설명형
    주석을 섞으면 읽는 리듬이 끊긴다
  - ✅ `app/src/main/java/com/wemade/smartnoti/MainActivity.kt:307` — "여러 개를 체크해 둔 채로
    회전하면 통째로 날아갔다. 매크로 자체가 아니라 id만 붙잡아 둔다"

- **[MUST]** 알면서 남기는 임시방편은 `ponytail:` 접두 주석으로 한계와 승급 조건을 적는다
  - why: 이 저장소가 이미 쓰는 규약이다. 표시가 없으면 다음 사람이 의도된 타협을 버그로 읽는다
  - ✅ `app/src/main/java/com/wemade/smartnoti/MacroService.kt:459` — "ponytail: 긴 대기는 도즈
    모드에서 늘어질 수 있다. 분 단위 정확도가 필요해지면 AlarmManager로 교체"

## 네이밍

- **[MUST]** Composable 이름은 이미 쓰이는 역할 접미사 어휘에서 고른다: `~Card` `~Sheet` `~Dialog`
  `~Editor` `~Row` `~Field` `~Chip`
  - why: 접미사가 곧 그 컴포저블이 화면에서 차지하는 자리라서, 새 어휘를 만들면 배치 규칙이 흐려진다
  - ✅ `app/src/main/java/com/wemade/smartnoti/EditScreen.kt:1512` `~Sheet`,
    `app/src/main/java/com/wemade/smartnoti/MainActivity.kt:880` `~Card`

- **[MUST]** 상수는 companion object 없이 파일 최상단 `const val SCREAMING_SNAKE_CASE`로 둔다
  - why: 상수 하나 쓰려고 객체 경로를 외우게 하지 않는다
  - ✅ `app/src/main/java/com/wemade/smartnoti/Model.kt:7`

- **[PREFER]** 콜백이 3개를 넘으면 `~Actions` data class로 묶어 `onXxx` 람다 필드로 넘긴다
  - why: 컴포저블 시그니처가 람다 목록으로 길어지는 것을 막는다
  - ✅ `app/src/main/java/com/wemade/smartnoti/MainActivity.kt:705`

## Compose

- **[MUST]** 화면 상태는 최상위 컴포저블에서 `rememberSaveable(stateSaver = ...)`로 들고, 아래로는
  값과 콜백만 내린다
  - why: 회전·프로세스 재생성에서 편집 중인 매크로가 날아가는 사고가 이미 있었다. 커스텀
    `MacroSaver`/`ClearRuleSaver`가 그 대책이다
  - ✅ `app/src/main/java/com/wemade/smartnoti/EditScreen.kt:120`

- **[PREFER]** 화면 내부 헬퍼 컴포저블은 `private fun`으로 둔다
  - why: `EditScreen.kt`·`MainActivity.kt`가 큰 것은 방치가 아니라 헬퍼를 파일 밖으로 내보내지 않은
    결과다. 쪼개려면 public화가 먼저이므로, 그 판단 없이 파일만 나누지 않는다
  - ✅ `app/src/main/java/com/wemade/smartnoti/EditScreen.kt:324`

## 테스트

- **[MUST]** 테스트 함수명은 backtick 안에 한글 완전한 문장으로, 검증하려는 행동을 적는다
  - why: 실패 로그가 곧 요구사항 문장이 된다
  - ✅ `app/src/test/java/com/wemade/smartnoti/SquelchTest.kt:11` — `` `번갈아 나오는 엔진 상태
    줄을 하루 한 벌로 줄인다` ``

- **[PREFER]** 관련 테스트 클래스는 한 파일에 몰아 둔다. 클래스명은 `[개념]Test`
  - why: 개념 단위로 파일을 열게 하려는 배치다. `ClearRuleTest.kt` 한 파일에 8개 클래스가 산다
  - ✅ `app/src/test/java/com/wemade/smartnoti/BackupTest.kt:8`

## 커밋

- **[MUST]** 커밋 제목은 한글 평서문 한 줄로 "무엇이 어떻게 달라졌는지"를 쓴다. 본문은 쓰지 않는다
  - why: 이 저장소의 이력 자체가 변경 서사로 읽히게 유지돼 왔다. 접두 태그(`feat:` 등)를 쓰지 않는다
  - ✅ `1aa2fe7` — "조용한 매크로는 한 줄로 접고 손이 필요한 것만 펼친다"

- **[PREFER]** 버전만 올리는 릴리스 커밋은 제목을 버전 숫자만으로 둔다
  - why: 이력에서 릴리스 지점이 한눈에 구분된다
  - ✅ `6a39899` — "0.17.4"
