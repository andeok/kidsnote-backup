# BebeSync v1.0 확정 아키텍처 및 단계별 설계서

## 1. v1.0 범위 및 핵심 원칙
- **집중 범위**: 키즈노트 HTTP API → Android 기기 갤러리(`DCIM/KidsBackup/`) 로컬 저장(구글 포토 자동 백업 연동) 완성.
- **v2.0 연기 항목**: 네이버 마이박스(`MyboxDestination`), 구글 드라이브(`GoogleDriveDestination`), Firebase는 v1.0에서 구현하지 않는다. 단, `BackupDestination` 인터페이스와 `DestinationType` 구조는 v2.0 확장을 위해 그대로 유지한다.
- **순수 Kotlin 경계 (iOS 포팅 고려)**: `data/source/`와 `domain/engine/`(및 `domain/model/`)에는 `android.*` (`Context`, `Uri`, `Log`, `StatFs` 등) 의존성을 일절 두지 않는다.
- **단일(Flat) 폴더 기본값**: 기본 경로는 `DCIM/KidsBackup/` 플랫 저장(`useYearMonthSubfolders = false`)이며, 파일명은 `YYYYMMDD_자녀명_제목_01.jpg`(영상은 `.mp4`) 형식으로 생성한다. 연/월 하위 폴더 분리는 OFF 기본값의 선택 옵션으로만 제공한다.
- **재다운로드 영구 방지**: Room `sync_items`(`media_id` PK, `sha256`, `local_status`, `downloaded_at`, `local_deleted_at`)를 유지하여, 구글 포토 '여유 공간 확보'나 로컬 파일 정리 후에도 `local_status == DONE` 항목은 절대 재다운로드하지 않는다.
- **특수 권한 금지**: `MANAGE_EXTERNAL_STORAGE` 금지. `MediaStore` API(API 29+ `IS_PENDING`, API 26~28 `WRITE_EXTERNAL_STORAGE(maxSdkVersion=28)` + `MediaScannerConnection`)만 사용한다.
- **보안**: 계정·쿠키·토큰·개인 사진 URL·자녀 이름을 로그/오류 메시지/알림에 평문 노출 금지. `docs/kidsnote-api.md`는 Git 추적 제외(`.gitignore`).

## 2. 패키지 구조
```
com.personal.bebesync
├── BebeSyncApp.kt                            # Application & AppContainer (수동 DI)
├── MainActivity.kt                           # 3탭 Compose 진입점 (홈 / 이력 / 설정)
├── data/
│   ├── source/                               # [순수 Kotlin — android.* 금지]
│   │   ├── MediaSource.kt                    # MediaSource, ChildProfile, BoardType, MediaItem, MediaQuery, SourceCredentials, SourceException
│   │   ├── KidsNoteApi.kt                    # Retrofit 인터페이스 (login, me/info, reports, albums, notices)
│   │   └── KidsNoteSource.kt                 # MediaSource 구현체 (자녀 조회, 게시판/날짜 조기 종료 페이지네이션, 스트림 다운로드)
│   ├── destination/
│   │   ├── BackupDestination.kt              # BackupDestination, DestinationType, BackupPayload, BackupResult, BackupPathConfig
│   │   ├── LocalGalleryDestination.kt        # 지정 경로 + Flat 기본 + 파일명 포맷 + EXIF DateTimeOriginal + lastModified + MediaScanner
│   │   └── LocalFileCleaner.kt               # [Step 2] 선택적 N일 경과 로컬 미디어 정리 (MediaStore delete, sync_items 유지)
│   ├── local/
│   │   ├── SyncStatus.kt                     # PENDING, IN_PROGRESS, DONE, FAILED, SKIPPED
│   │   ├── SyncItemEntity.kt                 # sync_items (media_id PK, sha256, board_type, post_title, attachment_index, downloaded_at, local_uri, local_deleted_at 등)
│   │   ├── SyncItemDao.kt                    # Room DAO (중복 조회, 상태 전이, FAILED 조회, Flow)
│   │   ├── RoomSyncItemStore.kt              # domain/engine/SyncItemStore 구현체
│   │   ├── SyncConverters.kt
│   │   └── AppDatabase.kt                    # RoomDatabase (version = 2)
│   ├── settings/
│   │   ├── UserSettings.kt                   # v1.0 설정 데이터 모델 (계정 제외)
│   │   └── UserSettingsRepository.kt         # DataStore Preferences 기반 설정 영속화
│   ├── security/
│   │   ├── CredentialStore.kt                # EncryptedSharedPreferences (AES256-GCM)
│   │   └── PersistentCookieJar.kt            # @Synchronized 영구 쿠키 저장소
│   ├── storage/
│   │   └── AndroidStorageSpaceProvider.kt    # StatFs 기반 잔여 용량 조회 (StorageSpaceProvider 구현체)
│   └── scheduler/                            # [Step 2]
│       ├── AutoBackupScheduler.kt            # AlarmManager 다음 알람 등록/취소 (API 26~30 exact / API 31+ canScheduleExactAlarms 분기)
│       ├── AutoBackupAlarmReceiver.kt        # 알람 수신 → OneTimeWorkRequest 큐잉 + 다음 알람 재등록
│       ├── BootCompletedReceiver.kt          # BOOT_COMPLETED / TIME_CHANGED / TIMEZONE_CHANGED 시 알람 복구
│       ├── AutoBackupWorker.kt               # CoroutineWorker + ForegroundInfo(DATA_SYNC) + AutoIncremental(-4일) + 세션 만료 알림
│       └── SyncNotificationManager.kt        # 진행률 포그라운드 알림 + 세션 만료 알림
├── domain/                                   # [순수 Kotlin — android.* 금지]
│   ├── model/
│   │   ├── SyncConfig.kt                     # SyncFilter, SyncMode (ManualFromDate, AutoIncremental, RetryFailedOnly), SyncPreview
│   │   └── SyncProgress.kt                   # SyncPhase (STOPPED_LOW_STORAGE 포함), SyncProgress, SyncRunSummary
│   └── engine/
│       ├── SyncItemStore.kt                  # Room DAO 추상화 순수 Kotlin 인터페이스
│       ├── StorageSpaceProvider.kt           # 기기 잔여 용량 조회 순수 Kotlin 인터페이스
│       ├── FileNameFormatter.kt              # YYYYMMDD_자녀명_제목_01.ext 생성 & 경로 탐색 방어 sanitize (순수 Kotlin)
│       ├── HashUtils.kt                      # 스트리밍 SHA-256
│       ├── ScheduleCalculator.kt             # [Step 2] 요일 멀티 선택 + HH:mm → 다음 실행 시각 계산 (순수 Kotlin)
│       ├── StorageCleanupGuard.kt            # 기기 용량 임계치 보호 및 로컬 정리 안전 가드
│       └── SyncOrchestrator.kt               # 수동/자동(조기 종료 -4일)/실패 재시도/미리보기/용량 임계치 보호 엔진
└── ui/
    ├── theme/Theme.kt
    ├── AppViewModel.kt                       # 3탭 공유 상태 (설정, 동기화 실행/중지/미리보기, 이력/실패 재시도)
    ├── MainScreen.kt                         # Bottom NavigationBar (홈 / 이력 / 설정)
    ├── home/HomeScreen.kt                    # 대시보드, 미리보기, 수동 백업 실행/중지, 진행률, 다음 자동 백업 시각
    ├── history/HistoryScreen.kt              # 성공/실패 필터, 로그 목록, 실패 항목만 재시도 버튼
    └── settings/SettingsScreen.kt            # 계정/자녀, 기준 날짜, 저장 경로(Flat 기본), 게시판/동영상 필터, 요일+시각 자동 백업, 용량 보호
```

## 3. 두 가지 백업 모드 및 조기 종료 규칙
1. **수동 날짜 지정 백업 (`SyncMode.ManualFromDate(startDateMillis)`)**:
   - 사용자가 설정한 `start_date` 이후 게시물을 최신순으로 스캔하여 `takenAtMillis < startDateMillis` 이전 게시물에 도달할 때까지 전체 조회.
   - 미수집(`local_status != DONE`) 사진·영상만 다운로드.
2. **요일 + 시각 자동 백업 (`SyncMode.AutoIncremental(lastSuccessAtMillis, fallbackStartDateMillis, lookbackDays = 4)`)**:
   - 기본 스케줄: **월~금 (`MONDAY..FRIDAY`), `22:00`**, ON/OFF 토글.
   - `ScheduleCalculator.computeNextTriggerMillis(now, selectedDays, hour, minute)`: 현재 시각(`now`)보다 strictly 이후인 가장 가까운 선택 요일 + `HH:mm` 계산.
   - `AlarmManager` 알람 발동 → `OneTimeWorkRequest`(Wi-Fi/충전 제약) 실행 + 즉시 다음 예정 알람 재등록. 설정 변경·기기 재부팅(`BOOT_COMPLETED`)·시간/타임존 변경 시에도 자동 재등록.
   - **조기 종료(Early Stop)**: `cutoffMillis = if (lastSuccessAtMillis != null) maxOf(fallbackStartDateMillis, lastSuccessAtMillis - 4일) else fallbackStartDateMillis`. 최신 글부터 조회하다 `cutoffMillis` 이전 게시물을 만나면 즉시 페이지네이션을 종료하고 새 항목만 저장한다 (금→월 주말 건너뛰기 누락 방지).
3. **실패 항목만 재시도 (`SyncMode.RetryFailedOnly`)**:
   - Room DB에서 `local_status == FAILED` 레코드만 조회해 재다운로드·저장 시도.

## 4. 단계별 구현 분할
- **v1.0 Step 1**:
  - 순수 Kotlin 경계 분리(`data/source/`, `domain/`에서 `android.*` 0건)
  - `BoardType`(알림장/앨범/공지), `ChildProfile`, `MediaQuery`(날짜 cutoff 조기 종료), `KidsNoteApi`/`KidsNoteSource` 확장
  - `FileNameFormatter`(`YYYYMMDD_자녀명_제목_01.ext`) + `LocalGalleryDestination`(사용자 지정 경로 + 단일 Flat 폴더 기본 + 선택적 연/월 하위 폴더 + EXIF `DateTimeOriginal` + `lastModified` + `MediaScanner`)
  - Room `SyncItemEntity` v2 + `RoomSyncItemStore` + DataStore `UserSettingsRepository`
  - 3탭 네비게이션 골격 + 설정(계정/자녀 선택, 기준 날짜, 저장 경로/Flat 옵션) + 홈(수동 기준 날짜 백업 실행/중지)
  - Step 1 JUnit 단위 테스트 + `Reviewer` `[PASS]`
- **v1.0 Step 2**:
  - 게시판(알림장/앨범/공지)·동영상 포함/제외 필터 UI & 엔진 연동
  - 다운로드 전 대상 건수 미리보기(`previewSync`) UI & 엔진
  - 이력 탭(성공/실패 필터, **"실패 항목만 재시도"**)
  - 기기 잔여 용량 임계치(기본 2GB) 사전 확인 및 안전 중단(`STOPPED_LOW_STORAGE`) + 선택적 N일 경과 로컬 파일 자동 정리(기본 OFF, `sync_items` 유지로 재다운로드 방지)
  - 요일 멀티 선택(`[월]~[일]`, 기본 월~금) + 시각(`HH:mm`, 기본 `22:00`) 자동 백업 UI + `ScheduleCalculator` + `AlarmManager`/`OneTimeWorkRequest`/`BOOT_COMPLETED`/`ForegroundService(DATA_SYNC)` + 조기 종료(`마지막 성공 시각 - 4일`) + 세션 만료 알림
  - Step 2 JUnit 단위 테스트 + `Reviewer` `[PASS]`
