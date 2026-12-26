package dev.visualmemory.video.api;

/** @param folderId where the video goes; missing or {@code null} takes it out of its folder */
record MoveVideoRequest(String folderId) {
}
