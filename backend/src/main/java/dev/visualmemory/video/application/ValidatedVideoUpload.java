package dev.visualmemory.video.application;

import dev.visualmemory.video.domain.VideoFormat;
import dev.visualmemory.video.domain.VideoTitle;
import java.io.InputStream;
import java.util.Objects;

/**
 * An upload that passed validation.
 *
 * @param format  the detected container format; it is what gets stored as the content type
 * @param content the complete content, starting with the bytes read for detection. It reads from
 *                the caller's stream and is valid only while that stream is open; it never closes
 *                the caller's stream, not even at its end or when it is closed itself.
 */
public record ValidatedVideoUpload(VideoTitle title, VideoFormat format, InputStream content) {

    public ValidatedVideoUpload {
        Objects.requireNonNull(title, "title is required");
        Objects.requireNonNull(format, "format is required");
        Objects.requireNonNull(content, "content is required");
    }

    /** Never shows the title: an upload must not put user text into logs by accident. */
    @Override
    public String toString() {
        return "ValidatedVideoUpload[format=" + format + "]";
    }
}
