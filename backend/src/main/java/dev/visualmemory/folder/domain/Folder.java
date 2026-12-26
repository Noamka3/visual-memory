package dev.visualmemory.folder.domain;

import java.time.Instant;
import java.util.Objects;

/**
 * A place for videos. There are two levels: a folder without a parent is a course, and a course can
 * contain folders, which cannot contain more.
 *
 * @param parentId the course this folder is in; {@code null} for a course
 */
public record Folder(FolderId id, FolderName name, FolderId parentId, Instant createdAt) {

    public Folder {
        Objects.requireNonNull(id, "id is required");
        Objects.requireNonNull(name, "name is required");
        Objects.requireNonNull(createdAt, "created at is required");
    }

    public static Folder newCourse(FolderName name, Instant now) {
        return new Folder(FolderId.newId(), name, null, now);
    }

    /** @throws FolderTooDeepException if this is not a course */
    public Folder newFolderInside(FolderName name, Instant now) {
        if (!isCourse()) {
            throw new FolderTooDeepException();
        }
        return new Folder(FolderId.newId(), name, id, now);
    }

    public boolean isCourse() {
        return parentId == null;
    }
}
