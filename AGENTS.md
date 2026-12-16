# AI Coding Agent Guidelines (`agents.md`)

이 문서는 본 프로젝트에서 코드를 생성·수정하는 AI 코딩 에이전트가 반드시 준수해야 할 규칙과 아키텍처 가이드를 정의합니다. 모든 작업 전 `spec.md`를 먼저 숙지하세요.

---

## 1. 절대 위반 금지 규칙 (Hard Constraints)

1. **키즈노트 계정 정보 무저장 (Zero-Credential Storage):**
   - 키즈노트 로그인 아이디(`username`/`email`)와 비밀번호(`password`)를 DB 컬럼, 로컬 파일, 환경변수, 캐시, 애플리케이션 로그에 **절대 저장하거나 출력하지 마세요.**
   - 컨트롤러/서비스에서 키즈노트 로그인 요청 DTO를 받은 경우, `KidsnoteApiClient.login()` 호출 직후 로컬 변수 범위를 벗어나게 하여 GC 대상이 되도록 하고, DB에는 오직 AES-256-GCM으로 암호화된 `sessionid`와 `child_id`만 저장합니다.
   - `toString()`, 로그 출력, 예외 메시지에 비밀번호, `sessionid`, `PAT`, `encrypted_config_json` 복호화 결과가 절대 노출되지 않도록 마스킹하거나 제외하세요.

2. **서비스 계정과 키즈노트 계정의 엄격한 분리:**
   - Spring Security(또는 세션 기반 인증)는 오직 본 서비스의 `users` 테이블만 대상으로 합니다.
   - 키즈노트 연동 로직은 로그인된 서비스 유저의 하위 리소스(`kidsnote_sources`) 관리 기능으로만 구현합니다.

3. **무료 VM(RAM 1GB) 경량화 준수:**
   - Redis, Kafka, Elasticsearch, 무거운 ORM 캐시 등 외부 인프라 의존성을 임의로 추가하지 마세요.
   - DB는 SQLite(WAL 모드)를 사용하며, 단순 JDBC(`JdbcTemplate` 또는 `sqlite-jdbc`)를 우선 권장합니다.

---

## 2. 아키텍처 및 코딩 컨벤션

### 2.1 패키지 구조 (권장)
```text
com.kidsnote.backup
├── config          # Security, SQLite, Crypto, HttpClient 설정
├── domain          # 불변 Record/Entity (User, KidsnoteSource, DeliveryTarget, CollectedPhoto, DeliveryJob)
├── repository      # SQLite JDBC Repository
├── client          # 외부 통신 (KidsnoteApiClient, NaverMyboxApiClient)
├── channel         # DeliveryChannelHandler 인터페이스 및 구현체 (SftpOutboxHandler, NaverMyboxHandler)
├── service         # 비즈니스 로직 (BackupBatchService, KidsnoteCollectionService, PhotoDeliveryService, StagingCleanupService)
├── web             # REST API Controller 및 Request/Response DTO (React SPA 연동)
└── util            # CryptoService (AES-256-GCM), ExifNormalizer
```

### 2.2 HTTP 클라이언트 및 외부 연동 규칙
- **클라이언트 분리:** 키즈노트 API 호출용 `HttpClient`는 `followRedirects(HttpClient.Redirect.NEVER)`를 강제하여 `302` 리다이렉트 시 세션 만료(`SessionExpiredException`)를 즉시 던져야 합니다.
- **쿠키 격리:** 원본 이미지 CDN 다운로드용 `HttpClient`에는 `sessionid` 쿠키를 절대 실어 보내지 마세요.
- **요청 간격(Rate Limiting):** 키즈노트 이미지 다운로드는 단일 스레드로 순차 실행하며, 요청 간 `500ms ~ 1,500ms` 랜덤 지터를 반드시 유지합니다.
- **Atomic File Handling:** `SftpOutboxHandler`는 `staging/` 파일을 `outbox/.tmp_{fileName}`으로 복사한 뒤 `StandardCopyOption.ATOMIC_MOVE`로 이름을 변경해야 합니다. (`staging/` 원본을 직접 move하면 다른 채널 실패 시 재시도가 불가능하므로 반드시 copy 후 rename)

### 2.3 예외 처리 및 장애 격리
- P0+r4B31\채널 핸들러의 모든 실패는 `DeliveryException(ErrorCategory, message, cause)`로 래핑합니다.
  - `AUTH_FAILED`: HTTP 401/403 인증 실패 → 타겟 상태 `AUTH_FAILED` 전환 및 당일 배치 단락 차단.
  - `QUOTA_FULL`: 저장소 용량 초과 → 타겟 상태 `QUOTA_FULL` 전환 및 단락 차단.
  - `RETRYABLE`: 네트워크 오류, 429, 5xx → 지수 백오프 재시도.
- 배치 루프 내 특정 `source`나 `target`의 예외가 다른 사용자의 수집/전달을 중단시켜서는 안 됩니다.

---

## 3. 프론트엔드 (React) 및 최신 버전 보안 가이드
- **최신 보안 패치 버전 유지:** Java 25, Spring Boot 4.x, React 및 주요 라이브러리는 모두 보안 패치가 적용된 최신 안정 버전을 사용합니다.
- **경량 SPA 배포:** 무료 VM(RAM 1GB) 환경에서 별도의 Node.js/SSR 런타임을 띄우지 않고, React 정적 빌드(SPA) 결과물을 리버스 프록시(Caddy/Nginx) 또는 Spring Boot 정적 리소스로 서빙합니다.
- 모바일 브라우저(갤럭시/아이폰)에서 한 손으로 조작하기 편한 **모바일 우선(Mobile-First) 반응형 레이아웃**(Tailwind CSS)으로 작성합니다.
- 백엔드와는 `/api/**` JSON REST API로 통신하며, 세션 기반 인증 사용 시 모든 상태 변경 요청(`POST`, `PUT`, `PATCH`, `DELETE`)에 CSRF 토큰(예: `CookieCsrfTokenRepository`)을 포함합니다.
- 키즈노트 연동 화면에는 *"입력하신 키즈노트 계정은 세션 발급에만 1회 사용되며 서버에 저장되지 않습니다"*라는 안내 문구를 항상 표시합니다.

---

## 4. 테스트 및 검증 가이드
- 새로운 채널 핸들러나 서비스 로직을 작성할 때는 외부 API를 직접 호출하지 않는 **단위 테스트(Mock/Stub 활용)**를 함께 작성합니다.
- 특히 아래 4가지 시나리오는 반드시 테스트로 검증하세요:
  1. 키즈노트 세션 만료(`302` 또는 `401`) 시 상태가 `EXPIRED`로 전이되고 예외가 격리되는지.
  2. 채널 1(`SFTP_OUTBOX`) 성공 + 채널 2(`NAVER_MYBOX`) 실패 시 `staging/` 파일이 삭제되지 않고 실패 채널만 재시도 대상에 남는지.
  3. 두 채널 모두 성공 시 `staging/` 파일이 정상 삭제되는지.
  4. `CryptoService`의 AES-256-GCM 암복호화가 매번 다른 IV를 생성하며 정상 복호화되는지.

---

## 5. 에이전트 역할 분담 및 작업 워크플로우 (필수 준수)

### 5.1 지휘자 (Orchestrator)
- 요구사항 분석, 계획 수립, 격리된 Git worktree 및 서브에이전트 생성·지휘, 권한 승인, 최종 검증·병합·배포·보고만 담당합니다.
- **작업 규모(핫픽스·문서 수정 포함)와 무관하게 지휘자는 코드나 문서를 직접 수정하지 않습니다.**

### 5.2 코더 / 복잡코더 (Implementation)
- 모든 코드·테스트·문서 작성 및 수정은 격리된 Git worktree에서 `코더` 프로필이 수행합니다.
- 설계·동시성·보안 등 복잡도가 높은 구현은 `복잡코더` 프로필에 위임합니다.
- 작업 완료 시 관련 테스트를 반드시 실행합니다.

### 5.3 검토자 (Independent Read-Only Review)
- `코더`/`복잡코더`의 작업이 끝난 뒤 `main` 병합 전, 읽기 전용(Read-Only) 새 대화 컨텍스트에서 독립 검토합니다.
- 검토 항목: Git diff, `AGENTS.md` 보안 제약, 경계 조건, 누락 테스트.

### 5.4 표준 파이프라인
`지휘자(분석·계획·지휘) → 코더/복잡코더(구현·테스트) → 검토자(독립 검토) → 지휘자(병합·배포·보고)`
