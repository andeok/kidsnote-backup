package com.kidsnote.backup.web.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * Body of {@code POST /api/targets} and {@code PUT /api/targets/{id}}.
 *
 * <p>Channel-specific fields: {@code sftpSubDir} for {@code SFTP_OUTBOX},
 * {@code naverPat} + {@code naverRootFolderId} for {@code NAVER_MYBOX},
 * {@code oneDriveClientId} + {@code oneDriveRefreshToken} (+ optional
 * {@code oneDriveClientSecret}, {@code oneDriveFolderPath}) for {@code ONEDRIVE}.</p>
 *
 * <p>SECURITY (AGENTS.md 1.1): the Naver PAT and the OneDrive client secret /
 * refresh token are secrets — they are masked in {@link #toString()} and only
 * ever stored AES-256-GCM encrypted inside {@code encrypted_config_json}.</p>
 */
public record TargetRequest(
        @NotBlank @Size(max = 100) String label,
        @NotBlank String channelType,
        @Size(max = 500) String sftpSubDir,
        @Size(max = 2048) String naverPat,
        @Size(max = 256) String naverRootFolderId,
        @Size(max = 256) String oneDriveClientId,
        @Size(max = 2048) String oneDriveClientSecret,
        @Size(max = 2048) String oneDriveRefreshToken,
        @Size(max = 500) String oneDriveFolderPath) {

    @Override
    public String toString() {
        return "TargetRequest[label=" + label + ", channelType=" + channelType + ", sftpSubDir=" + sftpSubDir
                + ", naverPat=***, naverRootFolderId="
                + (naverRootFolderId == null ? "null" : "***")
                + ", oneDriveClientId=" + (oneDriveClientId == null ? "null" : "***")
                + ", oneDriveClientSecret=***, oneDriveRefreshToken=***, oneDriveFolderPath=" + oneDriveFolderPath
                + "]";
    }
}
