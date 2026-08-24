# ADD_ACTION — 새 트리거·조건·액션 종류 추가

`Trigger`·`Condition`·`Action`은 sealed class라 등록 지점 일부는 컴파일러가 강제하고, 일부는
강제하지 않는다. **강제되지 않는 3곳이 이 작업의 실제 함정이다.**

1. 타입을 정의한다 — `app/src/main/java/com/wemade/smartnoti/Model.kt:55`(Trigger) /
   `app/src/main/java/com/wemade/smartnoti/Model.kt:120`(Condition) /
   `app/src/main/java/com/wemade/smartnoti/Model.kt:78`(Action) 아래에 `@Serializable` 하위 타입을
   추가한다. 새 필드에는 기본값을 준다 — 기본값이 있으면 옛 저장본을 읽을 때 마이그레이션이 필요 없다.
2. 한 줄 요약을 등록한다 — `Trigger.parts()`
   (`app/src/main/java/com/wemade/smartnoti/Model.kt:351`) / `Condition.parts()`
   (`app/src/main/java/com/wemade/smartnoti/Model.kt:195`) / `Action.parts()`
   (`app/src/main/java/com/wemade/smartnoti/Model.kt:369`). `else`가 없으므로 빠뜨리면 컴파일이 깨진다.
3. 실행 경로를 잇는다 — 조건이면 `evaluate`
   (`app/src/main/java/com/wemade/smartnoti/MacroService.kt:261`), 액션이면 `runAction`
   (`app/src/main/java/com/wemade/smartnoti/MacroService.kt:458`). 둘 다 `else`가 없어 컴파일러가 잡는다.
4. **트리거라면 감시 로직을 직접 심는다** — 감시는 하나의 `when`이 아니라 알림·블루투스·와이파이·시각
   각 루프에 `is` 분기로 흩어져 있다 (`app/src/main/java/com/wemade/smartnoti/MacroService.kt:154`).
   컴파일러가 강제하지 않는다. 잊으면 매크로는 저장되고 목록에도 보이지만 **조용히 한 번도 걸리지
   않는다.**
5. **편집 UI를 추가한다** — 종류별 편집 화면 `when`
   (`app/src/main/java/com/wemade/smartnoti/EditScreen.kt:1215` 부근)과 이름 라벨 `kindLabel()`
   (`app/src/main/java/com/wemade/smartnoti/EditScreen.kt:877`)은 `else`가 없어 강제된다.
6. **선택 진입점을 손으로 추가한다** — 종류를 고르는 `ChoiceChip` 목록
   (`app/src/main/java/com/wemade/smartnoti/EditScreen.kt:955`,
   `app/src/main/java/com/wemade/smartnoti/EditScreen.kt:1195`)은 목록을 손으로 나열한다. 컴파일러가
   강제하지 않는다. 잊으면 **UI에서 새 종류를 고를 방법이 없다.**
7. 흐름 그림은 선택이다 — `Action.step()`
   (`app/src/main/java/com/wemade/smartnoti/Rail.kt:40`)은 `else -> Step.Act`가 있어 새 액션이 자동으로
   "실행"으로 그려진다. 다른 모양으로 보이려면 그때만 분기를 넣는다.
8. 문구가 두 곳에 생기지 않게 확인한다 — 편집 화면 라벨과 `parts()` 요약이 같은 문장을 쓰는 자리가
   이미 있다 (`app/src/main/java/com/wemade/smartnoti/EditScreen.kt:1216` ↔
   `app/src/main/java/com/wemade/smartnoti/Model.kt:200`). 새 타입에서 같은 중복을 만들지 않는다.
9. 테스트를 추가한다 — 컴파일러가 강제하지 않는다. 최소한 JSON 왕복 1건
   (`app/src/test/java/com/wemade/smartnoti/MatchTest.kt:36` 형태)과 조건 평가 1건을 넣는다.
   `./gradlew :app:testDebugUnitTest`.
10. 저장 차단 조건을 볼지 판단한다 — "영원히 멈추는 매크로"를 막는 검사가 `Macro.saveProblem()`
    (`app/src/main/java/com/wemade/smartnoti/Model.kt:553`)에 있다. 새 타입이 그런 조합을 만들 수 있으면
    여기에 검사를 추가한다.
11. 배포한다 — [RELEASE.md](RELEASE.md).

## 잊기 쉬운 3곳 요약

| 등록 지점 | 컴파일러 | 잊으면 |
|---|---|---|
| 감시 루프 분기 (트리거) | 강제 안 함 | 저장은 되지만 절대 안 걸린다 |
| `ChoiceChip` 목록 | 강제 안 함 | UI에서 고를 수 없다 |
| 테스트 | 강제 안 함 | 회귀를 못 잡는다 |
