package com.kidsnote.backup.repository;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import org.junit.jupiter.api.Test;

import com.kidsnote.backup.domain.ChannelType;
import com.kidsnote.backup.domain.DeliveryTarget;
import com.kidsnote.backup.domain.KidsnoteSource;
import com.kidsnote.backup.domain.TargetStatus;
import com.kidsnote.backup.domain.User;

class DeliveryTargetRepositoryTest extends RepositoryTestSupport {

    @Test
    void insertAndFinders() {
        User alice = insertUser("alice");
        User bob = insertUser("bob");
        DeliveryTarget t1 = insertTarget(alice.userId(), ChannelType.SFTP_OUTBOX);
        DeliveryTarget t2 = insertTarget(alice.userId(), ChannelType.NAVER_MYBOX);
        DeliveryTarget t3 = insertTarget(bob.userId(), ChannelType.TELEGRAM);

        assertTrue(t1.targetId() > 0);
        DeliveryTarget found = deliveryTargetRepository.findById(t1.targetId()).orElseThrow();
        assertEquals(alice.userId(), found.ownerUserId());
        assertEquals(ChannelType.SFTP_OUTBOX, found.channelType());
        assertEquals("v1:enc-config", found.encryptedConfigJson());
        assertEquals(TargetStatus.ACTIVE, found.status());

        assertEquals(List.of(t1.targetId(), t2.targetId()),
                deliveryTargetRepository.findByOwnerUserId(alice.userId()).stream()
                        .map(DeliveryTarget::targetId).toList());
        assertEquals(List.of(t3.targetId()),
                deliveryTargetRepository.findByOwnerUserId(bob.userId()).stream()
                        .map(DeliveryTarget::targetId).toList());
        assertTrue(deliveryTargetRepository.findById(999_999L).isEmpty());
    }

    @Test
    void findEnabledBySourceIdJoinsSubscriptionsWithEnabledFlag() {
        User alice = insertUser("alice");
        KidsnoteSource source = insertSource(alice.userId());
        DeliveryTarget t1 = insertTarget(alice.userId(), ChannelType.SFTP_OUTBOX);
        DeliveryTarget t2 = insertTarget(alice.userId(), ChannelType.NAVER_MYBOX);
        DeliveryTarget t3 = insertTarget(alice.userId(), ChannelType.GOOGLE_DRIVE);

        subscriptionRepository.upsert(source.sourceId(), t1.targetId(), true);
        subscriptionRepository.upsert(source.sourceId(), t2.targetId(), false); // disabled
        // t3 has no subscription at all

        List<DeliveryTarget> enabled = deliveryTargetRepository.findEnabledBySourceId(source.sourceId());
        assertEquals(List.of(t1.targetId()), enabled.stream().map(DeliveryTarget::targetId).toList(),
                "only targets with an enabled subscription are returned");

        subscriptionRepository.upsert(source.sourceId(), t2.targetId(), true); // toggle on
        assertEquals(List.of(t1.targetId(), t2.targetId()),
                deliveryTargetRepository.findEnabledBySourceId(source.sourceId()).stream()
                        .map(DeliveryTarget::targetId).toList());

        assertTrue(deliveryTargetRepository.findEnabledBySourceId(999_999L).isEmpty());
    }

    /** P1-8: the subscription join must NOT filter by target status — broken-but-subscribed targets stay visible. */
    @Test
    void findEnabledBySourceIdIncludesNonActiveTargetsWhenSubscriptionEnabled() {
        User alice = insertUser("alice");
        KidsnoteSource source = insertSource(alice.userId());
        DeliveryTarget active = insertTarget(alice.userId(), ChannelType.SFTP_OUTBOX, TargetStatus.ACTIVE);
        DeliveryTarget authFailed = insertTarget(alice.userId(), ChannelType.NAVER_MYBOX, TargetStatus.AUTH_FAILED);
        DeliveryTarget quotaFull = insertTarget(alice.userId(), ChannelType.GOOGLE_DRIVE, TargetStatus.QUOTA_FULL);
        DeliveryTarget paused = insertTarget(alice.userId(), ChannelType.TELEGRAM, TargetStatus.PAUSED);

        for (DeliveryTarget t : List.of(active, authFailed, quotaFull, paused)) {
            subscriptionRepository.upsert(source.sourceId(), t.targetId(), true);
        }

        List<Long> ids = deliveryTargetRepository.findEnabledBySourceId(source.sourceId()).stream()
                .map(DeliveryTarget::targetId).toList();
        assertEquals(List.of(active.targetId(), authFailed.targetId(), quotaFull.targetId(), paused.targetId()), ids,
                "AUTH_FAILED / QUOTA_FULL / PAUSED targets with an enabled subscription must still be returned");
    }

    @Test
    void updateEncryptedConfigAndActivateReactivatesAuthFailedTarget() {
        User alice = insertUser("alice");
        DeliveryTarget target = insertTarget(alice.userId(), ChannelType.NAVER_MYBOX, TargetStatus.AUTH_FAILED);

        assertEquals(1, deliveryTargetRepository.updateEncryptedConfigAndActivate(
                target.targetId(), "v1:new-config"));

        DeliveryTarget reloaded = deliveryTargetRepository.findById(target.targetId()).orElseThrow();
        assertEquals(TargetStatus.ACTIVE, reloaded.status(), "re-auth must flip AUTH_FAILED back to ACTIVE");
        assertEquals("v1:new-config", reloaded.encryptedConfigJson());

        assertEquals(0, deliveryTargetRepository.updateEncryptedConfigAndActivate(999_999L, "x"));
    }

    @Test
    void findByChannelTypeAndStatusFiltersAndOrdersByTargetId() {
        User alice = insertUser("alice");
        User bob = insertUser("bob");
        DeliveryTarget t1 = insertTarget(alice.userId(), ChannelType.SFTP_OUTBOX, TargetStatus.ACTIVE);
        DeliveryTarget t2 = insertTarget(alice.userId(), ChannelType.NAVER_MYBOX, TargetStatus.ACTIVE);
        DeliveryTarget t3 = insertTarget(bob.userId(), ChannelType.SFTP_OUTBOX, TargetStatus.ACTIVE);
        DeliveryTarget t4 = insertTarget(alice.userId(), ChannelType.SFTP_OUTBOX, TargetStatus.PAUSED);

        List<DeliveryTarget> activeOutbox =
                deliveryTargetRepository.findByChannelTypeAndStatus(ChannelType.SFTP_OUTBOX, TargetStatus.ACTIVE);
        assertEquals(List.of(t1.targetId(), t3.targetId()),
                activeOutbox.stream().map(DeliveryTarget::targetId).toList(),
                "only ACTIVE SFTP_OUTBOX targets, ordered by target_id");

        assertEquals(List.of(t4.targetId()),
                deliveryTargetRepository.findByChannelTypeAndStatus(ChannelType.SFTP_OUTBOX, TargetStatus.PAUSED)
                        .stream().map(DeliveryTarget::targetId).toList());
        assertEquals(List.of(t2.targetId()),
                deliveryTargetRepository.findByChannelTypeAndStatus(ChannelType.NAVER_MYBOX, TargetStatus.ACTIVE)
                        .stream().map(DeliveryTarget::targetId).toList());
        assertTrue(deliveryTargetRepository
                .findByChannelTypeAndStatus(ChannelType.TELEGRAM, TargetStatus.ACTIVE).isEmpty());
    }

    @Test
    void statusTransitionsAndDelete() {
        User alice = insertUser("alice");
        DeliveryTarget target = insertTarget(alice.userId(), ChannelType.SFTP_OUTBOX);

        assertEquals(1, deliveryTargetRepository.updateStatus(target.targetId(), TargetStatus.QUOTA_FULL));
        assertEquals(TargetStatus.QUOTA_FULL,
                deliveryTargetRepository.findById(target.targetId()).orElseThrow().status());

        assertEquals(1, deliveryTargetRepository.updateStatus(target.targetId(), TargetStatus.PAUSED));
        assertEquals(TargetStatus.PAUSED,
                deliveryTargetRepository.findById(target.targetId()).orElseThrow().status());

        assertEquals(1, deliveryTargetRepository.deleteById(target.targetId()));
        assertTrue(deliveryTargetRepository.findById(target.targetId()).isEmpty());
        assertEquals(0, deliveryTargetRepository.deleteById(target.targetId()));
    }
}
