package com.kidsnote.backup.client;

import java.util.List;

/**
 * Result of {@link KidsnoteApiClient#loginWithChildren(String, String)}: the
 * freshly issued {@code sessionid} cookie value plus ALL children linked to
 * the account.
 *
 * <p>The {@code sessionId} is a secret, so {@link #toString()} masks it
 * (AGENTS.md 1.1); each {@link KidsnoteChildInfo} masks its own child id.</p>
 */
public record KidsnoteLoginChildren(String sessionId, List<KidsnoteChildInfo> children) {

    @Override
    public String toString() {
        return "KidsnoteLoginChildren[sessionId=***, children=" + children + "]";
    }
}
