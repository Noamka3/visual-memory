package dev.visualmemory.folder.domain;

/** Another folder in the same place already has this name. The message never contains the name. */
public class FolderNameTakenException extends RuntimeException {

    public FolderNameTakenException() {
        super("folder name is taken");
    }
}
