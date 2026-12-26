package dev.visualmemory.folder.api;

import dev.visualmemory.folder.domain.Folder;

/** A folder that was created or renamed. {@code parentId} is {@code null} for a course. */
public record FolderResponse(String folderId, String name, String parentId) {

    static FolderResponse from(Folder folder) {
        String parentId = folder.isCourse() ? null : folder.parentId().toString();
        return new FolderResponse(folder.id().toString(), folder.name().value(), parentId);
    }

    /** Never shows the name: it is user text and must not reach a log line. */
    @Override
    public String toString() {
        return "FolderResponse[folderId=" + folderId + "]";
    }
}
