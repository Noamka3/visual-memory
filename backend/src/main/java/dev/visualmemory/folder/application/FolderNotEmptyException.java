package dev.visualmemory.folder.application;

import dev.visualmemory.folder.domain.FolderContents;
import java.util.Objects;

/** A folder with contents was to be deleted without a confirmation. */
public class FolderNotEmptyException extends RuntimeException {

    private final FolderContents contents;

    public FolderNotEmptyException(FolderContents contents) {
        super("folder is not empty");
        this.contents = Objects.requireNonNull(contents, "contents are required");
    }

    public FolderContents contents() {
        return contents;
    }
}
