package com.kidsnote.backup.service;

import java.util.List;

import org.springframework.stereotype.Service;

import com.kidsnote.backup.domain.DeliveryTarget;
import com.kidsnote.backup.domain.KidsnoteSource;
import com.kidsnote.backup.domain.Subscription;
import com.kidsnote.backup.repository.DeliveryTargetRepository;
import com.kidsnote.backup.repository.KidsnoteSourceRepository;
import com.kidsnote.backup.repository.SubscriptionRepository;
import com.kidsnote.backup.web.ApiException;

/**
 * Source↔target subscription management. IDOR defense: an upsert is only
 * allowed when BOTH the source and the target belong to the caller — a
 * cross-owner link is rejected with 403.
 */
@Service
public class SubscriptionService {

    private final SubscriptionRepository subscriptionRepository;
    private final KidsnoteSourceRepository sourceRepository;
    private final DeliveryTargetRepository targetRepository;

    public SubscriptionService(SubscriptionRepository subscriptionRepository,
            KidsnoteSourceRepository sourceRepository, DeliveryTargetRepository targetRepository) {
        this.subscriptionRepository = subscriptionRepository;
        this.sourceRepository = sourceRepository;
        this.targetRepository = targetRepository;
    }

    public List<Subscription> listSubscriptions(long ownerUserId) {
        return subscriptionRepository.findByOwnerUserId(ownerUserId);
    }

    public Subscription upsert(long ownerUserId, long sourceId, long targetId, boolean enabled) {
        KidsnoteSource source = sourceRepository.findById(sourceId)
                .orElseThrow(() -> ApiException.notFound("SOURCE_NOT_FOUND", "The source does not exist"));
        if (source.ownerUserId() != ownerUserId) {
            throw ApiException.forbidden("SOURCE_NOT_OWNED", "The source does not belong to the current user");
        }
        DeliveryTarget target = targetRepository.findById(targetId)
                .orElseThrow(() -> ApiException.notFound("TARGET_NOT_FOUND", "The target does not exist"));
        if (target.ownerUserId() != ownerUserId) {
            throw ApiException.forbidden("TARGET_NOT_OWNED", "The target does not belong to the current user");
        }
        subscriptionRepository.upsert(sourceId, targetId, enabled);
        return new Subscription(sourceId, targetId, enabled);
    }
}
