package dev.visualmemory.video.domain;

/**
 * The container formats the backend accepts (core.videos.content_type).
 * Both play natively in current browsers.
 */
public enum VideoFormat {
    MP4("video/mp4", "mp4"),
    WEBM("video/webm", "webm");

    private final String mimeType;
    private final String extension;

    VideoFormat(String mimeType, String extension) {
        this.mimeType = mimeType;
        this.extension = extension;
    }

    public String mimeType() {
        return mimeType;
    }

    public String extension() {
        return extension;
    }
}
