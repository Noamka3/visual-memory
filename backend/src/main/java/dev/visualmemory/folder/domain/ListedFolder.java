package dev.visualmemory.folder.domain;

import java.util.Objects;

/** A folder and the number of videos directly in it: those in a course's folders are not counted. */
public record ListedFolder(Folder folder, long videoCount) {

    public ListedFolder {
        Objects.requireNonNull(folder, "folder is required");
        if (videoCount < 0) {
            throw new IllegalArgumentException("video count must not be negative");
        }
    }
}
