package dev.visualmemory.folder.domain;

/** No folder has the requested id. The message is fixed and never contains the id. */
public class FolderNotFoundException extends RuntimeException {

    public FolderNotFoundException() {
        super("folder not found");
    }
}
