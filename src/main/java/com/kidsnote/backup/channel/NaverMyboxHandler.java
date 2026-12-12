package com.kidsnote.backup.channel;

import java.nio.file.Path;
import java.time.Clock;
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
 * {@code takenAt} (falling back to {@code createdAt}, then to the current
 * clock time — review L-12), and uploads the staged file. The monthly folder
 * lookup is scoped by {@code target.targetId()} so two targets sharing a root
 * folder never share a cached folder (review C-2).
 *
 * <p>SECURITY (AGENTS.md 1.1): the decrypted config (containing the PAT) is
 * never logged and never embedded in exceptions; a missing/unreadable
 * config raises a safe AUTH_FAILED without echoing any value.</p>
 */
@Component
public class NaverMyboxHandler implements DeliveryChannelHandler {

    private static final ZoneId KST = ZoneId.of("Asia/Seoul");
    private static final DateTimeFormatter YEAR_MONTH = DateTimeFormatter.ofPattern("yyyy-MM").withZone(KST);

    private final NaverMyboxApiClient myboxApiClient;
    private final ObjectMapper objectMapper;
    private final Clock clock;

    public NaverMyboxHandler(NaverMyboxApiClient myboxApiClient, ObjectMapper objectMapper, Clock clock) {
        this.myboxApiClient = myboxApiClient;
        this.objectMapper = objectMapper;
        this.clock = clock;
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

        // L-12: takenAt -> createdAt -> clock fallback so the month is never null.
        Instant takenAt = photo.takenAt() != null ? photo.takenAt()
                : photo.createdAt() != null ? photo.createdAt()
                : clock.instant();
        String yearMonth = YEAR_MONTH.format(takenAt);
        String folderId = myboxApiClient.ensureMonthlyFolder(target.targetId(), pat, rootFolderId, yearMonth);

        String fileName = photo.fileName() != null && !photo.fileName().isBlank()
                ? photo.fileName()
                : stagingFile.getFileName().toString();
        myboxApiClient.uploadFile(pat, folderId, stagingFile, fileName);
    }

    private JsonNode parseConfig(String decryptedConfigJson) {
        try {
            JsonNode node = objectMapper.readTree(decryptedConfigJson);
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
