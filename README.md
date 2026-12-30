# BebeSync (Android)

Android 기기(1차 타겟: Pixel 1 / Android 10)에서 별도 서버 없이 키즈노트 사진·영상을 수집해 기기 갤러리(`DCIM/KidsBackup/`)에 안전하게 저장하고, Google Photos 자동 백업과 연동해 기기 용량을 관리하는 개인용 백업 앱입니다.

> **참고**: 본 프로젝트는 개인 소장·가족 백업 목적의 비공식 클라이언트이며, 특정 교육 플랫폼과 공식적인 제휴 관계가 없습니다. 계정 정보·쿠키·실제 미디어 샘플은 저장소에 포함하지 않습니다.

---

## 주요 기능 (v1.0)

### 1. 두 가지 백업 모드
- **수동 기준 날짜 백업 (`ManualFromDate`)**: 설정한 기준 날짜(`start_date`) 이후 게시물을 끝까지 스캔해 미수집 사진·영상만 다운로드합니다.
- **요일 + 시각 자동 백업 (`AutoIncremental`)**: 원하는 요일(`[월]~[일]`, 기본 월~금)과 시각(`HH:mm`, 기본 `22:00`), Wi-Fi/충전 조건을 지정하면 `AlarmManager` + `OneTimeWorkRequest` + `ForegroundService(dataSync)`로 자동 실행됩니다.
  - 최신 글부터 조회하다 **`마지막 자동 백업 성공 시각 - 4일`** 이전 게시물을 만나면 조기 종료(Early Stop)해 금→월 주말 공백 후에도 누락 없이 새 항목만 수집합니다.
  - 실행 완료·설정 변경·기기 재부팅(`BOOT_COMPLETED`)·시간/타임존 변경 시 다음 예정 요일 알람을 자동 재등록합니다.

### 2. Google Photos 호환 로컬 갤러리 저장
- **단일(Flat) 폴더 기본값**: 매달 하위 폴더가 늘어나 Google Photos 백업 토글에서 누락되는 문제를 막기 위해, 기본 경로 `DCIM/KidsBackup/`에 플랫하게 저장합니다. *(연/월 하위 폴더 분리는 OFF 기본값의 선택 옵션)*
- **파일명 규칙**: `YYYYMMDD_자녀명_제목_01.jpg` (경로 탐색 문자 자동 정규화 및 Android 10 `MediaStore` 허용 루트 보정)
- **날짜/EXIF 보정**: 원본 임시 파일을 변조하지 않고 임시 복사본에 JPEG `DateTimeOriginal` EXIF를 기록하며, Android 10+(API 29+)는 `MediaStore` `IS_PENDING` 1→0 원자적 커밋, Android 8~9(API 26~28)는 `lastModified` 보정 + `MediaScannerConnection`을 호출합니다.
- **특수 권한 미사용**: `MANAGE_EXTERNAL_STORAGE` 없이 `MediaStore` API만 사용합니다.

### 3. 중복 방지 · 용량 보호 · 이력 관리
- **영구 중복·재다운로드 방지**: Room DB(`sync_items`, `media_id` PK + `sha256` 해시 2차 중복 제거)를 유지해 Google Photos '여유 공간 확보'나 로컬 파일 정리 후에도 완료 항목을 절대 재다운로드하지 않습니다.
- **기기 용량 보호**: 다운로드 전 기기 잔여 용량이 임계치(기본 2GB, 1~8GB 설정 가능) 미만이면 작업을 안전하게 중단합니다. 다운로드 후 N일 경과 앱 소유 로컬 미디어 자동 정리(기본 OFF)도 선택 옵션으로 제공합니다.
- **필터 & 미리보기**: 다자녀 선택, 게시판(`알림장` / `앨범` / `공지`), 동영상 포함/제외 필터 및 다운로드 전 대상 건수/예상 용량 미리보기를 제공합니다.
- **이력 Master-Detail & 실행 기록 (`sync_runs`)**:
  - **게시물별 탭**: 게시물 단위로 묶인 카드 목록 → 탭하면 개별 사진·영상 상세, 갤러리 바로 열기, 실패 항목만 재시도 가능
  - **실행 기록 탭**: 자동/수동/재시도 모든 실행의 시각·소요 시간·성공/건너뜀/실패·세션 만료·저용량 중단 이력을 영구 기록 (신규 사진 없이 전부 건너뜀된 자동 백업도 확인 가능)
- **보안 저장**: 키즈노트 계정 및 세션 쿠키는 `EncryptedSharedPreferences`(AES-256-GCM)에 암호화 저장되며, 로그·오류 메시지·알림에 평문 노출하지 않습니다.
- **앱 내 업데이트 확인 및 원터치 설치 (v1.0.1+)**: GitHub Releases 최신 버전을 자동으로 확인해 홈 배너·설정 화면에서 바로 APK를 다운로드하고 `FileProvider`를 통해 안전하게 설치합니다. (키즈노트 쿠키 미포함 별도 클라이언트, 모든 리다이렉트 구간 신뢰 호스트·HTTPS 검증)

---

## 기술 스택 & 아키텍처

- **언어 / UI**: Kotlin 2.0, Jetpack Compose, Material 3 (Light/Dark 토스 스타일 테마)
- **SDK**: `minSdk = 26` (Android 8.0+), `targetSdk = 34`, `compileSdk = 34`
- **네트워크**: OkHttp3, Retrofit, `@Synchronized` 영구 `CookieJar`, Kotlinx Serialization (`JsonElement` 유연 파서)
- **로컬 저장**: Room (SQLite, 명시적 `MIGRATION_1_2` / `MIGRATION_2_3`), DataStore Preferences, EncryptedSharedPreferences
- **백그라운드**: AlarmManager, WorkManager (`CoroutineWorker` + `ForegroundInfo`), NotificationManager

### 패키지 구조 (3계층 분리 + 순수 Kotlin 도메인)
```text
app/src/main/java/com/personal/bebesync/
├── data/
│   ├── source/       # [순수 Kotlin] MediaSource 인터페이스 및 KidsNoteSource
│   ├── destination/  # BackupDestination 인터페이스, LocalGalleryDestination, LocalFileCleaner
│   ├── local/        # Room DB(sync_items, sync_runs), DAO, Mapper, Migrations
│   ├── security/     # EncryptedCredentialStore, PersistentCookieJar
│   ├── settings/     # DataStore UserSettingsRepository
│   ├── storage/      # StatFs 기반 잔여 용량 조회
│   ├── update/       # GitHub Releases 업데이트 조회·검증 다운로드, FileProvider APK 설치
│   └── scheduler/    # AlarmManager, BroadcastReceiver(알람/부팅), AutoBackupWorker, 알림
├── domain/           # [순수 Kotlin — android.*/androidx.* 의존성 0건]
│   ├── model/        # SyncConfig, SyncProgress, HistoryPostGroup, SyncRunRecord, AppUpdateInfo
│   └── engine/       # SyncOrchestrator, FileNameFormatter, ScheduleCalculator, HistoryPostGrouper, StorageCleanupGuard, VersionComparator, UpdateChecker
└── ui/
    ├── theme/        # Light/Dark 디자인 토큰 및 시스템 바 동기화
    ├── components/   # 공통 카드·버튼·배지·진행률 컴포넌트
    ├── home/         # 홈 대시보드 · 미리보기 · 수동 백업 · 최근 실행 요약
    ├── history/      # 게시물별 Master-Detail 이력 · 실행 기록 · 실패 재시도
    └── settings/     # 계정/자녀 · 기준 날짜(캘린더) · 저장 경로 · 필터 · 자동 백업 · 용량 보호
```
*(향후 iOS/KMP 포팅을 고려해 `data/source/`와 `domain/`에는 Android 의존성을 두지 않습니다.)*

---

## 빌드 및 검증

JDK 17과 Android SDK 34 환경에서 실행합니다.

```bash
# 디버그 APK 빌드
./gradlew assembleDebug

# JVM 단위 테스트 실행 (180 tests)
./gradlew testDebugUnitTest

# Android Lint 검사
./gradlew lintDebug
```

### 기기 설치 (macOS/로컬 PC)
```bash
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

### Pixel 1 (Android 10) 자동 백업 권장 설정
- `설정 → 앱 및 알림 → BebeSync → 고급 → 배터리 → 배터리 최적화 → 모든 앱 → BebeSync → 최적화하지 않음`
- Google Photos 앱에서 `DCIM/KidsBackup` 폴더 백업을 한 번만 켜 두면 이후 플랫 폴더에 쌓이는 사진·영상이 자동으로 백업됩니다.

---

## 로드맵
- **v1.0.0 (완료)**: 키즈노트 수집 → `DCIM/KidsBackup/` 플랫 저장, EXIF/날짜 보정, 중복 방지, 필터·미리보기·실패 재시도, 잔여 용량 보호, 요일+시각 자동 백업(`-4일` 조기 종료), `sync_runs` 실행 기록, 토스 스타일 UI 및 이력 Master-Detail
- **v1.0.1 (완료)**: GitHub Releases 연동 앱 내 업데이트 확인 · 진행률 다운로드 · `FileProvider` 원터치 설치
- **v2.0 (예정)**: `BackupDestination` 클라우드 구현체(네이버 MYBOX, Google Drive), 저장소별 ON/OFF 토글, 동기화 이력 클라우드 백업/복원
