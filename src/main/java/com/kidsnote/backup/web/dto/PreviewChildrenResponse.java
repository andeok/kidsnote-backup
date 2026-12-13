package com.kidsnote.backup.web.dto;

import java.util.List;

/**
 * Response of {@code POST /api/sources/preview-children}.
 *
 * <p>SECURITY (AGENTS.md 1.1): the kidsnote {@code sessionid} is NEVER part of
 * this response — only the opaque, owner-bound, one-time {@code previewToken}
 * and the child list. The {@code childId} values are the handles the client
 * must send back in {@code POST /api/sources/link-children}.</p>
 */
public record PreviewChildrenResponse(String previewToken, List<ChildOption> children) {

    /** One selectable child (childId is the link handle, not a credential). */
    public record ChildOption(String childId, String name, String centerName, String className) {
    }
}
