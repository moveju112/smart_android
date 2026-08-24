# RELEASE — 버전 올리고 배포

폰에 있는 앱은 GitHub Release를 보고 스스로 갈아끼운다. **릴리스를 하지 않으면 배포가 아니다.**
이 저장소는 커밋·푸시·릴리스를 승인 없이 진행하는 정책이다(이 프로젝트 한정).

1. `versionName`을 올린다 (`app/build.gradle.kts:36` 인접). `versionCode`도 함께 올린다.
   **갱신 판정은 `versionName` 문자열 비교다** (`app/src/main/java/com/wemade/smartnoti/Updater.kt:233`)
   — `versionCode`만 올리면 폰은 새 APK를 보지 못한다.
2. 단위 테스트를 돌린다.
   ```bash
   ./gradlew :app:testDebugUnitTest
   ```
3. 커밋한다. 기능 변경이 있으면 한글 평서문 제목, 버전만 올렸으면 제목을 버전 숫자만으로 둔다
   (자세히는 [../CODING_RULES.md](../CODING_RULES.md)).
4. 서명 APK를 만든다.
   ```bash
   ./gradlew :app:assembleRelease   # app/build/outputs/apk/release/
   ```
   서명 키는 `local.properties`에서 읽는다 (`app/build.gradle.kts:21`). 키가 없으면 서명 없이 빌드가
   지나가므로(`app/build.gradle.kts:43`), 산출물이 서명됐는지 확인한다.
5. 릴리스를 만든다.
   ```bash
   gh release create v<versionName> app/build/outputs/apk/release/*.apk
   ```
6. 폰에서 갱신이 잡히는지 확인한다. 잡히지 않으면 [../PITFALLS.md](../PITFALLS.md)의
   "새 APK를 올렸는데 폰이 갱신을 못 본다" 항목을 본다.

## 절대 바꾸지 않는 것

| 대상 | 바꾸면 |
|---|---|
| 릴리스 서명 키 (`local.properties`) | 기존 설치본을 덮어쓸 수 없다 — "앱이 설치되지 않음" |
| `applicationId` (`app/build.gradle.kts:33`) | 같은 앱으로 인식되지 않아 자가 업데이트가 끊긴다 |
| 자가설치 권한 2개 (`app/src/main/AndroidManifest.xml:6`) | 두 번째 갱신부터도 확인창이 매번 뜬다 |
| `minSdk = 26` (`app/build.gradle.kts:34`) | 런타임 권한 분기 전제가 깨진다 |

디버그 키로 만든 APK를 릴리스에 올리지 않는다. 서명이 달라지는 순간 설치가 거부된다.

## 에뮬레이터로 먼저 확인할 때

매크로를 밀어 넣어 검증하려면 **앱을 force-stop한 뒤에** `macros.json`을 복사한다.
`MacroStore`는 최초 1회만 파일을 읽으므로(`app/src/main/java/com/wemade/smartnoti/MacroStore.kt:30`)
실행 중에 덮어써도 반영되지 않는다.
