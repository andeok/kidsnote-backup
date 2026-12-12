package com.kidsnote.backup.channel;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.kidsnote.backup.domain.ChannelType;
import com.kidsnote.backup.domain.CollectedPhoto;
import com.kidsnote.backup.domain.DeliveryTarget;

/**
 * Unit tests for {@link DeliveryChannelRegistry}: handler lookup by channel
 * type, duplicate registration failing fast at startup, and a safe exception
 * for unsupported channels.
 */
class DeliveryChannelRegistryTest {

    private static DeliveryChannelHandler stubHandler(ChannelType type) {
        return new DeliveryChannelHandler() {
            @Override
            public ChannelType channelType() {
                return type;
            }

            @Override
            public void deliver(DeliveryTarget target, String decryptedConfigJson, CollectedPhoto photo,
                    Path stagingFile) {
            }
        };
    }

    @Test
    void resolvesHandlersByChannelType() {
        DeliveryChannelRegistry registry = new DeliveryChannelRegistry(
                List.of(stubHandler(ChannelType.SFTP_OUTBOX), stubHandler(ChannelType.NAVER_MYBOX)));
        assertTrue(registry.supports(ChannelType.SFTP_OUTBOX));
        assertTrue(registry.supports(ChannelType.NAVER_MYBOX));
        assertFalse(registry.supports(ChannelType.GOOGLE_DRIVE));
        assertEquals(ChannelType.SFTP_OUTBOX, registry.getHandler(ChannelType.SFTP_OUTBOX).channelType());
        assertEquals(ChannelType.NAVER_MYBOX, registry.getHandler(ChannelType.NAVER_MYBOX).channelType());
    }

    @Test
    void duplicateRegistrationForSameChannelFailsFast() {
        assertThrows(IllegalStateException.class, () -> new DeliveryChannelRegistry(
                List.of(stubHandler(ChannelType.SFTP_OUTBOX), stubHandler(ChannelType.SFTP_OUTBOX))));
    }

    @Test
    void unsupportedChannelRaisesSafeDeliveryException() {
        DeliveryChannelRegistry registry = new DeliveryChannelRegistry(List.of(stubHandler(ChannelType.SFTP_OUTBOX)));
        DeliveryException e = assertThrows(DeliveryException.class,
                () -> registry.getHandler(ChannelType.TELEGRAM));
        assertEquals(ErrorCategory.RETRYABLE, e.category());
        assertFalse(e.getMessage().contains("PAT"));
    }
}
