package com.kidsnote.backup.channel;

import java.nio.file.Path;

import com.kidsnote.backup.domain.CollectedPhoto;
import com.kidsnote.backup.domain.DeliveryTarget;

/**
 * Strategy for one delivery channel (SPEC.md 5.2). Implementations are Spring
 * beans collected by {@link DeliveryChannelRegistry}.
 */
public interface DeliveryChannelHandler {

    /** The channel this handler serves. */
    com.kidsnote.backup.domain.ChannelType channelType();

    /**
     * Delivers one staged photo to this channel.
     *
     * @param target               the delivery target row (encrypted config only)
     * @param decryptedConfigJson  the decrypted channel config; handlers must
     *                             never log it and must not leak it in exceptions
     * @param photo                the collected photo metadata
     * @param stagingFile          the staged original file (handlers must COPY it,
     *                             never move it, so other channels can still retry)
     * @throws DeliveryException categorized per {@link ErrorCategory}
     */
    void deliver(DeliveryTarget target, String decryptedConfigJson, CollectedPhoto photo, Path stagingFile)
            throws DeliveryException;
}
