# Kidsnote Auto-Backup Service

> **⚠️ 비공식 도구 및 면책 조항 (Disclaimer)**
> - 본 프로젝트는 **키즈노트(Kidsnote) 또는 주식회사 키즈노트와 어떠한 제휴·승인·연관도 없는 비공식(Unofficial) 오픈소스 프로젝트**입니다.
> - 본 소프트웨어는 **학부모 본인의 자녀 사진·동영상을 비영리 개인 소장 목적으로 백업하기 위한 셀프호스팅 도구**로만 제공됩니다.
> - 타인의 계정 무단 사용, 상업적/유료 서비스 운영, 과도한 자동화 요청 등 제3자 서비스의 이용약관 또는 관련 법령(개인정보보호법 등)을 위반하는 용도로 사용하지 마세요.
> - 본 소프트웨어는 [MIT License](LICENSE)에 따라 **"있는 그대로(AS IS)"** 제공되며, 사용 과정에서 발생하는 모든 법적·기술적 책임은 사용자 본인에게 있습니다.

어린이집 키즈노트(Kidsnote) 알림장·앨범 원본 사진 및 동영상을 자동 수집하여 EXIF 촬영 시각을 보정하고, 다중 사용자·다중 저장소 채널(**SFTP/픽셀 1 Outbox**, **네이버 MYBOX**, **OneDrive** 등)로 안전하게 백업하는 경량 셀프호스팅 서비스입니다.

- **경량 단일 컨테이너 아키텍처:** 무료 VM(RAM 1GB) 환경 기준 실측 메모리 **~172 MiB** (`mem_limit: 640m`, Java 25 + Spring Boot 4 + SQLite WAL + React 정적 SPA 번들, 프로덕션 컨테이너에 Node.js 미포함)
- **Zero-Credential Storage:** 키즈노트 아이디·비밀번호는 세션 발급 1회에만 메모리에서 사용하고 DB·파일·로그에 절대 저장하지 않습니다. `sessionid`, `child_id`, 저장소 토큰(PAT)은 모두 **AES-256-GCM**으로 암호화해 저장합니다.
- **서비스 계정 분리:** 초대 코드 기반 자체 회원가입(`users`, BCrypt)과 `ROLE_ADMIN` 관리 기능(초대 코드 발급·목록·미사용 삭제, 비동기 수동 배치 실행)을 제공합니다.

---

## 빠른 시작 (Docker Compose 운영 배포)

### 1. 디렉토리 및 `.env` 준비
```bash
mkdir -p data staging outbox
cp .env.example .env
```

`.env` 파일에 필수 환경변수를 설정합니다.
```dotenv
# 필수: 32바이트(256-bit) Base64 마스터 키 (절대 분실/유출 금지)
KIDSNOTE_MASTER_KEY=<openssl rand -base64 32 결과>

# 최초 1회 관리자 계정 시딩 (users 테이블이 비어 있을 때만 동작, 생성 후 제거 권장)
APP_BOOTSTRAP_ADMIN_USERNAME=admin
APP_BOOTSTRAP_ADMIN_PASSWORD=<강력한 비밀번호>

# 호스트 UID/GID (id -u / id -g 확인, 기본값 1000)
APP_UID=1000
APP_GID=1000
```

### 2. 빌드 및 실행
```bash
docker compose up -d --build
```

- 컨테이너는 기본적으로 `127.0.0.1:8080`에만 바인딩됩니다(`docker-compose.yml`).
- 호스트에 **Caddy** 또는 **Nginx**를 두어 HTTPS 종단 후 `127.0.0.1:8080`으로 프록시하세요([docker/Caddyfile.example](docker/Caddyfile.example) 참고).
- 헬스체크 확인:
  ```bash
  curl -s http://127.0.0.1:8080/actuator/health
  # {"groups":["liveness","readiness"],"status":"UP"}
  ```

---

## 픽셀 1 (SFTP Outbox + FolderSync) 연동 가이드

서버가 폰으로 직접 전송(Push)하지 않고, 서버의 `./outbox/<userId>/<subPath>` 폴더에 원자적 복사(`ATOMIC_MOVE`)로 쌓아두면 픽셀폰이 SFTP로 당겨가는(Pull) 구조입니다.

1. 웹 UI **`전달 채널`**에서 `SFTP / 픽셀 Outbox` 채널을 추가하고 하위 폴더명(예: `pixel`)을 지정한 뒤 키즈노트 소스와 구독을 연결합니다.
2. 픽셀폰에 **Tailscale** 및 **FolderSync** 앱을 설치합니다. *(Tailscale WireGuard 터널을 쓰면 집 공유기 22번 포트 차단이나 포트포워딩 없이 안전하게 접속됩니다.)*
3. FolderSync에서 SFTP 계정(호스트: 서버 Tailscale IP, 포트: `22`)을 등록하고 폴더 페어 1개를 추가합니다.
   - **원격 폴더:** `<프로젝트 경로>/outbox/<userId>/<subPath>`
   - **로컬 폴더:** `/DCIM/Kidsnote` (Google Photos 백업 폴더 포함)
   - **방향:** 원격 → 로컬 (단방향), **동기화 후 원격 파일 삭제**, **Wi-Fi 전용**

---

## 로컬 개발 및 테스트

### 프론트엔드 (`frontend/`)
```bash
npm --prefix frontend ci
npm --prefix frontend run typecheck
npm --prefix frontend test -- --run
npm --prefix frontend run build
```

### 백엔드 (Java 25 + Maven)
```bash
mvn -B -ntp clean test
mvn -B -ntp package -DskipTests
```

### 로컬 HTTP 미리보기 실행 (개발 전용)
> 프로덕션에서는 반드시 HTTPS 리버스 프록시 뒤에서 기본값(`APP_SESSION_COOKIE_SECURE=true`)을 유지하세요.
```bash
KIDSNOTE_MASTER_KEY="$(openssl rand -base64 32)" \
APP_SESSION_COOKIE_SECURE=false \
APP_BOOTSTRAP_ADMIN_USERNAME=admin \
APP_BOOTSTRAP_ADMIN_PASSWORD=preview-pass-123 \
java -Xmx384m -jar target/app.jar
```

---

## 참고 문서
- [SPEC.md](SPEC.md) — 전체 시스템 아키텍처, DB 스키마, 배치 및 SPA 명세
- [AGENTS.md](AGENTS.md) — 보안 제약(Zero-Credential Storage), HTTP 클라이언트 격리, 테스트 가이드
- [docker/Caddyfile.example](docker/Caddyfile.example) — Caddy HTTPS 리버스 프록시 설정 예시

---

## 라이선스

이 프로젝트는 [MIT License](LICENSE)를 따릅니다.
