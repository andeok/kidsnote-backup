package com.kidsnote.backup.channel;

import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;

import org.springframework.stereotype.Component;

import com.kidsnote.backup.client.NaverMyboxApiClient;
import com.kidsnote.backup.domain.ChannelType;
import com.kidsnote.backup.domain.CollectedPhoto;
import com.kidsnote.backup.domain.DeliveryTarget;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * NAVER_MYBOX channel (SPEC.md 5.2): parses {@code pat}/{@code rootFolderId}
 * from the decrypted target config, resolves (or creates) the
 * {@code yyyy-MM} monthly folder in Asia/Seoul based on the photo's
 * {@code takenAt} (falling back to {@code createdAt}), and uploads the staged
 * file.
 *
 * <p>SECURITY (AGENTS.md 1.1): the decrypted config (containing the PAT) is
 * never logged and never embedded in exceptions; a missing/unreadable
 * config raises a safe AUTH_FAILED without echoing any value.</p>
 */
@Component
public class NaverMyboxHandler implements DeliveryChannelHandler {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final ZoneId KST = ZoneId.of("Asia/Seoul");
    private static final DateTimeFormatter YEAR_MONTH = DateTimeFormatter.ofPattern("yyyy-MM").withZone(KST);

    private final NaverMyboxApiClient myboxApiClient;

    public NaverMyboxHandler(NaverMyboxApiClient myboxApiClient) {
        this.myboxApiClient = myboxApiClient;
    }

    @Override
    public ChannelType channelType() {
        return ChannelType.NAVER_MYBOX;
    }

    @Override
    public void deliver(DeliveryTarget target, String decryptedConfigJson, CollectedPhoto photo, Path stagingFile) {
        JsonNode config = parseConfig(decryptedConfigJson);
        String pat = textOrNull(config, "pat");
        String rootFolderId = textOrNull(config, "rootFolderId");
        if (pat == null || pat.isBlank() || rootFolderId == null || rootFolderId.isBlank()) {
            throw new DeliveryException(ErrorCategory.AUTH_FAILED,
                    "Naver MYBOX target config is missing required fields");
        }

        Instant takenAt = photo.takenAt() != null ? photo.takenAt() : photo.createdAt();
        String yearMonth = YEAR_MONTH.format(takenAt);
        String folderId = myboxApiClient.ensureMonthlyFolder(pat, rootFolderId, yearMonth);

        String fileName = photo.fileName() != null && !photo.fileName().isBlank()
                ? photo.fileName()
                : stagingFile.getFileName().toString();
        myboxApiClient.uploadFile(pat, folderId, stagingFile, fileName);
    }

    private static JsonNode parseConfig(String decryptedConfigJson) {
        try {
            JsonNode node = MAPPER.readTree(decryptedConfigJson);
            if (node == null || !node.isObject()) {
                throw new IllegalArgumentException("not an object");
            }
            return node;
        } catch (Exception e) {
            // Never echo the config content (it holds the PAT).
            throw new DeliveryException(ErrorCategory.AUTH_FAILED, "Naver MYBOX target config is unreadable");
        }
    }

    private static String textOrNull(JsonNode node, String field) {
        JsonNode child = node.get(field);
        return child == null || child.isNull() ? null : child.asText();
    }
}
