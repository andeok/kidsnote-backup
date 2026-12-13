package com.kidsnote.backup.web.dto;

import java.util.List;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.Size;

/**
 * Body of {@code POST /api/sources/link-children} (multi-child linking step 2:
 * register the selected children).
 *
 * <p>SECURITY (AGENTS.md 1.1): {@link #toString()} masks the bearer
 * {@code previewToken} and the {@code childId} values — they must never appear
 * in logs.</p>
 */
public record LinkChildrenRequest(
        @NotBlank String previewToken,
        @NotEmpty @Size(max = 20) @Valid List<ChildSelection> children) {

    /** One selected child plus the optional user-given display label. */
    public record ChildSelection(
            @NotBlank String childId,
            @Size(max = 60) String label) {

        @Override
        public String toString() {
            return "ChildSelection[childId=***, label=" + label + "]";
        }
    }

    @Override
    public String toString() {
        return "LinkChildrenRequest[previewToken=***, children=" + children + "]";
    }
}
