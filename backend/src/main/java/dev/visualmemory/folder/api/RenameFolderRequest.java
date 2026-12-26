package dev.visualmemory.folder.api;

record RenameFolderRequest(String name) {

    /** Never shows the name: it is user text and must not reach a log line. */
    @Override
    public String toString() {
        return "RenameFolderRequest[hidden]";
    }
}
