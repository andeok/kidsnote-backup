package com.kidsnote.backup.client;

/**
 * One linked child of a kidsnote account (multi-child linking, Phase 4+).
 *
 * <p>The {@code childId} is a secret (it is later persisted AES-256-GCM
 * encrypted as {@code encrypted_child_id}), so {@link #toString()} masks it
 * (AGENTS.md 1.1) — it must never appear in logs or exception messages.</p>
 */
public record KidsnoteChildInfo(String childId, String name, String centerName, String className) {

    @Override
    public String toString() {
        return "KidsnoteChildInfo[childId=***, name=" + name + ", centerName=" + centerName
                + ", className=" + className + "]";
    }
}
