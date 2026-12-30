# AGENTS.md — BebeSync (Android)

## 1. 프로젝트 개요
- **목표**: 리눅스 서버 없이 Android 기기(1차 타겟: Pixel 1 / Android 10)에서 키즈노트 사진·영상을 순수 HTTP API로 직접 수집해 기기 갤러리에 저장(구글 포토 자동 백업 연동)하고, 기기 용량을 안전하게 관리하는 앱.
- **v1.0 집중 범위**: 네이버 마이박스·구글 드라이브·Firebase 연동은 **v2.0으로 연기**한다. v1.0은 로컬 저장(구글 포토 연동) 완성도에 집중하되, `BackupDestination` 인터페이스는 v2.0 확장을 고려해 유지한다.
- **개발 환경**: Linux 서버 (Headless CLI 빌드 / Paseo) + macOS/Pixel 1 (APK 설치·테스트)

## 2. 기술 스택 및 호환성 규칙
- **언어/UI**: Kotlin, Jetpack Compose, Material 3
- **SDK**: `minSdk = 26` (Android 8.0+), `targetSdk = 34` (Android 10 Pixel 1 완벽 호환 필수)
- **네트워크**: `OkHttp3` + `Retrofit` + 영구 `CookieJar` (키즈노트 세션 유지) + `Kotlinx Serialization`
- **로컬 DB / 설정**: `Room` (SQLite), `DataStore` (사용자 설정), `EncryptedSharedPreferences` (키즈노트 계정·세션 암호화)
- **백그라운드**: `WorkManager` + `ForegroundService` (대용량 다운로드 중 OS 종료 방지)

## 3. 아키텍처 (3계층 분리 + 향후 iOS 포팅 고려)
- `data/source/`: `MediaSource` 인터페이스 및 `KidsNoteSource` 구현 (Android `Context`/`Uri` 의존성 없이 순수 Kotlin 유지)
- `data/destination/`: `BackupDestination` 인터페이스 및 v1.0 구현체
  - `LocalGalleryDestination`: Android `MediaStore` API로 사용자 지정 경로(기본 `DCIM/KidsBackup/`)에 저장 + EXIF 촬영일(`DateTimeOriginal`)·파일 수정 시각(`lastModified`) 보정 + `MediaScannerConnection` 호출
  - *(v2.0 예정: `MyboxDestination`, `GoogleDriveDestination` — v1.0에서는 구현하지 않음)*
- `domain/engine/`: `SyncOrchestrator` — 기준 날짜·필터 조건 스캔 → 중복 체크(`Room`) → 잔여 용량 확인 → 다운로드 & 날짜 보정 → `MediaStore` 저장 → 결과 커밋 (순수 Kotlin 비즈니스 로직 유지)
- `ui/`: 홈(대시보드·미리보기·진행률/중지), 이력(성공/실패 로그·실패 건 재시도), 설정(키즈노트 계정/자녀·기준 날짜·저장 경로·게시판/동영상 필터·자동화/용량 보호)

## 4. v1.0 필수 기능 및 절대 규칙
1. **구글 포토 호환 단일(Flat) 폴더 기본값**: 매달 새 하위 폴더를 만들면 구글 포토 백업 토글에서 누락되므로, 기본은 지정 폴더 1곳(`DCIM/KidsBackup/`)에 하위 폴더 없이 플랫하게 저장하고 파일명(`YYYYMMDD_자녀명_제목_01.jpg`)으로 정렬한다. (연/월 하위 폴더 분리는 OFF 기본값의 선택 옵션으로만 제공)
2. **기준 날짜 및 필터**: 사용자가 지정한 시작 날짜(`start_date`) 이후 게시물만 수집하며, 자녀 선택(다자녀)·게시판(알림장/앨범/공지)·동영상 포함/제외 필터를 제공한다.
3. **중복·재다운로드 방지**: `Room`의 `sync_items`(`media_id` PK, `sha256`, `status`, `downloaded_at`)를 유지해, 구글 포토 '여유 공간 확보'나 로컬 정리로 파일이 삭제된 뒤에도 절대 재다운로드하지 않는다.
4. **기기 용량 보호**: 다운로드 전 기기 잔여 용량이 임계치(기본 2GB, 설정 가능) 미만이면 작업을 안전하게 중단한다. (선택 옵션: 다운로드 후 N일 경과 로컬 파일 자동 정리)
5. **특수 권한 금지**: `MANAGE_EXTERNAL_STORAGE` 대신 `MediaStore` API로 앱이 직접 생성한 미디어만 저장·관리하여 Android 10~15 전 버전 호환성을 확보한다.
6. **보안 및 네이밍**: 계정·토큰·실제 사진 샘플·`docs/kidsnote-api.md`를 코드·로그·Git에 노출하지 않는다. 앱 표시명·패키지명에 특정 서비스 상표명을 직접 넣지 않는다 (예: `com.personal.bebesync`).

## 5. 빌드 및 검증 명령어
- 디버그 빌드: `./gradlew assembleDebug`
- 단위 테스트: `./gradlew testDebugUnitTest`
- 린트 검사: `./gradlew lintDebug`
- Pixel 1 설치: `adb install -r app/build/outputs/apk/debug/app-debug.apk` *(로컬 테스트용 — 리눅스 서버 에이전트는 실행하지 말 것)*

## 6. 단계별 마일스톤
- **v1.0 — Step 1 (핵심 수집·저장)**: 프로젝트 뼈대 + `Room` DB + `KidsNoteSource` + `LocalGalleryDestination`(지정 경로/단일 폴더 기본/EXIF 날짜 보정) + 계정·경로·기준 날짜 설정 및 수동 실행 UI
- **v1.0 — Step 2 (필터·안정성·무인화)**: 게시판/동영상 필터 + 대상 건수 미리보기 + 진행률/중지/실패 항목만 재시도 + 잔여 용량 임계치 보호 + `WorkManager`(Wi-Fi/충전 조건) + 세션 만료 알림
- **v2.0 (향후 확장)**: `MyboxDestination`(PAT), `GoogleDriveDestination`(OAuth), 저장소별 ON/OFF 토글, Firebase(Analytics·Crashlytics·App Distribution)
