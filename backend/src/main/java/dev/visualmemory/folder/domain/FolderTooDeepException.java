package dev.visualmemory.folder.domain;

/** A folder was to be created inside a folder that is not a course. */
public class FolderTooDeepException extends RuntimeException {

    public FolderTooDeepException() {
        super("only a course can contain folders");
    }
}
