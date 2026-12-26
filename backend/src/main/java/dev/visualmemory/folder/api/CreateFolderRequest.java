package dev.visualmemory.folder.api;

/** @param parentId the course to create the folder in; missing or {@code null} creates a course */
record CreateFolderRequest(String name, String parentId) {

    /** Never shows the name: it is user text and must not reach a log line. */
    @Override
    public String toString() {
        return "CreateFolderRequest[hidden]";
    }
}
