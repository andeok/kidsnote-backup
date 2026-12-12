# Kidsnote Auto-Backup Service Specification (`spec.md`)

## 1. 프로젝트 개요
어린이집 알림장(키즈노트)에 평일 오후 올라오는 아이 사진을 자동으로 수집하고, EXIF 촬영 날짜를 보정한 뒤 사용자별 원하는 백업 채널(SFTP/픽셀1, 네이버 MYBOX 등)로 자동 전송하는 **지인 초대제 모바일 반응형 웹 & 배치 서비스**입니다.

- **Phase 1 (MVP):** 부부 2명 운영 (아이 1명 공동 구독 → 남편: 픽셀 1 SFTP Outbox, 아내: 갤럭시 S20 네이버 MYBOX)
- **Phase 2 (확장):** 지인 3~10명 규모로 확장 (초대제 가입, Google Drive / 텔레그램 봇 채널 추가)

---

## 2. 기술 스택 및 인프라 제약
- **Backend:** Java 25 (LTS), Spring Boot 4.x 최신 보안 패치 버전 (Web REST API + Security + Scheduling)
- **Frontend:** React 최신 보안 패치 버전 (SPA, 모바일 반응형 웹, Tailwind CSS, 필요 시 PWA 매니페스트 추가) — 정적 빌드 결과물을 Caddy/Nginx 또는 Spring Boot 정적 리소스로 서빙 (운영 VM에 Node.js 런타임 미사용)
- **보안 패치 원칙:** JDK, Spring Boot, React 및 주요 의존성은 알려진 취약점(CVE)이 패치된 최신 안정 버전을 유지
- **Database:** SQLite (WAL 모드, 별도 DB 서버 없음)
- **HTTP Client:** Java 표준 `java.net.http.HttpClient` (API 호출용 / 이미지 다운로드용 클라이언트 분리)
- **EXIF 처리:** Apache Commons Imaging (또는 `exiftool` 래핑)
- **운영 환경:** 무료 클라우드 리눅스 VM (**RAM 1GB 기준**, JVM 힙 `-Xms64m -Xmx384m` 제한), Caddy/Nginx HTTPS 리버스 프록시

---

## 3. 핵심 보안 및 계정 분리 원칙 (MANDATORY)

### 3.1 서비스 계정과 키즈노트 계정의 완전 분리
1. **서비스 자체 계정 (`users`):**
   - 지인은 본 서비스에 **초대 코드(Invite Code)**를 통해 가입하며, 서비스 전용 아이디/비밀번호(BCrypt 해시 저장)로 로그인합니다.
   - 로그인 후 대시보드에서 키즈노트 연동 및 백업 채널을 설정합니다.
2. **키즈노트 계정 무저장(Zero-Credential Storage) 원칙:**
   - **키즈노트 아이디와 비밀번호는 DB, 파일, 로그 등 그 어디에도 절대 저장하지 않습니다.**
   - 사용자가 웹 UI의 [키즈노트 연동/갱신] 화면에서 키즈노트 ID/PW를 입력하면, 백엔드는 메모리 내에서만 1회성으로 키즈노트 로그인 API를 호출하여 `sessionid` 쿠키(및 `child_id`)를 획득한 뒤 **입력받은 ID/PW 참조를 즉시 파기**합니다.
   - DB에는 오직 **AES-256-GCM으로 암호화된 `sessionid`와 `child_id`**만 저장합니다.
   - 세션이 만료(`302`, `401`, `403`, HTML 응답)되면 자동 재로그인을 시도하지 않고 상태를 `EXPIRED`로 전환한 뒤 사용자에게 알림을 보내 웹 UI에서 직접 재인증하도록 유도합니다.

---

## 4. 데이터베이스 스키마 (SQLite)

### 4.1 `users` (서비스 계정)
- `user_id` (PK), `username` (UNIQUE), `password_hash` (BCrypt), `role` (`ADMIN`, `USER`), `alert_webhook_url`, `created_at`

### 4.2 `invite_codes` (지인 초대제 관리)
- `code` (PK), `created_by` (FK), `used_by` (FK, NULL), `expires_at`, `created_at`

### 4.3 `kidsnote_sources` (수집원: 자녀 단위)
- `source_id` (PK), `owner_user_id` (FK -> `users`), `label` (예: "우리 아이")
- `encrypted_child_id` (TEXT, AES-256-GCM 암호화)
- `encrypted_session_id` (TEXT, AES-256-GCM 암호화)
- `status` (`ACTIVE`, `EXPIRED`, `PAUSED`), `last_checked_at`, `created_at`

### 4.4 `delivery_targets` (전달 채널 인스턴스)
- `target_id` (PK), `owner_user_id` (FK -> `users`), `label` (예: "남편 픽셀1", "아내 MYBOX")
- `channel_type` (`SFTP_OUTBOX`, `NAVER_MYBOX`, 향후 `GOOGLE_DRIVE`, `TELEGRAM`)
- `encrypted_config_json` (TEXT, AES-256-GCM 암호화 — 채널별 PAT, 폴더 ID, 만료일, Outbox 경로 등)
- `status` (`ACTIVE`, `AUTH_FAILED`, `QUOTA_FULL`, `PAUSED`), `created_at`

### 4.5 `subscriptions` (수집원 ↔ 전달 대상 N:M 매핑)
- `source_id` (FK), `target_id` (FK), `enabled` (INTEGER 1/0) — PK(`source_id`, `target_id`)

### 4.6 `collected_photos` (수집된 원본 사진)
- `photo_id` (PK), `source_id` (FK), `report_id`, `image_id`, `taken_at`, `file_name`, `staging_path`, `created_at`
- UNIQUE(`source_id`, `image_id`)

### 4.7 `delivery_jobs` (사진 × 타겟별 전송 큐)
- `job_id` (PK), `photo_id` (FK), `target_id` (FK)
- `status` (`PENDING`, `SUCCESS`, `FAILED`, `EXPIRED`), `retry_count`, `next_retry_at`, `last_error`, `updated_at`
- UNIQUE(`photo_id`, `target_id`)

---

## 5. 백엔드 서비스 및 배치 아키텍처

### 5.1 스케줄링 및 수집 (`KidsnoteCollectionService`)
- 평일 `15:00`, `15:30`, `18:00` (KST) 실행.
- 활성 `kidsnote_sources`를 순차 순회 (소스 간 15~45초 랜덤 대기, 이미지 다운로드 간 500~1500ms 랜덤 지터).
- API용 `HttpClient`는 `Redirect.NEVER`로 설정하여 세션 만료(`302`/HTML)를 즉시 감지.
- 이미지 다운로드용 `HttpClient`는 쿠키를 포함하지 않음.
- `staging/`에 다운로드 → 알림장 `created` 시각 기준 EXIF `DateTimeOriginal` 보정 → 단일 트랜잭션으로 `collected_photos` 및 구독 중인 `delivery_targets`별 `PENDING` 잡 생성.

### 5.2 채널 분기 전달 (`PhotoDeliveryService` & `DeliveryChannelHandler`)
- 전략/레지스트리 패턴으로 `ChannelType`별 핸들러 분기.
- **Phase 1 구현 핸들러:**
  1. `SftpOutboxHandler`: `staging/` 파일을 `outbox/.tmp_{fileName}`으로 복사 후 `ATOMIC_MOVE`로 확정. (픽셀 1 FolderSync가 가져간 뒤 원본 삭제)
  2. `NaverMyboxHandler`: `Authorization: Bearer {PAT}` 사용. `yyyy-MM` 월별 폴더 자동 생성/캐싱 → `POST /v1/drive/files`로 1회용 `uploadUrl` 발급 → `multipart/form-data`의 `Filedata` 필드로 업로드.
- **장애 격리 및 단락 차단:** `AUTH_FAILED` 또는 `QUOTA_FULL` 발생 시 해당 타겟 상태를 즉시 중단하고, 같은 배치 내 남은 잡 호출을 건너뜀. `RETRYABLE` 오류만 지수 백오프(10분~24시간, 최대 10회) 적용.

### 5.3 스테이징 정리 (`StagingCleanupService`)
- 모든 구독 잡이 `SUCCESS`인 사진의 `staging/` 파일 즉시 삭제.
- 생성 후 **14일 초과**한 미완료 사진은 잔여 잡을 `EXPIRED` 처리하고 `staging/` 파일 강제 삭제 (무료 VM 디스크 보호).

---

## 6. 프론트엔드 (React 모바일 반응형 SPA) 화면 구성
> 백엔드는 `/api/**` JSON REST API를 제공하며, 프론트엔드는 React 클라이언트 라우팅으로 아래 화면을 구성합니다.
1. **로그인 / 초대코드 회원가입 (`/login`, `/signup`)**: 서비스 전용 계정 인증.
2. **메인 대시보드 (`/`)**:
   - 상단 상태 배너 (세션 만료 / MYBOX 토큰 만료 시 빨간색 경고 및 원클릭 갱신 버튼)
   - 최근 수집된 사진 수, 마지막 실행 시각, 채널별 전송 현황 요약.
3. **키즈노트 연동 관리 (`/sources`)**:
   - 연동 폼(ID/PW 입력 → 서버 메모리에서 로그인 API 호출 후 `sessionid`·`child_id`만 암호화 저장, "계정 정보는 저장되지 않습니다" 안내 문구 명시).
   - 세션 만료 시 재연동 버튼.
4. **백업 채널 설정 (`/targets`)**:
   - 카드형 채널 선택: **네이버 MYBOX (PAT 입력 및 연결 테스트)**, **SFTP/픽셀 1 (Outbox 경로 확인)** (Phase 2: Google Drive, 텔레그램 추가).
   - 구독 토글 (어떤 아이의 사진을 어느 채널로 보낼지 연결).
5. **관리자 페이지 (`/admin`, `ADMIN` 전용)**: 초대 코드 발급 및 전체 배치 수동 실행 트리거.
