# BebeSync Phase 1 (MVP) 아키텍처 설계서

## 1. 목표 및 범위
- **대상 기기**: Pixel 1 (Android 10, API 29) 및 Android 8.0~14 (`minSdk = 26`, `targetSdk = 34`, `compileSdk = 34`)
- **핵심 시나리오**: 사용자가 키즈노트 계정을 입력·저장하고 홈 화면의 **"지금 백업하기"** 버튼을 누르면, 키즈노트 HTTP API에서 자녀별 사진·영상 목록을 조회해 `DCIM/KidsBackup/{childName}/{YYYY-MM}/`에 EXIF/타임스탬프 보정 후 저장하고, Room DB(`sync_items`)로 중복 저장을 방지한다.
- **범위 제외 (Phase 2/3)**: MYBOX/Google Drive 업로드 구현체, WorkManager 스케줄링, Firebase, 4탭 전체 네비게이션 및 3단계 온보딩은 이번 Phase 1 범위에 포함하지 않는다. 단, `sync_items` 스키마와 `BackupDestination` 인터페이스, `StorageCleanupGuard`는 Phase 2/3 확장을 그대로 수용하도록 설계한다.

## 2. 패키지 구조 (3계층 분리)
```
com.personal.bebesync
├── BebeSyncApp.kt                          # Application & AppContainer (수동 DI)
├── MainActivity.kt                         # Compose 진입점
├── data/
│   ├── local/
│   │   ├── SyncStatus.kt                   # [정의 완료] PENDING, IN_PROGRESS, DONE, FAILED, SKIPPED
│   │   ├── SyncItemEntity.kt               # [정의 완료] sync_items 테이블 (PK: media_id, index: sha256, local_status)
│   │   ├── SyncItemDao.kt                  # [정의 완료] 멱등성 조회/상태 전이/Flow 관찰 DAO
│   │   ├── SyncConverters.kt               # Room TypeConverter (SyncStatus <-> String)
│   │   └── AppDatabase.kt                  # RoomDatabase (version = 1, exportSchema = true)
│   ├── security/
│   │   ├── CredentialStore.kt              # 인터페이스 + EncryptedCredentialStore (EncryptedSharedPreferences)
│   │   └── PersistentCookieJar.kt          # OkHttp CookieJar (EncryptedSharedPreferences에 쿠키 직렬화 영속화)
│   ├── source/
│   │   ├── MediaSource.kt                  # [정의 완료] MediaSource, MediaItem, SourceCredentials, SourceException
│   │   ├── KidsNoteApi.kt                  # Retrofit 인터페이스 + Kotlinx Serialization DTO
│   │   └── KidsNoteSource.kt               # MediaSource 구현체 (로그인/세션, 자녀 조회, 알림장·앨범 페이지네이션, 스트림 다운로드)
│   └── destination/
│       ├── BackupDestination.kt            # [정의 완료] BackupDestination, DestinationType, BackupPayload, BackupResult
│       └── LocalGalleryDestination.kt      # MediaStore 저장(API 29+ IS_PENDING / API 26-28 파일+MediaScanner) + EXIF/타임스탬프 보정
├── domain/
│   ├── model/
│   │   └── SyncProgress.kt                 # SyncPhase, SyncProgress, SyncRunSummary
│   └── engine/
│       ├── HashUtils.kt                    # 스트리밍 SHA-256 계산 유틸
│       ├── StorageCleanupGuard.kt          # 3중 무손실 삭제 가드 (활성 클라우드 전부 DONE + 보관일 경과 + 잔여 용량 임계치 미만)
│       └── SyncOrchestrator.kt             # 수집 -> 중복 체크 -> 다운로드/무결성 검증/SHA-256 -> 대상별 백업 -> Room 커밋
└── ui/
    ├── theme/
    │   └── Theme.kt                        # Material 3 테마
    └── home/
        ├── HomeViewModel.kt                # StateFlow 상태 관리, 자격증명 저장, 수동 백업 실행/취소
        └── HomeScreen.kt                   # 계정 입력 카드, "지금 백업하기" 버튼, 진행률/요약 카드, 최근 동기화 목록
```

## 3. 데이터 흐름 및 상태 전이
1. **인증 & 목록 수집 (`KidsNoteSource`)**
   - `authenticate(credentials)`: 로그인 요청(`POST /kr/login` 또는 JSON 로그인 API, 응답 Set-Cookie가 `PersistentCookieJar`에 자동 저장) 후 `GET /api/v1/me/info`로 세션 유효성 확인.
   - `fetchMediaItems()`:
     - `GET /api/v1/me/info` (또는 자녀 목록 필드 `children`)에서 자녀 목록 획득.
     - 각 자녀별로 알림장(`GET /api/v1_2/children/{childId}/reports/?page_size=50`) 및 앨범(`GET /api/v1_2/children/{childId}/albums/?page_size=50`)을 `next` 커서/페이지가 null이 될 때까지 페이지네이션 조회.
     - `attached_images` / `attached_video` 항목을 `MediaItem`으로 변환 (`mediaId`는 `"report_{id}_img_{imgId}"`, `"album_{id}_img_{imgId}"`, `"report_{id}_vid_{vidId}"`, `"album_{id}_vid_{vidId}"` 형태로 결정적/고유하게 생성).
     - HTTP 401/403 응답 시 `SourceException.SessionExpired` throw.
   - `downloadToFile(item, destinationFile)`:
     - OkHttp 스트리밍으로 `destinationFile`에 기록(메모리에 전체 파일 적재 금지).
     - HTTP `Content-Length`와 실제 기록 바이트가 불일치하거나 0바이트이면 파일 삭제 후 `SourceException.IntegrityError` throw.
     - `item.expectedFileSize`가 존재하고 실제 바이트와 다를 때도 `SourceException.IntegrityError` throw.
2. **오케스트레이션 및 중복 방지 (`SyncOrchestrator`)**
   - `runSync(credentials: SourceCredentials?, onProgress: (SyncProgress) -> Unit): SyncRunSummary`
   - 활성화된 `BackupDestination` 목록 확인 (`destinations.filter { it.isEnabled() }`).
   - 자격증명이 주어지면 `mediaSource.authenticate(credentials)` 실행; 401/세션 만료로 `fetchMediaItems()` 실패 시 자격증명이 있으면 1회 재인증 후 재시도.
   - 각 `MediaItem`에 대해:
     1. **1차 중복 체크 (`media_id`)**: `dao.findByMediaId(item.mediaId)`가 존재하고 `localStatus == DONE`(활성 대상 전부 DONE)이면 다운로드 없이 `skippedCount++`.
     2. 레코드가 없으면 `insertIgnore`로 `PENDING` 삽입 후 `IN_PROGRESS`로 전이 (기존 `FAILED`/`PENDING`/`IN_PROGRESS` 레코드는 `IN_PROGRESS`로 전이해 재시도).
     3. 임시 파일(`cacheDir/sync_tmp/{uuid}`)에 다운로드 -> `HashUtils.sha256(tempFile)` 계산 -> `expectedFileSize` 및 `bytesWritten > 0` 검증.
     4. **2차 중복 체크 (`sha256`)**: `dao.findBySha256AndLocalStatus(sha256, SyncStatus.DONE)`가 존재하면 동일 콘텐츠 파일 중복 생성을 건너뛰고 현재 `media_id` 레코드를 `DONE`(기존 `localUri` 참조, `sha256`, `fileSize` 기록)으로 커밋하고 `skippedCount++`.
     5. 활성화된 `BackupDestination` 순차 실행(`backup(payload)`) 및 `verifiedBytes == fileSize` 검증 후 Room DB에 `DONE`, `sha256`, `fileSize`, `localUri` 커밋.
     6. 개별 항목 실패(`IOException`, `SourceException`, `SecurityException` 등) 시 `error_message`에 **민감정보를 배제한 일반화된 사유**만 기록하고 상태를 `FAILED`로 커밋한 뒤 다음 항목 계속 진행 (단, `CancellationException`은 반드시 재던짐!).
     7. `finally` 블록에서 임시 파일 반드시 삭제.
3. **로컬 갤러리 저장 (`LocalGalleryDestination`)**
   - 저장 경로: `DCIM/KidsBackup/{sanitizedChildName}/{YYYY-MM}/`
     - `sanitizedChildName`: `/`, `\`, `..`, 제어문자 등 경로 탐색/금지 문자 제거, 공백 시 `"default"`.
     - `{YYYY-MM}`: `takenAtMillis` 기준 UTC/시스템 로컬 `SimpleDateFormat("yyyy-MM", Locale.US)` (`YearMonth` 호환).
   - **EXIF/타임스탬프 보정**:
     - JPEG(`image/jpeg`, `.jpg`/`.jpeg`)인 경우 `MediaStore`에 쓰기 전에 임시 복사본(또는 tempFile)에 `ExifInterface`로 `TAG_DATETIME_ORIGINAL`, `TAG_DATETIME_DIGITIZED`, `TAG_DATETIME`이 비어 있을 때 `takenAtMillis` 기준 `"yyyy:MM:dd HH:mm:ss"` 기록 (기존 EXIF가 유효하면 보존).
   - **Android 10+ (API >= 29, Pixel 1 핵심 경로)**:
     - `MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)` 또는 `MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)` 사용.
     - `ContentValues`: `DISPLAY_NAME`, `MIME_TYPE`, `RELATIVE_PATH = "DCIM/KidsBackup/$childDir/$yearMonth"`, `DATE_TAKEN = takenAtMillis`, `DATE_MODIFIED = takenAtMillis / 1000`, `IS_PENDING = 1`.
     - `contentResolver.openOutputStream(uri)`로 복사 후 `IS_PENDING = 0` 업데이트.
     - 복사 중 예외 발생 시 생성된 pending `uri`를 `contentResolver.delete(uri, null, null)`로 정리.
   - **Android 8~9 (API 26~28 호환 경로)**:
     - `Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM)` 하위에 디렉토리 생성, 파일 복사 후 `targetFile.setLastModified(takenAtMillis)` 설정, `MediaScannerConnection.scanFile(...)` 호출.
   - **특수 권한 금지**: `MANAGE_EXTERNAL_STORAGE` 선언 금지. `WRITE_EXTERNAL_STORAGE`는 `android:maxSdkVersion="28"`으로만 선언.
4. **무손실 용량 정리 가드 (`StorageCleanupGuard`)**
   - Phase 1에서는 로컬 삭제를 자동 실행하지 않되, Phase 3에서 사용할 핵심 불변 규칙을 도메인 가드로 먼저 구현·단위 테스트한다:
     - `canSafelyDeleteLocal(item, enabledCloudDestinations, retentionDays, freeSpaceBytes, thresholdBytes, nowMillis)`:
       1. `enabledCloudDestinations`가 **비어 있지 않고**, 활성화된 모든 클라우드 대상의 상태가 `SyncStatus.DONE`이어야 함 (클라우드 백업이 하나도 켜져 있지 않으면 무조건 `false`!).
       2. `item.localStatus == SyncStatus.DONE` 및 `item.localDeletedAtMillis == null`.
       3. `nowMillis - item.updatedAtMillis >= retentionDays * 86_400_000L` (보관 경과일 충족).
       4. `freeSpaceBytes < thresholdBytes` (기기 잔여 용량이 임계치 미만).
       - 위 조건 중 하나라도 미충족 시 반드시 `false` 반환.

## 4. 보안 및 개인정보 보호 규칙 (필수 준수)
- `EncryptedSharedPreferences` (`MasterKey.KeyScheme.AES256_GCM`)로 키즈노트 아이디/비밀번호 및 세션 쿠키 저장.
- `Log.*`, 예외 메시지, UI 오류 표시, Room `error_message`에 계정(ID/PW), 쿠키, 토큰, 개인 사진 URL, 자녀 이름을 평문으로 출력하지 않는다.
- `HttpLoggingInterceptor`의 `BODY` / `HEADERS` 레벨 사용 금지.
- `AndroidManifest.xml`에 `android:allowBackup="false"`, `usesCleartextTraffic` 미선언(HTTPS 기본).

## 5. Phase 1 완료 기준 및 필수 단위 테스트
- `SyncItemDaoTest` (Robolectric + Room in-memory DB): 삽입, `media_id` 중복 방지(`insertIgnore`), `sha256` 중복 조회, 상태 전이(`PENDING -> IN_PROGRESS -> DONE/FAILED`), 최근 목록/카운트 Flow 검증.
- `KidsNoteSourceTest` (OkHttp `MockWebServer`): 로그인 + 쿠키 영속화(`PersistentCookieJar`), 자녀/알림장/앨범 페이지네이션 조회, 스트림 다운로드 성공, 401 세션 만료(`SessionExpired`), 파일 크기 불일치(`IntegrityError`) 검증.
- `SyncOrchestratorTest`: 신규 항목 정상 백업, `media_id` 중복 스킵, `sha256` 동일 콘텐츠 중복 스킵, 네트워크/무결성 실패 시 `FAILED` 기록 후 다음 항목 계속 진행 및 재시도 가능 여부, 세션 만료 시 1회 재인증, 임시 파일 정리 검증.
- `LocalGalleryDestinationTest` (Robolectric `@Config(sdk = [29])` 및 경로/EXIF 유틸 테스트): 경로 생성(`DCIM/KidsBackup/{childName}/{YYYY-MM}`), 경로 탐색 문자 sanitize, JPEG EXIF 날짜 기록 검증.
- `StorageCleanupGuardTest`: 3가지 조건 각각 미충족 시 `false`, 클라우드 대상 비활성 시 `false`, 3가지 모두 충족 시 `true` 경계값 검증.
- 빌드 검증: `./gradlew assembleDebug`, `./gradlew testDebugUnitTest`, `./gradlew lintDebug` 모두 에러 없이 통과.
