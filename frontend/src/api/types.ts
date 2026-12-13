/**
 * TypeScript mirrors of the backend DTOs (com.kidsnote.backup.web.dto).
 * Field names must match the JSON contract exactly.
 */

export type UserRole = 'ADMIN' | 'USER';

export interface MeResponse {
  userId: number;
  username: string;
  role: UserRole;
  hasAlertWebhook: boolean;
}

export interface AccountResponse {
  userId: number;
  username: string;
  role: UserRole;
}

export interface CsrfTokenResponse {
  headerName: string;
  parameterName: string;
  token: string;
}

export interface LoginRequest {
  username: string;
  password: string;
}

export interface SignupRequest {
  username: string;
  password: string;
  inviteCode: string;
}

export interface DashboardResponse {
  expiredSourcesCount: number;
  authFailedTargetsCount: number;
  quotaFullTargetsCount: number;
  sourcesCount: number;
  targetsCount: number;
  recentPhotosCount: number;
  lastCheckedAt: string | null;
  pendingJobs: number;
  successJobs: number;
  failedJobs: number;
  expiredJobs: number;
}

export type SourceStatus = 'ACTIVE' | 'EXPIRED' | 'PAUSED';

export interface SourceResponse {
  sourceId: number;
  label: string;
  status: SourceStatus;
  lastCheckedAt: string | null;
  createdAt: string | null;
}

export interface SourceCreateRequest {
  label: string;
  kidsnoteUsername: string;
  kidsnotePassword: string;
}

export interface SourceReauthRequest {
  kidsnoteUsername: string;
  kidsnotePassword: string;
}

export interface SourceStatusRequest {
  status: 'ACTIVE' | 'PAUSED';
}

/** One selectable child returned by POST /api/sources/preview-children. */
export interface PreviewChildOption {
  childId: string;
  name: string;
  centerName: string | null;
  className: string | null;
}

/**
 * POST /api/sources/preview-children response. SECURITY: never contains the
 * kidsnote sessionid — only the one-time, owner-bound previewToken.
 */
export interface PreviewChildrenResponse {
  previewToken: string;
  children: PreviewChildOption[];
}

/** One selected child of POST /api/sources/link-children. */
export interface LinkChildSelection {
  childId: string;
  label?: string | null;
}

/** POST /api/sources/link-children request body. */
export interface LinkChildrenRequest {
  previewToken: string;
  children: LinkChildSelection[];
}

export type ChannelType = 'SFTP_OUTBOX' | 'NAVER_MYBOX' | 'ONEDRIVE' | 'GOOGLE_DRIVE' | 'TELEGRAM';

export type TargetStatus = 'ACTIVE' | 'AUTH_FAILED' | 'QUOTA_FULL' | 'PAUSED';

export interface TargetRequest {
  label: string;
  channelType: ChannelType;
  sftpSubDir?: string | null;
  naverPat?: string | null;
  naverRootFolderId?: string | null;
  oneDriveClientId?: string | null;
  oneDriveClientSecret?: string | null;
  oneDriveRefreshToken?: string | null;
  oneDriveFolderPath?: string | null;
}

export interface TargetResponse {
  targetId: number;
  label: string;
  channelType: ChannelType;
  status: TargetStatus;
  createdAt: string | null;
  outboxSubDir: string | null;
  hasPat: boolean;
  /** Non-sensitive ONEDRIVE summary: configured remote folder path (never the credentials). */
  folderPath: string | null;
  /** ONEDRIVE summary: whether client id + refresh token are stored (values are never exposed). */
  hasCredentials: boolean;
}

export interface SubscriptionResponse {
  sourceId: number;
  targetId: number;
  enabled: boolean;
}

export interface SubscriptionUpsertRequest {
  sourceId: number;
  targetId: number;
  enabled: boolean;
}

export interface InviteCodeCreateRequest {
  expiresInHours?: number;
}

export interface InviteCodeCreatedResponse {
  code: string;
  expiresAt: string | null;
  createdAt: string | null;
}

export interface InviteCodeResponse {
  id: number;
  codeMasked: string;
  used: boolean;
  usedBy: number | null;
  expiresAt: string | null;
  createdAt: string | null;
  expired: boolean;
}

export interface BatchTriggerResponse {
  status: string;
}

export interface BatchRunResponse {
  executed: boolean;
  startedAt: string | null;
  finishedAt: string | null;
  collection: { sourcesVisited: number; photosCollected: number; sourcesExpired: number; sourcesFailed?: number };
  delivery: { processed: number; succeeded: number; failed: number; skippedShortCircuited: number };
  cleanup: { stagingFilesDeleted: number; photosForceExpired: number };
}

export interface BatchStatusResponse {
  running: boolean;
  lastSummary: BatchRunResponse | null;
}

/** Uniform error body of every /api/** failure. */
export interface ApiErrorResponse {
  code: string;
  message: string;
}

/** Messenger provider auto-detected from the webhook URL (backend AlertProvider). */
export type AlertProvider = 'DISCORD' | 'SLACK' | 'TELEGRAM' | 'GENERIC';

/** GET/PUT /api/me/alert-webhook — never carries the webhook URL itself. */
export interface AlertWebhookStatusResponse {
  configured: boolean;
  provider: AlertProvider | null;
}

/** POST /api/me/alert-webhook/test. */
export interface AlertWebhookTestResponse {
  status: string;
  provider: AlertProvider | null;
}

/**
 * AGENTS.md 1.1 zero-credential notice — MUST be displayed on every kidsnote
 * 연동 / 재인증 form.
 */
export const ZERO_CREDENTIAL_NOTICE =
  '입력하신 키즈노트 계정은 세션 발급에만 1회 사용되며 서버에 저장되지 않습니다';
