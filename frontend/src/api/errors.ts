import type { ApiErrorResponse } from './types';

/**
 * Maps the backend ApiErrorResponse.code values to friendly Korean messages.
 * Codes must match com.kidsnote.backup.web.* exactly.
 */
const CODE_MESSAGES: Record<string, string> = {
  AUTH_FAILED: '아이디 또는 비밀번호가 올바르지 않습니다.',
  UNAUTHORIZED: '로그인이 필요합니다. 다시 로그인해 주세요.',
  FORBIDDEN: '접근 권한이 없습니다.',
  CSRF_REJECTED: '보안 토큰이 만료되었습니다. 페이지를 새로고침한 뒤 다시 시도해 주세요.',
  VALIDATION_FAILED: '입력값을 다시 확인해 주세요.',
  MALFORMED_BODY: '요청 형식이 올바르지 않습니다.',
  TYPE_MISMATCH: '요청 형식이 올바르지 않습니다.',
  METHOD_NOT_ALLOWED: '지원하지 않는 요청 방식입니다.',
  NOT_FOUND: '요청한 항목을 찾을 수 없습니다.',
  INTERNAL_ERROR: '일시적인 오류가 발생했습니다. 잠시 후 다시 시도해 주세요.',
  INVITE_CODE_UNAVAILABLE: '사용할 수 없거나 만료된 초대 코드입니다.',
  INVITE_CODE_NOT_FOUND: '해당 초대 코드를 찾을 수 없습니다. 이미 삭제되었을 수 있습니다.',
  INVITE_CODE_ALREADY_USED: '이미 사용된 초대 코드라 삭제할 수 없습니다.',
  USERNAME_TAKEN: '이미 사용 중인 아이디입니다. 다른 아이디를 입력해 주세요.',
  SOURCE_NOT_FOUND: '키즈노트 연동 정보를 찾을 수 없습니다.',
  SOURCE_NOT_OWNED: '해당 연동에 접근할 권한이 없습니다.',
  SOURCE_EXPIRED: '키즈노트 세션이 만료되었습니다. 재인증이 필요합니다.',
  SOURCE_NOT_ACTIVE: '활성 상태인 연동만 수동 백업을 실행할 수 있습니다.',
  NO_ENABLED_TARGETS: '연결된 백업 채널이 없습니다. 먼저 백업 채널과 구독을 연결해 주세요.',
  BACKUP_COOLDOWN: '최근에 수동 백업을 실행했습니다. 잠시 후 다시 시도해 주세요.',
  INVALID_STATUS: '허용되지 않는 상태 변경입니다.',
  INVALID_PREVIEW_TOKEN: '자녀 조회 세션이 만료되었거나 올바르지 않습니다. 다시 조회해 주세요.',
  INVALID_CHILD_SELECTION: '선택한 자녀 정보가 올바르지 않습니다.',
  KIDSNOTE_AUTH_FAILED: '키즈노트 계정 로그인에 실패했습니다. 아이디와 비밀번호를 확인해 주세요.',
  KIDSNOTE_UNAVAILABLE: '키즈노트 서버에 연결할 수 없습니다. 잠시 후 다시 시도해 주세요.',
  TARGET_NOT_FOUND: '백업 채널을 찾을 수 없습니다.',
  TARGET_NOT_OWNED: '해당 채널에 접근할 권한이 없습니다.',
  UNSUPPORTED_CHANNEL: '지원하지 않는 백업 채널입니다.',
  CHANNEL_TYPE_MISMATCH: '채널 유형이 일치하지 않습니다. 다시 선택해 주세요.',
  PAT_REQUIRED: '네이버 MYBOX PAT를 입력해 주세요.',
  ROOT_FOLDER_REQUIRED: '네이버 MYBOX 루트 폴더 ID를 입력해 주세요.',
  ONEDRIVE_CLIENT_ID_REQUIRED: 'OneDrive Client ID를 입력해 주세요.',
  ONEDRIVE_REFRESH_TOKEN_REQUIRED: 'OneDrive Refresh Token을 입력해 주세요.',
  INVALID_ONEDRIVE_FOLDER_PATH: 'OneDrive 폴더 경로가 올바르지 않습니다. (상대 경로, 예: Kidsnote)',
  OUTBOX_SUBDIR_REQUIRED: 'Outbox 하위 경로를 입력해 주세요.',
  INVALID_OUTBOX_SUBDIR: 'Outbox 하위 경로가 올바르지 않습니다. (예: pixel1)',
  INVALID_FIELD: '입력값에 허용되지 않는 문자가 있습니다.',
  BATCH_ALREADY_RUNNING: '이미 백업 배치가 실행 중입니다.',
  INVALID_SINCE_DATE: '수집 시작일은 YYYY-MM-DD 형식으로 입력해 주세요.',
  INVALID_WEBHOOK_URL: '웹훅 URL이 올바르지 않거나 허용되지 않습니다. https 주소인지 확인해 주세요.',
  ALERT_WEBHOOK_NOT_CONFIGURED: '알림 웹훅이 설정되어 있지 않습니다. 먼저 웹훅 URL을 저장해 주세요.',
  ALERT_WEBHOOK_FAILED: '알림 발송에 실패했습니다. 웹훅 URL과 메신저 설정을 확인해 주세요.',
  INVALID_CURRENT_PASSWORD: '현재 비밀번호가 일치하지 않습니다.',
  SAME_PASSWORD: '새 비밀번호는 현재 비밀번호와 달라야 합니다.',
  INVALID_PASSWORD: '새 비밀번호는 8자 이상 100자 이하로 입력해 주세요.',
  USER_NOT_FOUND: '계정을 찾을 수 없습니다. 다시 로그인해 주세요.',
};

const FALLBACK = '일시적인 오류가 발생했습니다. 잠시 후 다시 시도해 주세요.';

export function koreanMessageForCode(code: string | null | undefined): string {
  if (code && CODE_MESSAGES[code]) return CODE_MESSAGES[code];
  return FALLBACK;
}

export function koreanMessageForError(error: unknown): string {
  if (error && typeof error === 'object' && 'code' in error) {
    const code = (error as ApiErrorResponse).code;
    if (typeof code === 'string') return koreanMessageForCode(code);
  }
  if (error instanceof Error && error.message) return error.message;
  return FALLBACK;
}
