package dev.visualmemory.video.api;

record RenameVideoRequest(String title) {

    /** Never shows the title: it is user text and must not reach a log line. */
    @Override
    public String toString() {
        return "RenameVideoRequest[hidden]";
    }
}
