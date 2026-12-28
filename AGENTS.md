# AGENTS.md — BebeSync (Android)

## 1. 프로젝트 개요
- **목표**: 리눅스 서버 없이 Android 기기(1차 타겟: Pixel 1 / Android 10)에서 키즈노트 사진·영상을 순수 HTTP API로 직접 수집하고, 사용자가 선택한 저장소(기기 갤러리/구글 포토, 네이버 마이박스, 구글 드라이브)로 안전하게 백업한 뒤 기기 용량을 자동 관리하는 앱.
- **확장성**: 1차는 개인용(APK 사이드로딩)이지만, 지인 공유 및 향후 배포를 고려해 표준 권한과 직관적인 온보딩·토글 설정 구조를 유지한다.
- **개발 환경**: macOS + Android Studio / Gradle CLI

## 2. 기술 스택 및 호환성 규칙
- **언어/UI**: Kotlin, Jetpack Compose, Material 3
- **SDK**: `minSdk = 26` (Android 8.0+), `targetSdk = 34` (Android 10 Pixel 1 완벽 호환 필수)
- **네트워크**: `OkHttp3` + `Retrofit` + 영구 `CookieJar` (키즈노트 세션 유지) + `Kotlinx Serialization`
- **로컬 DB**: `Room` (SQLite)
- **백그라운드**: `WorkManager` + `ForegroundService` (대용량 전송 중 OS 종료 방지)
- **보안 저장**: `EncryptedSharedPreferences` (키즈노트 계정, MYBOX PAT, OAuth 토큰)
- **통계/오류 추적 (Phase 3)**: Firebase Analytics + Firebase Crashlytics (익명 이벤트만 기록, 개인정보 절대 금지)

## 3. 아키텍처 (3계층 분리 엄수)
- `data/source/`: `MediaSource` 인터페이스 및 `KidsNoteSource` 구현 (목록 조회, 원본 스트림 다운로드)
- `data/destination/`: `BackupDestination` 인터페이스 및 구현체
  - `LocalGalleryDestination`: Android `MediaStore` API로 `DCIM/KidsBackup/{childName}/{YYYY-MM}/`에 저장 + 파일 수정일/EXIF 날짜 보정 + `MediaScannerConnection` 호출
  - `MyboxDestination`: MYBOX Open API (`https://open-api.mybox.naver.com/v1/drive/...`, `Authorization: Bearer {PAT}`)
  - `GoogleDriveDestination`: Google Drive API v3 (OAuth 2.0 + Resumable Upload)
- `domain/engine/`: `SyncOrchestrator` — 수집 → 임시 다운로드 & SHA-256 계산 → ON 상태인 Destination 순차 업로드/검증 → Room DB 커밋 → 용량 보호 정책 실행
- `ui/`: 4개 탭 (홈 대시보드, 동기화 이력/로그, 저장소 설정, 자동화/앱 설정) + 초기 3단계 온보딩

## 4. 절대 지켜야 할 핵심 규칙
1. **데이터 무손실 원칙**: 로컬 파일 삭제(용량 보호 정리)는 (a) 활성화된 모든 클라우드 Destination 상태가 `DONE`이고, (b) 로컬 보관 경과일 기준을 충족하며, (c) 기기 잔여 용량이 임계치 미만일 때만 수행한다.
2. **특수 권한 금지**: `MANAGE_EXTERNAL_STORAGE` 대신 `MediaStore` API로 앱이 직접 생성한 미디어만 관리·삭제하여 Android 10~15 전 버전 호환성을 확보한다.
3. **중복 방지**: `Room`의 `sync_items` 테이블(`media_id` PK, `sha256`, 대상별 상태 컬럼)로 멱등성을 보장한다.
4. **비밀정보·개인정보 보호**: 계정, PAT, OAuth 시크릿, `google-services.json`, 실제 사진 샘플을 코드/로그/통계 이벤트에 절대 노출하거나 커밋하지 않는다.
5. **네이밍**: 앱 표시명·패키지명에 특정 서비스 상표명을 직접 노출하지 않는다 (예: `com.personal.bebesync`).

## 5. 빌드 및 검증 명령어 (macOS)
- 디버그 빌드: `./gradlew assembleDebug`
- 단위 테스트: `./gradlew testDebugUnitTest`
- 린트 검사: `./gradlew lintDebug`
- 연결된 Pixel 1 설치: `adb install -r app/build/outputs/apk/debug/app-debug.apk`

## 6. 단계별 마일스톤
- **Phase 1 (MVP)**: 프로젝트 뼈대 + `Room` DB + `KidsNoteSource` (HTTP API 포팅) + `LocalGalleryDestination` (MediaStore + EXIF/타임스탬프) + 수동 실행 버튼 UI
- **Phase 2 (클라우드)**: `MyboxDestination` (PAT) + `GoogleDriveDestination` (OAuth) + 대상별 ON/OFF 토글 UI + 3단계 온보딩
- **Phase 3 (무인화 & 배포 준비)**: `WorkManager` 스케줄링(Wi-Fi/충전 조건) + 픽셀1 용량 자동 정리 + 실패 알림(푸시/웹훅) + Firebase(Analytics·Crashlytics·App Distribution) 연동
