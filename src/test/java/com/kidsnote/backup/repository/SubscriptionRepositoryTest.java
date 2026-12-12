package com.kidsnote.backup.repository;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import org.junit.jupiter.api.Test;

import com.kidsnote.backup.domain.ChannelType;
import com.kidsnote.backup.domain.DeliveryTarget;
import com.kidsnote.backup.domain.KidsnoteSource;
import com.kidsnote.backup.domain.Subscription;
import com.kidsnote.backup.domain.User;

class SubscriptionRepositoryTest extends RepositoryTestSupport {

    @Test
    void upsertInsertsThenTogglesEnabledOnConflict() {
        User user = insertUser("alice");
        KidsnoteSource source = insertSource(user.userId());
        DeliveryTarget t1 = insertTarget(user.userId(), ChannelType.SFTP_OUTBOX);
        DeliveryTarget t2 = insertTarget(user.userId(), ChannelType.NAVER_MYBOX);

        subscriptionRepository.upsert(source.sourceId(), t1.targetId(), true);
        List<Subscription> bySource = subscriptionRepository.findBySourceId(source.sourceId());
        assertEquals(1, bySource.size());
        assertEquals(new Subscription(source.sourceId(), t1.targetId(), true), bySource.get(0));

        // same PK again -> DO UPDATE, still exactly one row, enabled flipped
        subscriptionRepository.upsert(source.sourceId(), t1.targetId(), false);
        bySource = subscriptionRepository.findBySourceId(source.sourceId());
        assertEquals(1, bySource.size(), "upsert must not duplicate the (source_id, target_id) row");
        assertFalse(bySource.get(0).enabled());

        subscriptionRepository.upsert(source.sourceId(), t2.targetId(), true);
        assertEquals(List.of(t1.targetId(), t2.targetId()),
                subscriptionRepository.findBySourceId(source.sourceId()).stream().map(Subscription::targetId).toList());

        // enabled target ids follow the flag
        assertEquals(List.of(t2.targetId()),
                subscriptionRepository.findEnabledTargetIdsBySourceId(source.sourceId()));
        subscriptionRepository.upsert(source.sourceId(), t1.targetId(), true);
        assertEquals(List.of(t1.targetId(), t2.targetId()),
                subscriptionRepository.findEnabledTargetIdsBySourceId(source.sourceId()));
    }

    @Test
    void deleteRemovesOnlyTheGivenPair() {
        User user = insertUser("alice");
        KidsnoteSource source = insertSource(user.userId());
        DeliveryTarget t1 = insertTarget(user.userId(), ChannelType.SFTP_OUTBOX);
        DeliveryTarget t2 = insertTarget(user.userId(), ChannelType.NAVER_MYBOX);

        subscriptionRepository.upsert(source.sourceId(), t1.targetId(), true);
        subscriptionRepository.upsert(source.sourceId(), t2.targetId(), true);

        assertEquals(1, subscriptionRepository.delete(source.sourceId(), t1.targetId()));
        assertEquals(List.of(t2.targetId()),
                subscriptionRepository.findBySourceId(source.sourceId()).stream().map(Subscription::targetId).toList());
        assertEquals(0, subscriptionRepository.delete(source.sourceId(), t1.targetId()), "already deleted");
    }
}
