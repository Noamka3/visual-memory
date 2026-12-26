package dev.visualmemory.folder.domain;

/** How much is in a folder. For a course, the videos in its folders count too. */
public record FolderContents(long videoCount, long folderCount) {

    public FolderContents {
        if (videoCount < 0 || folderCount < 0) {
            throw new IllegalArgumentException("counts must not be negative");
        }
    }

    public boolean isEmpty() {
        return videoCount == 0 && folderCount == 0;
    }
}
